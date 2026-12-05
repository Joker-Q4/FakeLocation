package com.joker.fake.location.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.fuck.e.R
import com.joker.fake.location.service.MockLocationService.Companion.WAKE_LOCK_TIMEOUT_MS
import com.joker.fake.location.settings.AppSettings
import com.joker.fake.location.utils.LocationUtil
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 模拟定位前台服务：每 200ms 向 GPS / NETWORK 两个 provider 写同一坐标，并维持常驻通知。
 *
 * 前台服务类型是 `specialUse`（不是 `location`）：本服务不读取定位，只向系统注入
 * 用户选定的坐标，因此不需要 ACCESS_BACKGROUND_LOCATION，后台重启也不受「始终允许」限制。
 *
 * 这里只留状态机与生命周期，具体职责已拆到：
 * - [TestProviderController] —— provider 的增删与写入；
 * - [DriftSimulator] —— 坐标推进（静止 / 漂移）与速度、方向；
 * - [MockNotification] —— 常驻通知；
 * - [MockStateStore] —— 运行标志、心跳与看门狗；
 * - [LocationUtil] —— GCJ-02 ↔ WGS-84。
 *
 * @author Joker
 * @since 2025-07-12
 */
class MockLocationService : Service() {

    /**
     * 模拟状态回调，供 UI 同步按钮与文案
     */
    fun interface StateCallback {
        fun onStateChanged(running: Boolean, message: String?)
    }

    companion object {
        const val INPUT_KEY = "INPUT_KEY"

        private const val TAG = "MockLocationService"
        private const val NOTIFICATION_ID = 1999

        /** 模拟间隔，建议不要太小 */
        private const val MOCK_INTERVAL_MS = 200L

        /** 模拟海拔（米），与 GPS provider 声明支持 altitude 保持一致 */
        private const val ALTITUDE_METERS = 45.0

        /** 连续失败多少次后尝试重新初始化 provider（200ms/tick ≈ 1s） */
        private const val HEAL_AFTER_FAILURES = 5

        /** 连续失败多少次后判定模拟已失效并停止（200ms/tick ≈ 5s） */
        private const val MAX_FAILURES = 25

        /**
         * 帧间隔超过这个值就认为进程曾被冻结 / CPU 休眠过。
         *
         * 正常情况下一帧 200ms；息屏 + 没有 wakelock 时 CPU 会挂起，
         * 或者 ROM 把进程丢进 freezer cgroup，这条线程就停了 —— 这就是「有时候不生效」的来源。
         */
        private const val FREEZE_GAP_MS = 5_000L

        /**
         * wake lock 的自动释放超时：正常运行时 tick 每帧续期，看不出差别；
         * 异常路径（崩溃 / onDestroy 没执行 / force stop）最多持锁这么久，不会永久占用。
         */
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L

        /**
         * 真实运行状态，供 UI 读取（进程内共享）。
         * UI 如果只按「点了按钮」显示「模拟中」，provider 添加失败时会出现假成功。
         */
        @Volatile
        private var sRunning = false

        @Volatile
        private var sLastMessage: String? = null

        /**
         * 状态回调列表。
         *
         * 原来只有一个静态槽（`sStateCallback`）：A 实例销毁时调 `setStateCallback(null)`
         * 会把**别的实例**刚注册的回调一起清掉（分屏 / 多窗口 / 重建时序错开时必然踩到），
         * 表现为「模拟已经起来了，首页文案还是未开始」。
         * 改成注册表 + 弱引用：谁注册谁注销，Activity 漏注销也不会被它拖住。
         */
        private val sCallbacks = CopyOnWriteArrayList<WeakReference<StateCallback>>()

        /**
         * 服务当前是否在跑（UI 用它决定按钮文案）
         */
        @JvmStatic
        fun isRunning(): Boolean = sRunning

        /**
         * 最近一次状态说明（失败原因等）
         */
        @JvmStatic
        fun getLastMessage(): String? = sLastMessage

        /**
         * 注册状态回调（Activity 在 onCreate 里调）
         */
        @JvmStatic
        fun addStateCallback(callback: StateCallback?) {
            if (callback == null) {
                return
            }
            // 先去重，避免同一个实例重复注册导致回调触发多次
            sCallbacks.removeAll { it.get() == null || it.get() === callback }
            sCallbacks.add(WeakReference(callback))
        }

        /**
         * 注销状态回调（Activity 在 onDestroy 里调，只移除自己那一个）
         */
        @JvmStatic
        fun removeStateCallback(callback: StateCallback?) {
            if (callback == null) {
                return
            }
            sCallbacks.removeAll { it.get() == null || it.get() === callback }
        }

        /**
         * 更新静态运行状态并回调所有 UI（单个回调异常不能影响服务本身或其它回调）
         */
        private fun notifyState(running: Boolean, message: String?) {
            sRunning = running
            if (message != null) {
                sLastMessage = message
            }
            if (sCallbacks.isEmpty()) {
                return
            }
            // 先清理已被回收的弱引用，再逐个回调（CopyOnWrite 的迭代器不支持 remove）
            sCallbacks.removeAll { it.get() == null }
            for (ref in sCallbacks) {
                val callback = ref.get() ?: continue
                try {
                    callback.onStateChanged(running, message)
                } catch (_: Throwable) {
                    // 回调方异常不能影响服务本身
                }
            }
        }
    }

