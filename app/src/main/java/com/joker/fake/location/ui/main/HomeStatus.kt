package com.joker.fake.location.ui.main

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.fuck.e.R
import com.joker.fake.location.XConstant
import com.joker.fake.location.service.MockLocationService
import com.joker.fake.location.service.MockStateStore
import com.joker.fake.location.utils.ToastUtil
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 首页的状态与系统设置辅助（原来拆成 HomeStatus + HomeBatteryHelper 两个类）。
 *
 * 它们服务的都是同一件事：把「服务真实状态 / 系统电池策略」翻译成首页上的文案与动作，
 * 拆成两个文件反而让 MainActivity 每次都要同时 import 两边，合并到这里。
 *
 * @author Joker
 * @since 2025-07-12
 */
object HomeStatus {

    private const val TAG = "HomeStatus"

    /**
     * 「已停止模拟」提示的去抖窗口。
     *
     * 停止按钮是常驻的（状态不对时也要能按），用户连点几次就会连弹几条一模一样的
     * Toast —— 系统会把它们排队慢慢播，最后一条要等好几秒才消失。
     * 这个窗口内的重复调用只提示一次。
     */
    private const val STOPPED_TOAST_DEBOUNCE_MS = 1500L

    /** 上一次弹出「已停止模拟」的时间戳（`SystemClock.uptimeMillis()`） */
    private var lastStoppedToastAt = 0L

    // ==================== 模拟状态显示与校准 ====================

    /**
     * 更新模拟状态显示。
     *
     * 注意：这里**不**根据状态禁用「停止模拟」。
     * 之前用 isRunning() 去置灰停止按钮，一旦状态判断和系统实际不符
     * （服务被系统杀掉、provider 残留），用户就彻底没法停了。
     * 停止按钮必须永远是「逃生出口」。
     */
    @JvmStatic
    fun update(activity: MainActivity, viewModel: MainActivityViewModel, running: Boolean) {
        viewModel.mockStatus.value = activity.getString(
            if (running) R.string.home_status_running else R.string.home_status_idle
        )

        // 状态指示点：颜色取自主题 token，且状态同时有文字说明（不只靠颜色）
        val statusDot = activity.viewBinding.statusDot
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.OVAL
        drawable.setColor(
            ContextCompat.getColor(
                activity,
                if (running) R.color.md_tertiary else R.color.md_on_surface_variant
            )
        )
        statusDot.background = drawable
    }

    /**
     * 用系统里的真实情况校准 UI 状态。
     *
     * 典型故障：服务被系统/OEM 清理杀掉，但 test provider 留在系统里，
     * 于是定位还是假的、通知没了、UI 显示「未开始」，还停不掉。
     * 这里通过「落盘的运行标志」+「系统是否还在吐 mock 定位」两个信号检测残留，并自动清理。
     *
     * 性能：落盘状态**一次**读齐（[MockStateStore.readRuntimeState]），
     * 而「系统是否还在吐 mock 定位」要发 2 次 binder（`getLastKnownLocation`），
     * 放到后台线程做，主线程先按「未开始」显示，不卡这一帧。
     */
    @JvmStatic
    fun syncFromSystem(activity: MainActivity, viewModel: MainActivityViewModel) {
        if (MockLocationService.isRunning()) {
            update(activity, viewModel, true)
            return
        }

        // 一次 SharedPreferences 读取拿到「未正常退出 / 落盘坐标 / 心跳」三个值
        val state = MockStateStore.readRuntimeState(activity)

        if (state.uncleanShutdown && state.mockTarget != null) {
            // 有落盘坐标 + 运行标记：上次是「模拟中被杀」，服务可能正等着被 START_STICKY 拉起来。
            // 这时不能立刻清理 —— 清标记会把恢复所需的状态一起清掉，清 provider 会删掉服务刚重建的。
            // 但「等服务重启」不能无限期等：用户 force stop、系统禁止后台重启时服务永远不会回来，
            // 所以用心跳给一个上限（4 个心跳周期 ≈ 12 分钟）。
            val neverRecovered = state.lastHeartbeatMs <= 0 ||
                    (System.currentTimeMillis() - state.lastHeartbeatMs) >
                    MockStateStore.HEARTBEAT_STALE_MS * 4
            if (!neverRecovered) {
                Log.i(TAG, "检测到待恢复的模拟（进程被杀），等服务重启后再校准")
                return
            }
            Log.w(TAG, "检测到待恢复的模拟但心跳已过期，判定服务不会恢复，开始清理残留")
            cleanupStaleProviders(activity)
            MockStateStore.clearUncleanShutdown(activity)
            MockStateStore.clearMockTarget(activity)
            update(activity, viewModel, false)
            return
        }

        if (state.uncleanShutdown) {
            // 有运行标记但没落盘坐标：上次启动没走到落盘就被杀了，直接清
            Log.w(TAG, "检测到上次模拟未正常结束（无落盘坐标），清理残留 provider")
            cleanupStaleProviders(activity)
            MockStateStore.clearUncleanShutdown(activity)
            update(activity, viewModel, false)
            return
        }

        // 剩下的情况要问系统「是否还在吐 mock 定位」（2 次 binder）→ 丢后台，先按「未开始」显示
        update(activity, viewModel, false)
        checkStaleMockInBackground(activity, viewModel)
    }

