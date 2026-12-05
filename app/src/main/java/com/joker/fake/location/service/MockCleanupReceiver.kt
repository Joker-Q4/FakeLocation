package com.joker.fake.location.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.joker.fake.location.utils.BackgroundExecutors

/**
 * 模拟定位的「看门狗」：服务进程被系统杀掉后，靠它把残留的 test provider 清掉。
 *
 * 为什么需要它：`Service.onTaskRemoved` / `onDestroy` 并不是可靠的「被杀」信号 ——
 * 很多 ROM 从最近任务划掉应用时直接按 force-stop 语义处理，进程内两个回调都不会执行；
 * 被系统因内存压力回收时更不会有任何回调。这两种情况下 provider 会留在 system_server 里
 * 继续顶替真实 GPS，表现就是别的应用（导航）里位置一直停在最后一次模拟点不动。
 *
 * 做法：服务运行期间每 [MockStateStore.WATCHDOG_INTERVAL_MS] 排一次
 * AlarmManager 闹钟并持续写心跳；闹钟触发时如果发现**进程已经不在了**就清理 provider。
 * 闹钟由系统持有，进程被杀后依然会触发。只有 force-stop 会连闹钟一起取消，
 * 那种情况由 `FakeApplication.onCreate()` 下次启动时兜底。
 *
 * 判定只看 `MockLocationService.isRunning()`（进程内静态）：
 * receiver 默认跑在本应用进程里，进程被杀后重新拉起时它恒为 `false`；
 * 为 `true` 就说明服务还活着 —— 此时的「心跳过期」只可能是进程被 freeze 或被 Doze 拖住，
 * 不能据此清 provider（详见 [onReceive] 里的注释）。
 *
 * @author Joker
 * @since 2026-11-30
 */
class MockCleanupReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "MockCleanupReceiver"

        /** 看门狗闹钟的 action（只在本应用内部使用，不导出） */
        const val ACTION_WATCHDOG = "com.joker.fake.location.action.MOCK_WATCHDOG"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_WATCHDOG) {
            return
        }
        val running = MockLocationService.isRunning()
        val heartbeat = MockStateStore.getLastHeartbeat(context)

        if (running) {
            // 服务还活着 → 心跳过期不代表死了。
            // `setAndAllowWhileIdle` 在 Doze 下最快 15 分钟才响一次（远大于 3 分钟的心跳阈值），
            // 一响必然「过期」；而进程还活着，provider 就是**正在生效**的。
            // 这里清掉等于把模拟打断、让目标应用当场回到真实定位，所以只续排。
            val silentMs = if (heartbeat > 0) {
                System.currentTimeMillis() - heartbeat
            } else {
                -1L
            }
            // 这条每 60s 就会走一次，用 d 级：release 里被 -assumenosideeffects 丢掉，不刷日志
            Log.d(TAG, "watchdog: 服务存活（心跳 ${silentMs}ms 前），续排下一次")
            MockStateStore.scheduleWatchdog(context)
            return
        }

        // 新进程里 isRunning() 恒为 false：老进程已经不在了，清残留后不用再盯。
        // 用 goAsync() 避免在 onReceive 主线程里做 IPC。
        val pendingResult: PendingResult = goAsync()
        BackgroundExecutors.execute {
            try {
                MockStateStore.removeTestProvidersNow(context)
                MockStateStore.clearUncleanShutdown(context)
                // 用 w 级：这是一次真实的「替死进程收尾」，release 里要能在 logcat 看到，
                // 否则用户报「模拟突然失效」时没法确认是不是看门狗干的
                Log.w(TAG, "watchdog: 服务已不在，已清理残留 provider")
            } catch (e: Throwable) {
                Log.w(TAG, "watchdog 清理失败: $e")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
