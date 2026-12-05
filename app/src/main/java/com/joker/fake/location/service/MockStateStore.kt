package com.joker.fake.location.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.util.Log
import androidx.core.content.edit
import com.joker.fake.location.service.MockStateStore.HEARTBEAT_WRITE_INTERVAL_MS
import com.joker.fake.location.utils.BackgroundExecutors

/**
 * 模拟状态与看门狗（从 [MockLocationService] 拆出来的静态职责块）。
 *
 * 这里只做三件事，都和「服务实例」无关，因此更适合放在独立类里：
 * 1. 运行状态的落盘与自检（判断上次是否没正常退出）；
 * 2. test provider 的残留清理；
 * 3. 看门狗闹钟的排/撤与心跳读写。
 *
 * 这样 [MockLocationService] 只剩下「造坐标、写 provider、维护通知」三件事。
 *
 * 注意：本类里几个状态写入统一用同步落盘（`edit(commit = true)`）而不是异步的 `apply()`：
 * 这些标记就是「进程随时可能被杀」时的唯一凭据，晚一步落盘等于没写。
 *
 * @author Joker
 * @since 2025-07-12
 */
@SuppressLint("ApplySharedPref")
object MockStateStore {

    /**
     * 运行时状态快照：一次 SharedPreferences 读取拿到三个值。
     *
     * 原来 `hasUncleanShutdown` / `readMockTarget` / `getLastHeartbeat` 各读一次，
     * 首页 `onResume` 一个回调里就是 3 次读；合起来只读一次。
     */
    class RuntimeState(
        @JvmField val uncleanShutdown: Boolean,
        @JvmField val mockTarget: DoubleArray?,
        @JvmField val lastHeartbeatMs: Long
    )

    private const val TAG = "MockStateStore"

