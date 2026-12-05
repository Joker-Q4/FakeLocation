package com.joker.fake.location.service

import android.location.Location
import android.util.Log
import com.joker.fake.location.service.DriftSimulator.Companion.DRIFT_RADIUS_M
import com.joker.fake.location.service.DriftSimulator.Companion.MAX_DRIFT_STEP_M
import com.joker.fake.location.service.DriftSimulator.Companion.MIN_SPEED_INTERVAL_MS
import com.joker.fake.location.utils.LocationUtil
import java.util.concurrent.ThreadLocalRandom

/**
 * 位置漂移状态机（从 [MockLocationService] 拆出）。
 *
 * 漂移关闭：精确停在选中坐标（静止点，speed=0）。
 *
 * 漂移打开：
 * 1. 目标点由 [LocationUtil.randomPointWithin] 在**定位点半径 [DRIFT_RADIUS_M] 米的圆内**
 *    按面积均匀取样（不是纬度/经度各抖一次的正方形）；
 * 2. **不瞬移**过去，每帧最多走 [MAX_DRIFT_STEP_M] 米（200ms 一帧 ≈ 1.5 m/s），
 *    位置是「慢慢晃过去」的，而不是每帧跳 28 米；
 * 3. 剩余不足一帧步长时正好停在目标上，然后原地停留 2~6 秒，再取下一个目标。
 *
 * 速度/方向按「这一帧实际移动了多少」反算，因此天然落在步行量级。
 *
 * 另外两种边界也挡住了：
 * - 启动后第一帧与初始化只隔几毫秒，间隔小于 [MIN_SPEED_INTERVAL_MS] 时这一帧不推进，
 *   避免算出上万 m/s；
 * - GPS 与 NETWORK 共用同一份结果，保证两个 provider 读到同一点。
 *
 * @author Joker
 * @since 2025-07-12
 */
class DriftSimulator {

    companion object {
        private const val TAG = "DriftSimulator"

        /** 上报速度上限（m/s）：漂移步长受限后正常不会触发，纯属兜底 */
        private const val MAX_REPORTED_SPEED_MPS = 2.0f

        /** 相邻两帧小于这个间隔就不推进坐标、不算速度（防止首帧算出上万 m/s） */
        private const val MIN_SPEED_INTERVAL_MS = 100L

        /** 静止点上报的精度（米） */
        private const val STATIC_ACCURACY_M = 3.0f

        /** 漂移时上报的精度（米）：坐标本来就在半径 10 米内移动，3 米精度会显得自相矛盾 */
        private const val DRIFT_ACCURACY_M = 10.0f

        /** 漂移时每帧最多移动多少米（200ms 一帧 ≈ 1.5 m/s 步行速度） */
        private const val MAX_DRIFT_STEP_M = 0.3

        /** 漂移目标点相对定位点的最大半径（米） */
        private const val DRIFT_RADIUS_M = 10.0

        /** 走到目标后原地停留的时间范围（毫秒），让轨迹像真人在走动而不是一直匀速走 */
        private const val DRIFT_IDLE_MIN_MS = 2000L
        private const val DRIFT_IDLE_MAX_MS = 6000L
    }

    /** 本 tick 要写入的坐标（GCJ-02） */
    private var currentLat = 0.0
    private var currentLng = 0.0

    /** 上报速度（m/s） */
    var speed = 0f
        private set

    /** 上报方向（度，0~360） */
    var bearing = 0f
        private set

    /** 上一帧的时间戳，用于按「位移/时间」反算速度 */
    private var lastFixMs = 0L

    /** 漂移目标点（GCJ-02） */
    private var targetLat = 0.0
    private var targetLng = 0.0

    /** 目标点的生成时间，0 表示当前没有目标（正在原地停留） */
    private var targetAssignedMs = 0L

    /** 下一次该生成目标的时间（到点后才重新走） */
    private var nextTargetAtMs = 0L

    /**
     * `Location.distanceBetween` 的结果缓冲区。
     *
     * 每 tick 至少调两次（到目标的剩余距离、本帧实际位移），每次 `FloatArray(2)`
     * 就是每秒 10 个短命数组。复用一个字段即可，调用之间不存在重入。
     */
    private val distanceBuf = FloatArray(2)

    /** 当前纬度（GCJ-02） */
    val latitude: Double
        get() = currentLat

    /** 当前经度（GCJ-02） */
    val longitude: Double
        get() = currentLng