    /** provider 增删与写入 */
    private lateinit var providers: TestProviderController

    /** 坐标推进（静止 / 漂移） */
    private val drift = DriftSimulator()

    @Volatile
    private var latitude = 0.00

    @Volatile
    private var longitude = 0.00

    @Volatile
    private var runningFlags = false

    /** 是否开启位置漂移（每 tick 从设置里刷新） */
    @Volatile
    private var driftEnabled = false

    /**
     * 写入连续失败次数。用 AtomicInteger 而不是 volatile int：
     * `failureCount++` 是「读-改-写」三步，volatile 不保证原子性。
     */
    private val failureCount = AtomicInteger(0)

    /** 上一帧的 elapsedRealtime，用于发现「进程被冻结」导致的 tick 中断 */
    private var lastTickAtMs = 0L

    /** 前台服务只是「不被当普通后台进程回收」，CPU 该睡还是会睡；它保证息屏后照常写坐标 */
    private var wakeLock: PowerManager.WakeLock? = null

    /** onCreate 阶段就失败（例如缺少定位权限导致前台服务被拒绝）时，onStartCommand 直接退出 */
    @Volatile
    private var createFailed = false

    private var executor: ScheduledExecutorService? = null
    private var mockFuture: ScheduledFuture<*>? = null

    /**
     * 是否已经停过一次。正常退出会走两遍 `stopMock`：
     * `onTaskRemoved` → `stopMock(true)` → `stopSelf()` → `onDestroy()` → `stopMock(false)`。
     * 没有守卫时第二遍会再落一次盘（`commit`）、再移除一遍 provider、再回调一次 UI。
     */
    @Volatile
    private var stopped = false

    /**
     * 复用的两个 [Location] 实例。
     *
     * `setTestProviderLocation` 是同步 binder 调用，参数在调用期间就被 Parcel 化成快照，
     * 所以调用返回后可以继续改同一个对象 —— 不必每 200ms 新建两个（外加两个 Bundle）。
     */
    private val gpsFix = Location(LocationManager.GPS_PROVIDER)
    private val networkFix = Location(LocationManager.NETWORK_PROVIDER)

    /** GPS / NETWORK 共用的 extras（`satellites=7` 固定不变，没必要每帧新建） */
    private val satelliteExtras = Bundle().apply { putInt("satellites", 7) }