    /** 需要伪造的两个 provider */
    @JvmField
    val PROVIDERS: Array<String> = arrayOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER
    )

    /** 看门狗检查间隔：服务运行期间每这么久检查一次「进程是否还活着」 */
    const val WATCHDOG_INTERVAL_MS = 60_000L

    /** 心跳超过这么久没更新就认为模拟进程已经死了 */
    const val HEARTBEAT_STALE_MS = 180_000L

    /** 心跳写盘间隔（mock 每 200ms 一帧，不能每帧都写 prefs） */
    private const val HEARTBEAT_WRITE_INTERVAL_MS = 5_000L

    private const val STATE_PREFS = "mock_service_state"
    private const val KEY_RUNNING = "running"
    private const val KEY_LAST_HEARTBEAT = "last_heartbeat"
    private const val KEY_MOCK_TARGET = "mock_target"
    private const val WATCHDOG_REQUEST_CODE = 0x51

    /** 上次心跳落盘时间（进程内）；startMock 在主线程、tick 在后台线程，都要读写 */
    @Volatile
    private var sLastHeartbeatWriteMs = 0L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    /**
     * 上一次运行是否没有正常结束（进程被杀、被 OEM 清理）。
     *
     * 这种情况系统里可能还留着 test provider，表现为「没在模拟但定位还是假的，还停不掉」。
     */
    @JvmStatic
    fun hasUncleanShutdown(context: Context?): Boolean {
        return (context != null) && try {
            prefs(context).getBoolean(KEY_RUNNING, false)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 清理「上次没正常结束」的标记。
     */
    @JvmStatic
    fun clearUncleanShutdown(context: Context?) {
        if (context == null) {
            return
        }
        try {
            prefs(context).edit(commit = true) { putBoolean(KEY_RUNNING, false) }
        } catch (e: Throwable) {
            Log.w(TAG, "clearUncleanShutdown 忽略异常: $e")
        }
    }

    /**
     * 后台线程清理系统里残留的 test provider（没有残留时会静默失败）。
     *
     * 进程被系统强杀时 `onDestroy` / `onTaskRemoved` 都可能来不及执行，
     * provider 会留在 system_server 里继续顶替真实 GPS —— 表现就是别的应用（比如导航）
     * 里位置一直停在最后一次模拟点不动。进程都没了没法自救，只能在下次启动的最早时机清掉。
     */
    @JvmStatic
    fun cleanStaleTestProviders(context: Context?) {
        if (context == null) {
            return
        }
        val appContext = context.applicationContext
        // 走进程级共享的单线程执行器：不再每次裸起一个 Thread，
        // 两次清理任务也天然不会并发（一个删到一半另一个又删）
        BackgroundExecutors.execute {
            try {
                removeTestProvidersNow(appContext)
            } catch (e: Throwable) {
                Log.w(TAG, "cleanStaleTestProviders 忽略异常: $e")
            }
        }
    }

    /**
     * 同步移除两个 test provider（允许在任意线程调用；看门狗接收器用它）
     */
    @JvmStatic
    fun removeTestProvidersNow(context: Context?) {
        if (context == null) {
            return
        }
        val lm = context.applicationContext
            .getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        for (providerName in PROVIDERS) {
            try {
                lm.removeTestProvider(providerName)
                Log.i(TAG, "已移除残留 provider: $providerName")
            } catch (_: Throwable) {
                // provider 本来就不存在时会抛 IllegalArgumentException，属正常情况
            }
        }
    }

    /**
     * 排下一次看门狗闹钟。
     *
     * 用 `setAndAllowWhileIdle` 而不是精确闹钟：不需要 SCHEDULE_EXACT_ALARM 权限，
     * Doze 下也能触发，但同类闹钟在 Doze 里最快也要 15 分钟才响一次 —— 远大于
     * [HEARTBEAT_STALE_MS]，所以接收器那边不能把「心跳过期」当成进程已死
     * （见 [MockCleanupReceiver] 里 onReceive 的注释）。
     * 闹钟由 system_server 持有，本进程被杀后依然会触发 —— 这是拿不到 onDestroy 时唯一的补救。
     */
    @JvmStatic
    fun scheduleWatchdog(context: Context?) {
        if (context == null) {
            return
        }
        try {
            val am = context.applicationContext
                .getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + WATCHDOG_INTERVAL_MS,
                buildWatchdogIntent(context)
            )
        } catch (e: Throwable) {
            Log.w(TAG, "scheduleWatchdog 忽略异常: $e")
        }
    }

    /**
     * 取消看门狗（正常停止模拟时调用，避免多跑一个无用的闹钟）
     */
    @JvmStatic
    fun cancelWatchdog(context: Context?) {
        if (context == null) {
            return
        }
        try {
            val am = context.applicationContext
                .getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(buildWatchdogIntent(context))
        } catch (e: Throwable) {
            Log.w(TAG, "cancelWatchdog 忽略异常: $e")
        }
    }

    private fun buildWatchdogIntent(context: Context): PendingIntent {
        val intent = Intent(context, MockCleanupReceiver::class.java)
            .setAction(MockCleanupReceiver.ACTION_WATCHDOG)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(context, WATCHDOG_REQUEST_CODE, intent, flags)
    }

    /**
     * 最近一次心跳时间（毫秒时间戳），0 表示从未写过
     */
    @JvmStatic
    fun getLastHeartbeat(context: Context?): Long {
        if (context == null) {
            return 0L
        }
        return try {
            prefs(context).getLong(KEY_LAST_HEARTBEAT, 0L)
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * 写心跳（每 [HEARTBEAT_WRITE_INTERVAL_MS] 才真正落盘一次，避免每帧都写 prefs）
     */
    @JvmStatic
    fun writeHeartbeat(context: Context?) {
        if (context == null) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - sLastHeartbeatWriteMs < HEARTBEAT_WRITE_INTERVAL_MS) {
            return
        }
        sLastHeartbeatWriteMs = now
        try {
            prefs(context).edit { putLong(KEY_LAST_HEARTBEAT, now) }
        } catch (e: Throwable) {
            Log.w(TAG, "writeHeartbeat 忽略异常: $e")
        }
    }

    /**
     * 一次读取拿到「是否未正常退出 + 落盘坐标 + 心跳」三个值。
     */
    @JvmStatic
    fun readRuntimeState(context: Context?): RuntimeState {
        if (context == null) {
            return RuntimeState(false, null, 0L)
        }
        return try {
            val p = prefs(context)
            RuntimeState(
                uncleanShutdown = p.getBoolean(KEY_RUNNING, false),
                mockTarget = parseTarget(p.getString(KEY_MOCK_TARGET, null)),
                lastHeartbeatMs = p.getLong(KEY_LAST_HEARTBEAT, 0L)
            )
        } catch (e: Throwable) {
            RuntimeState(false, null, 0L)
        }
    }

    /**
     * 一次同步写入「运行标志 + 坐标」。
     *
     * `running = true` 时连坐标一起写；`running = false` 时顺手把坐标清掉（等价于 [clearMockTarget]）。
     * 原来这两件事是两次独立 `commit()`，在 `startMock` / `stopMock` 的主线程上就是两次同步磁盘写，
     * 而且中间还有「标记写了、坐标没写」的窗口。
     */
    @JvmStatic
    fun persistRunningState(
        context: Context?,
        running: Boolean,
        latitude: Double = 0.0,
        longitude: Double = 0.0
    ) {
        if (context == null) {
            return
        }
        try {
            prefs(context).edit(commit = true) {
                putBoolean(KEY_RUNNING, running)
                if (running) {
                    putString(KEY_MOCK_TARGET, "$latitude,$longitude")
                } else {
                    remove(KEY_MOCK_TARGET)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "persistRunningState 忽略异常: $e")
        }
    }

    /**
     * 解析 `"lat,lng"` 形式的落盘坐标；格式不对返回 null
     */
    private fun parseTarget(raw: String?): DoubleArray? {
        if (raw == null) {
            return null
        }
        return try {
            val comma = raw.indexOf(',')
            if (comma <= 0) {
                return null
            }
            doubleArrayOf(
                raw.substring(0, comma).toDouble(),
                raw.substring(comma + 1).toDouble()
            )
        } catch (e: Throwable) {
            null
        }
    }


    /**
     * 读回上次落盘的模拟坐标；没存过或格式不对返回 null
     */
    @JvmStatic
    fun readMockTarget(context: Context?): DoubleArray? {
        if (context == null) {
            return null
        }
        return try {
            parseTarget(prefs(context).getString(KEY_MOCK_TARGET, null))
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 正常停止时清掉坐标，避免下次粘性重启误恢复。
     *
     * 同样同步落盘：清完立刻可能被系统重启服务，异步写会读到旧值。
     */
    @JvmStatic
    fun clearMockTarget(context: Context?) {
        if (context == null) {
            return
        }
        try {
            prefs(context).edit(commit = true) { remove(KEY_MOCK_TARGET) }
        } catch (e: Throwable) {
            Log.w(TAG, "clearMockTarget 忽略异常: $e")
        }
    }
}