    /**
     * 重置漂移状态，并把当前点拉回选中坐标。
     *
     * 否则进程刚启动时 current 还是 (0,0)，按每帧 0.3 米的步进永远走不到目标，
     * 模拟点会一直停在大西洋上。
     */
    fun reset(baseLat: Double, baseLng: Double) {
        lastFixMs = 0
        targetAssignedMs = 0
        nextTargetAtMs = 0
        currentLat = baseLat
        currentLng = baseLng
        speed = 0f
        bearing = 0f
    }

    /**
     * 推进一帧
     *
     * @param nowMs        当前 elapsedRealtime
     * @param driftEnabled 是否开启漂移（每帧实时读取设置）
     * @param baseLat      选中坐标（GCJ-02）
     * @param baseLng      选中坐标（GCJ-02）
     */
    fun update(nowMs: Long, driftEnabled: Boolean, baseLat: Double, baseLng: Double) {
        val elapsedMs = if (lastFixMs == 0L) 0L else nowMs - lastFixMs
        if (elapsedMs in 1..<MIN_SPEED_INTERVAL_MS) {
            // 间隔过短：这一帧不推进，避免算出天文数字的速度
            return
        }

        var nextLat: Double
        var nextLng: Double

        if (!driftEnabled) {
            // 静止点：回到选中坐标，并把漂移状态清空（下次打开重新取目标）
            nextLat = baseLat
            nextLng = baseLng
            targetAssignedMs = 0
            nextTargetAtMs = 0
        } else {
            nextLat = currentLat
            nextLng = currentLng

            // 没有目标且已过停留时间 → 在「定位点半径 10 米」的圆内取一个新目标
            if (targetAssignedMs == 0L && nowMs >= nextTargetAtMs) {
                val target = LocationUtil.randomPointWithin(baseLat, baseLng, DRIFT_RADIUS_M)
                targetLat = target[0]
                targetLng = target[1]
                targetAssignedMs = nowMs
            }

            if (targetAssignedMs != 0L) {
                Location.distanceBetween(currentLat, currentLng, targetLat, targetLng, distanceBuf)
                val remaining = distanceBuf[0].toDouble()
                // 每帧最多走 MAX_DRIFT_STEP_M；剩余量不足一帧步长就正好停在目标上
                val ratio = if (remaining <= MAX_DRIFT_STEP_M) 1.0 else MAX_DRIFT_STEP_M / remaining
                nextLat = currentLat + (targetLat - currentLat) * ratio
                nextLng = currentLng + (targetLng - currentLng) * ratio
                if (remaining <= MAX_DRIFT_STEP_M) {
                    // 走到了：停在目标点，随机歇一会儿再取下一个目标
                    targetAssignedMs = 0
                    nextTargetAtMs = nowMs + nextIdleMs()
                }
            }
        }

        // 速度/方向按「本帧实际位移」算。
        // 静止帧（坐标一点没动）连 distanceBetween 都不做：椭球换算里有十几次三角/开方，
        // 而静止模拟下每帧结果恒为 0 —— 这是每秒 5 次纯浪费。
        if (nextLat == currentLat && nextLng == currentLng) {
            speed = 0f
            bearing = 0f
        } else if (elapsedMs > 0) {
            Location.distanceBetween(currentLat, currentLng, nextLat, nextLng, distanceBuf)
            val moved = distanceBuf[0]
            if (moved > 0f) {
                val movedSpeed = moved / (elapsedMs / 1000.0)
                speed = movedSpeed.coerceAtMost(MAX_REPORTED_SPEED_MPS.toDouble()).toFloat()
                bearing = (distanceBuf[1] + 360f) % 360f
            } else {
                speed = 0f
                bearing = 0f
            }
        } else {
            speed = 0f
            bearing = 0f
        }

        currentLat = nextLat
        currentLng = nextLng
        lastFixMs = nowMs
    }

    /**
     * 本帧应该上报的精度：漂移时坐标本来就在半径 10 米内跳，报 3 米会自相矛盾
     */
    fun getAccuracy(driftEnabled: Boolean): Float =
        if (driftEnabled) DRIFT_ACCURACY_M else STATIC_ACCURACY_M

    /**
     * 走到目标后的随机停留时长（2~6 秒），让轨迹更像真人
     */
    private fun nextIdleMs(): Long {
        val idle = ThreadLocalRandom.current().nextLong(DRIFT_IDLE_MIN_MS, DRIFT_IDLE_MAX_MS + 1)
        Log.v(TAG, "nextIdleMs=$idle")
        return idle
    }
}