    /** 上一次做过 GCJ-02 → WGS-84 转换的输入与结果，静止模拟时直接命中缓存 */
    private var cachedGcjLat = Double.NaN
    private var cachedGcjLng = Double.NaN
    private var cachedWgsLat = 0.0
    private var cachedWgsLng = 0.0

    /**
     * 不支持绑定：服务只通过 startService / stopService 控制
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 初始化 provider 控制器与前台通知；定位权限缺失时标记失败，由 onStartCommand 直接退出
     */
    override fun onCreate() {
        super.onCreate()

        providers = TestProviderController(this) { provider -> generateFakeLocation(provider) }
        executor = Executors.newSingleThreadScheduledExecutor()

        try {
            startForeground(NOTIFICATION_ID, MockNotification.create(this))
        } catch (e: Exception) {
            // foregroundServiceType=specialUse 时，缺少 FOREGROUND_SERVICE_SPECIAL_USE 会抛 SecurityException
            Log.e(TAG, "startForeground error", e)
            createFailed = true
            notifyState(false, getString(R.string.service_error_foreground))
            // 服务是被 startForegroundService() 拉起来的，却没能在 5 秒内进入前台状态：
            // 系统随后会抛 ForegroundServiceDidNotStartInTimeException 把进程干掉。
            // 必须在这里立刻自我了断，只靠 onStartCommand 里的 stopSelf 已经晚了。
            stopSelf()
        }
    }

    /**
     * 解析 LATITUDE / LONGITUDE / MOCK 三个参数，决定启动还是停止模拟
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (createFailed) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null) {
            // START_STICKY：系统在进程被杀后重新拉起服务，此时 intent 为 null。
            // 上次落盘过坐标、且标记仍是「运行中」，就继续模拟；否则按停止处理。
            val target = MockStateStore.readMockTarget(this)
            if (target != null && MockStateStore.hasUncleanShutdown(this)) {
                Log.i(TAG, "onStartCommand: 被系统重启，恢复模拟 ${target[0]},${target[1]}")
                latitude = target[0]
                longitude = target[1]
                startMock()
                return START_STICKY
            }
            stopMock(true)
            return START_NOT_STICKY
        }

        val inputBundle = intent.getBundleExtra(INPUT_KEY)
        if (inputBundle == null) {
            // 有 intent 但没参数（例如别处直接 startService）：不能留一个只挂通知、不模拟的服务
            Log.w(TAG, "onStartCommand: 参数缺失，按停止处理")
            stopMock(true)
            return START_NOT_STICKY
        }

        latitude = inputBundle.getDouble("LATITUDE", 0.00)
        longitude = inputBundle.getDouble("LONGITUDE", 0.00)
        val mock = inputBundle.getBoolean("MOCK", false)

        Log.i(TAG, "传入的坐标为: $latitude,$longitude, mock=$mock")

        if (mock) {
            startMock()
        } else {
            stopMock(true)
        }

        // 不返回 NOT_STICKY：被系统回收时要让它把我们拉回来（onStartCommand 里用落盘坐标恢复）
        return START_STICKY
    }

    /**
     * 启动模拟定位
     */
    @Synchronized
    private fun startMock() {
        ensureExecutor()

        // 如果之前有任务，先停掉旧任务，避免重复调度
        stopMockTaskOnly()
        stopped = false

        // 关键：先算出「本 tick 要写入的坐标」，再初始化 provider，
        // 否则 init() 里那次初始注入会写进 (0,0)
        drift.reset(latitude, longitude)
        driftEnabled = AppSettings.isDriftEnabled(this)

        // 先把「运行中 + 目标坐标」同步落盘，再动 provider。
        // 顺序反过来的话：provider 已经加进 system_server、标记还只在内存里，
        // 这时进程被杀 → 下次启动看到「没有未正常退出」→ 残留 provider 永远不会被清，
        // 用户看到的是「没在模拟，但定位一直是假的，而且停不掉」。
        runningFlags = true
        failureCount.set(0)
        MockStateStore.persistRunningState(this, true, latitude, longitude)

        // 为防止 provider 状态残留，先清理再重建
        if (!providers.init()) {
            runningFlags = false
            // 回滚：一次写掉「不在运行 + 清坐标」，否则下次启动会误判成「有待恢复的模拟」
            MockStateStore.persistRunningState(this, false)
            val message = providers.lastError
                ?: getString(R.string.service_error_start_failed)
            Log.e(TAG, "startMock: $message")
            notifyState(false, message)
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (e: Exception) {
                Log.e(TAG, "stopForeground error", e)
            }
            stopSelf()
            return
        }

        // 持锁：前台服务只保证不被回收，CPU 该睡还是会睡；不持锁息屏后 tick 会停摆
        acquireWakeLock()
        // 进程被杀时 onDestroy/onTaskRemoved 可能根本不执行，
        // 靠系统闹钟在进程死后回来清 provider
        MockStateStore.writeHeartbeat(this)
        MockStateStore.scheduleWatchdog(this)

        mockFuture = executor?.scheduleWithFixedDelay(
            { mockTick() }, 0, MOCK_INTERVAL_MS, TimeUnit.MILLISECONDS
        )

        notifyState(true, getString(R.string.home_status_running))
        Log.d(TAG, "startMock: 模拟定位已启动")
    }