    /** 后台线程池：只用来做「系统是否还在吐 mock 定位」这类 IPC 查询 */
    private val stateChecker: ExecutorService by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "mock-state-check").apply { isDaemon = true }
        }
    }

    /**
     * 后台检查系统里是否残留 mock 定位；命中才回主线程清理并刷新。
     *
     * 只把 `applicationContext` 带进后台线程，不把 Activity 绑上去 ——
     * 否则查询还没回来、Activity 已经销毁时就成了泄漏。
     */
    private fun checkStaleMockInBackground(
        activity: MainActivity,
        viewModel: MainActivityViewModel
    ) {
        val appContext = activity.applicationContext
        stateChecker.execute {
            val stale = try {
                MockCapability.hasStaleMockLocation(appContext)
            } catch (e: Throwable) {
                Log.w(TAG, "hasStaleMockLocation 查询失败: $e")
                false
            }
            if (!stale) {
                return@execute
            }
            activity.runOnUiThread {
                // 回到主线程时 Activity 可能已经走了
                if (activity.isFinishing || activity.isDestroyed) {
                    return@runOnUiThread
                }
                Log.w(TAG, "系统仍在返回 mock 定位，清理残留 provider")
                cleanupStaleProviders(activity)
                MockStateStore.clearUncleanShutdown(activity)
                update(activity, viewModel, false)
            }
        }
    }

    /**
     * 停止模拟：服务在不在都要做，顺手强制清掉残留 provider
     */
    @JvmStatic
    fun stopAndCleanup(activity: MainActivity, viewModel: MainActivityViewModel) {
        try {
            activity.stopService(Intent(activity, MockLocationService::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "stopService error", e)
        }
        cleanupStaleProviders(activity)
        update(activity, viewModel, false)
        // 去抖：连点「停止模拟」只提示一次（见 STOPPED_TOAST_DEBOUNCE_MS）
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastStoppedToastAt >= STOPPED_TOAST_DEBOUNCE_MS) {
            lastStoppedToastAt = now
            ToastUtil.show(R.string.home_toast_stopped)
        }
    }

    /**
     * 后台清理残留的 test provider（确保不影响真实定位）
     */
    @JvmStatic
    fun cleanupStaleProviders(context: Context) {
        MockStateStore.cleanStaleTestProviders(context)
    }

    // ==================== 电池策略 ====================

    /**
     * 是否已允许「忽略电池优化」（系统层面的无限制后台运行）。
     *
     * 注意：部分国产 ROM 的「无限制」是自家后台管理，和 AOSP 白名单不是同一套，
     * 这里可能仍然返回 false。所以它只用于提示，不阻塞开始模拟。
     */
    @JvmStatic
    fun isIgnoringOptimizations(context: Context?): Boolean {
        return context == null || try {
            val pm = context.applicationContext
                .getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm != null && pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (e: Throwable) {
            Log.w(TAG, "isIgnoringOptimizations 查询失败", e)
            // 查不到就别烦用户
            true
        }
    }

    /**
     * 用户是否选了「不再提示」——只提示一次，避免每次开始都弹框
     */
    @JvmStatic
    fun isPromptDisabled(context: Context?): Boolean {
        return context == null || context.applicationContext
            .getSharedPreferences(XConstant.Key.LOCATION, Context.MODE_PRIVATE)
            .getBoolean(XConstant.Key.BATTERY_PROMPT_DISABLED, false)
    }

    /**
     * 记住「电池策略已经处理过一次」，之后不再用弹框打断
     */
    @JvmStatic
    fun markPromptHandled(context: Context?) {
        if (context == null) {
            return
        }
        context.applicationContext
            .getSharedPreferences(XConstant.Key.LOCATION, Context.MODE_PRIVATE)
            .edit { putBoolean(XConstant.Key.BATTERY_PROMPT_DISABLED, true) }
    }

    /**
     * 打开系统的「忽略电池优化」设置。
     *
     * 优先用 [Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS] 直接弹出本应用的
     * 一键确认框（这需要清单里声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）。
     * 部分 ROM / 企业策略会禁掉这个 action，甚至直接抛 ActivityNotFoundException，
     * 所以拿到异常就退到 [Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS] 的列表页，
     * 让用户自己找；再失败才提示手动的路径文案。
     *
     * 为什么保留「直接申请」这条快路径：详见 AndroidManifest 中该权限的注释
     * （本项目是 LSPosed 模块，不经 Play 分发）。
     *
     * lint 的 BatteryLife 同时检查清单声明和这里的 action 用法，两者都已显式忽略。
     */
    @SuppressLint("BatteryLife")
    @JvmStatic
    fun openBatterySettings(activity: Activity?) {
        if (activity == null) {
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = "package:${activity.packageName}".toUri()
            activity.startActivity(intent)
        } catch (e: Throwable) {
            Log.w(TAG, "ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 不可用，退回设置列表", e)
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (tr: Throwable) {
                Log.w(TAG, "ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS 也不可用", tr)
                ToastUtil.show(R.string.battery_settings_manual_hint)
            }
        }
    }
}