    /**
     * 每个 tick 向两个 provider 各写一次坐标。
     *
     * GPS 连续失败会先尝试自愈（重新 add provider），仍然失败就如实上报「已失效」并停掉自己。
     * 这样不会出现「界面显示模拟中、实际早就不生效」的假象。
     */
    private fun mockTick() {
        if (!runningFlags) {
            return
        }
        val p = providers
        try {
            // 心跳：告诉看门狗「我还活着」（限流 5s 写一次）
            MockStateStore.writeHeartbeat(this)

            // 续期 wake lock：acquire(timeout) 到期后系统会自动释放，
            // 每帧检查一次（isHeld 只是读字段），长时间模拟也不会掉锁
            acquireWakeLock()

            val nowMs = SystemClock.elapsedRealtime()
            if (lastTickAtMs != 0L && nowMs - lastTickAtMs > FREEZE_GAP_MS) {
                // 这一帧距离上一帧远超 200ms：进程被冻结或 CPU 睡过。
                // 期间 provider 可能已被系统清掉，先重建再补写，避免「看起来在跑其实早断了」。
                Log.w(TAG, "tick 中断 ${nowMs - lastTickAtMs}ms（冻结/休眠），重建 provider")
                synchronized(this) {
                    if (!runningFlags) {
                        return
                    }
                    // 复用优先：先直接 add（已存在即复用）并补一针，
                    // 只有失败才退回「先删后建」，避免冻结恢复时给目标应用一个 provider 消失的空窗
                    p.init(recreate = false)
                    acquireWakeLock()
                }
            }
            lastTickAtMs = nowMs

            // 先推进坐标（漂移开关在这里实时读取，改了设置下一 tick 就生效）
            driftEnabled = AppSettings.isDriftEnabled(this)
            drift.update(nowMs, driftEnabled, latitude, longitude)

            p.writeNetwork()

            if (p.writeGps()) {
                failureCount.set(0)
                return
            }

            val failures = failureCount.incrementAndGet()
            Log.w(TAG, "GPS 模拟写入失败，连续第 $failures 次")

            if (failures == HEAL_AFTER_FAILURES) {
                // provider 可能被外部移除了（例如用户点了停止又马上开始、或被别的入口清理）
                synchronized(this) {
                    if (!runningFlags) {
                        return
                    }
                    Log.w(TAG, "尝试重新初始化 provider 自愈")
                    if (p.init(recreate = false)) {
                        failureCount.set(0)
                    }
                }
            } else if (failures >= MAX_FAILURES) {
                // 原因一定要带出来：只报「模拟失效」，用户根本不知道是被取消了
                // 「模拟位置信息应用」、provider 被别的应用占用，还是定位权限被回收
                val reason = p.lastWriteError
                Log.e(TAG, "GPS 模拟持续失败 $failures 次，停止服务。最近一次原因: $reason")
                runningFlags = false
                MockStateStore.persistRunningState(this, false)
                stopMockTaskOnly()
                var message = getString(R.string.service_error_invalid)
                if (!reason.isNullOrEmpty()) {
                    val shortReason =
                        if (reason.length > 80) reason.substring(0, 80) + "…" else reason
                    message = "$message（$shortReason）"
                }
                notifyState(false, message)
                stopSelf()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "模拟定位执行异常", e)
        }
    }

    /**
     * 生成模拟位置（用本 tick 算好的坐标，GPS / NETWORK 共用）。
     *
     * 关闭漂移时是静止点（speed=0/bearing=0）；打开漂移时 speed/bearing 与位移一致，
     * 保证 getSpeed()、以及「相邻两次定位的距离/时间」推算出来的速度都对得上。
     *
     * 热路径：每秒 5 次 × 2 个 provider。因此 Location 实例与 extras 都是复用的，
     * 坐标转换也只在「GCJ-02 坐标真的变了」时才做 —— 静止模拟下每帧都省掉两次
     * `gcj02_To_Gps84`（十几次 sin/sqrt）。
     */
    private fun generateFakeLocation(provider: String): Location {
        val gcjLat = drift.latitude
        val gcjLng = drift.longitude
        if (gcjLat != cachedGcjLat || gcjLng != cachedGcjLng) {
            // 选点来自高德（GCJ-02），Android 定位结果要求 WGS-84
            val wgs = LocationUtil.gcj02_To_Gps84(gcjLat, gcjLng)
            cachedWgsLat = wgs[0]
            cachedWgsLng = wgs[1]
            cachedGcjLat = gcjLat
            cachedGcjLng = gcjLng
        }

        val fakeLocation = if (provider == LocationManager.GPS_PROVIDER) gpsFix else networkFix
        fakeLocation.accuracy = drift.getAccuracy(driftEnabled)
        fakeLocation.speed = drift.speed
        fakeLocation.bearing = drift.bearing
        fakeLocation.altitude = ALTITUDE_METERS
        fakeLocation.time = System.currentTimeMillis()
        fakeLocation.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        fakeLocation.extras = satelliteExtras
        fakeLocation.latitude = cachedWgsLat
        fakeLocation.longitude = cachedWgsLng
        return fakeLocation
    }

    /**
     * 停止模拟定位
     */
    @Synchronized
    private fun stopMock(stopService: Boolean) {
        if (stopped) {
            // 已经停过：正常退出路径里 onTaskRemoved → stopSelf → onDestroy 会再进来一次，
            // 再来一遍会多一次 commit 落盘、多一次 provider 移除和 UI 回调
            if (stopService) {
                stopSelf()
            }
            return
        }
        stopped = true
        Log.d(TAG, "stopMock: 停止模拟")
        runningFlags = false
        failureCount.set(0)
        // 正常停止：先撤锁，再一次性写掉「不在运行 + 清坐标」，避免下次粘性重启误恢复
        releaseWakeLock()
        MockStateStore.persistRunningState(this, false)

        stopMockTaskOnly()

        try {
            providers.removeAll()
        } catch (e: Exception) {
            Log.e(TAG, "removeAll error", e)
        }

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.e(TAG, "stopForeground error", e)
        }

        notifyState(false, null)

        // 正常停止：撤掉看门狗闹钟，避免系统里多跑一个无用的闹钟
        MockStateStore.cancelWatchdog(this)

        if (stopService) {
            stopSelf()
        }
    }

    /**
     * 只停止定时任务，不清理 provider
     */
    @Synchronized
    private fun stopMockTaskOnly() {
        mockFuture?.cancel(true)
        mockFuture = null
    }

    /**
     * 确保线程池可用
     */
    @Synchronized
    private fun ensureExecutor() {
        val current = executor
        if (current == null || current.isShutdown || current.isTerminated) {
            executor = Executors.newSingleThreadScheduledExecutor()
        }
    }

    /**
     * 持一个 PARTIAL_WAKE_LOCK：只保 CPU 不睡，不点屏幕。
     *
     * 没有它的时候，息屏 / Doze 会让 200ms 的 tick 停掉 → 目标应用收不到新的定位回调，
     * `Location` 的时间戳也不再刷新，表现就是「有时候不生效」。
     * 注意：ROM 把进程放进 freezer cgroup（MIUI 省电策略「限制」）时持锁也没用，
     * 那种情况只能靠把本应用加进省电白名单。
     *
     * 用 `acquire(timeout)` 而不是无参 `acquire()`：无参版本不会自动释放，
     * 一旦走到异常路径（崩溃、onDestroy 没执行、被 force stop）就会一直占着 CPU 唤醒锁。
     * 带超时之后最多持锁 [WAKE_LOCK_TIMEOUT_MS]，正常运行由 [mockTick] 每帧续期。
     */
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
            val lock = wakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "FakeLocation:mock"
            ).apply { setReferenceCounted(false) }.also { wakeLock = it }
            if (lock.isHeld) {
                // 已经持锁就不要再 acquire：每次 acquire 都会重置自动释放计时，
                // 等于把「带超时」退化成「永久持锁」
                return
            }
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            Log.i(
                TAG,
                "acquireWakeLock: 保持 CPU 唤醒，息屏后继续写入坐标（"
                        + (WAKE_LOCK_TIMEOUT_MS / 60_000L) + " 分钟自动续期）"
            )
        } catch (e: Throwable) {
            Log.w(TAG, "acquireWakeLock 忽略异常: $e")
        }
    }

    /**
     * 释放 wake lock（没持有时是空操作）
     */
    private fun releaseWakeLock() {
        try {
            val lock = wakeLock
            if (lock != null && lock.isHeld) {
                lock.release()
                Log.i(TAG, "releaseWakeLock: 已释放")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "releaseWakeLock 忽略异常: $e")
        }
    }

    /**
     * 构建常驻通知（保留这个公开方法，供外部按需复用）
     */
    fun getNotification(): Notification = MockNotification.create(this)

    /**
     * 服务销毁：停止模拟（移除 provider）、关闭线程池。
     *
     * 注意：进程被系统强杀时这个回调不会执行，残留 provider 由下次启动兜底清理。
     */
    override fun onDestroy() {
        stopMock(false)
        MockStateStore.cancelWatchdog(this)
        releaseWakeLock()
        wakeLock = null

        // 先停线程池并**等它真正结束**，再考虑后续收尾。
        // shutdownNow() 只是发中断：mockTick 可能正卡在 setTestProviderLocation 的 binder 里。
        // 这个等待发生在主线程（Service.onDestroy 在主线程），所以上限只给 200ms ——
        // mockTick 每帧都有 runningFlags / 局部快照兜底，不需要死等一秒。
        val oldExecutor = executor
        executor = null
        if (oldExecutor != null) {
            oldExecutor.shutdownNow()
            try {
                if (!oldExecutor.awaitTermination(200, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "onDestroy: 模拟线程未在 200ms 内结束，继续销毁")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        super.onDestroy()
    }

    /**
     * 应用被任务管理器划掉时，这是「被杀」路径里唯一还来得及跑的回调：
     * 停掉定时任务、移除 test provider、撤掉通知，把定位交还系统。
     *
     * 如果是被系统直接强杀（没走这里），provider 会残留 —— 由
     * [MockStateStore.cleanStaleTestProviders] 在下次进程启动时兜底清理。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(TAG, "onTaskRemoved: 应用任务被移除，停止模拟并清理 provider")
        stopMock(true)
        super.onTaskRemoved(rootIntent)
    }
}
