package com.joker.fake.location.settings

import android.os.SystemClock
import android.util.Log
import com.joker.fake.location.utils.TAG
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模块配置：hook 里读开关的唯一入口。
 * <p>
 * 配置只有一个来源 —— [XposedInterface.getRemotePreferences]。
 * 那份值由本应用写进 LSPosed 框架（见 [RemotePrefs]），存在框架进程里，
 * 所以本应用被杀掉/关掉都不影响读取。刷新只在后台线程执行，最多 3 秒一轮。
 * <p>
 * hook 回调里**只查内存**，任何 IO / 锁都不在 hook 线程上做：
 * {@code SystemProperties.get} 会在目标应用启动阶段（handleBindApplication →
 * Choreographer 初始化）就被调用，在那里同步读配置会把目标应用卡到 ANR。
 *
 * @author Joker
 * @since 2026-12-01
 */
internal class ModuleConfig(private val module: XposedInterface) {

    /**
     * 进程内的开关值缓存：hook 读取的**唯一**数据源，只在值变化时打日志。
     * <p>
     * 只查内存、只写 Boolean，读路径上**绝不做 IO、绝不加锁**。
     */
    private val settingCache = ConcurrentHashMap<String, Boolean>()

    /**
     * 后台刷新线程：唯一的 IO 就是向框架要一次 remote preferences。
     *
     * 刻意用**饿汉式**而不是 `by lazy`：热重载时旧代码要在 [shutdown] 里确定地把它停掉，
     * 懒加载会让「还没开始刷新」和「已经 shutdown」两种状态无法区分。
     * 单个守护线程的成本可以忽略。
     */
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FakeLocation-config").apply { isDaemon = true }
    }

    /**
     * 模块是否已经卸载（热重载时旧代码会被替换）。
     *
     * 置位后 [requestRefresh] 直接返回：旧代的 hooker 可能还会被在途调用触发，
     * 但已经 shutdown 的线程池再 execute 会抛 RejectedExecutionException 并刷日志。
     */
    @Volatile
    private var stopped = false

    /**
     * 停掉后台线程（热重载 `onHotReloading` 调用）。
     *
     * 不停的话旧 classloader 会被这条线程的 Runnable、以及它持有的 [module] 引用钉住，
     * 每热重载一次就多一份泄漏。
     */
    fun shutdown() {
        stopped = true
        executor.shutdownNow()
    }

    /** 是否已有一轮刷新在排队/执行（同一时刻只跑一轮） */
    private val refreshQueued = AtomicBoolean(false)

    /** 上一轮刷新的开始时间（elapsedRealtime），用于限流 */
    @Volatile
    private var lastRefreshAt = 0L

    /** 自检是否已经打过日志 */
    @Volatile
    private var selfCheckDone = false

    /**
     * 某个 hook 开关是否打开。
     *
     * 只查内存（[settingCache]），读不到就用 [HookToggle.default] 兜底 ——
     * hook 线程上不允许任何 IO。
     */
    fun isEnabled(toggle: HookToggle): Boolean = readSetting(toggle.key, toggle.default)

    /** 统一日志出口：省掉每处重复的 `module.log(…, TAG, …)` */
    private fun log(priority: Int, message: String) = module.log(priority, TAG, message)

    /**
     * 安排一次后台刷新 —— hook 线程只做这一步，立刻返回。
     * <p>
     * 三条硬约束：同一时刻只有一轮在跑；相邻两轮间隔不少于 [REFRESH_INTERVAL_MS]；
     * IO 只发生在 [executor] 上。
     */
    fun requestRefresh() {
        if (stopped || refreshQueued.get()) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshAt < REFRESH_INTERVAL_MS) {
            return
        }
        // 先抢到"排队中"标志，再推进时间戳。
        // 反过来的话，CAS 失败（已有一轮在跑）时时间戳已经被推走，
        // 这一次请求就被静默丢弃并且 3 秒内不会再试 —— 开关改了要等更久才生效。
        if (!refreshQueued.compareAndSet(false, true)) {
            return
        }
        lastRefreshAt = now
        try {
            executor.execute { refreshOnce() }
        } catch (e: Throwable) {
            refreshQueued.set(false)
            log(Log.WARN, "[FakeLocation] schedule config refresh failed: ${e.message}")
        }
    }

    /**
     * 读开关：只查内存，永不阻塞。
     * <p>
     * 这是整个模块最热的路径（{@code SystemProperties.get}、{@code Location.set} 都会走到），
     * 所以只做一次 ConcurrentHashMap 查询 + 一次限流的刷新请求。
     */
    @Suppress("SameParameterValue")
    private fun readSetting(key: String, defaultValue: Boolean): Boolean {
        requestRefresh()
        return settingCache[key] ?: defaultValue
    }

    /**
     * 一轮配置刷新，**只在 [executor] 上执行**：只读框架的 remote preferences。
     */
    private fun refreshOnce() {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            if (!selfCheckDone) {
                selfCheckDone = true
                selfCheck()
            }
            val map = readFromRemotePreferences()
            if (map == null) {
                // 框架里是空表（本应用还没同步过 / 被清过数据）：开关必须回落到默认值。
                // 只打日志不清缓存的话，用户清数据重装后目标应用会一直沿用上一份旧值。
                if (settingCache.isNotEmpty()) {
                    val stale = HashMap(settingCache)
                    settingCache.clear()
                    log(
                        Log.INFO,
                        "[FakeLocation] config refresh: remote 为空，缓存回落默认值 $stale"
                    )
                } else {
                    log(
                        Log.WARN,
                        "[FakeLocation] config refresh: remote=0（框架里还没有值，先打开一次本应用）"
                    )
                }
            } else {
                val changed = publish(map)
                // 只在值真的变了时打日志。
                // LSPosed 的 log 是一次 binder 往返：以前每 3 秒一条「remote=N took=Kms」，
                // 对常驻目标应用就是持续给框架进程加负载，而且日志里全是噪音。
                if (changed > 0) {
                    log(
                        Log.INFO,
                        "[FakeLocation] config refresh: remote=${map.size} changed=$changed " +
                                "took=${SystemClock.elapsedRealtime() - startedAt}ms"
                    )
                }
            }
        } catch (e: Throwable) {
            log(Log.WARN, "[FakeLocation] refresh config failed: ${e.message}")
        } finally {
            refreshQueued.set(false)
        }
    }

    /**
     * 把一张配置表合并进内存缓存，只在值变化时打日志（高频 hook 不刷屏）
     *
     * @return 本轮的变更条数；0 表示和上一轮完全一致（调用方据此跳过汇总日志）
     */
    private fun publish(map: Map<String, *>): Int {
        var changed = 0
        map.forEach { (key, value) ->
            val bool = value as? Boolean ?: return@forEach
            if (settingCache.put(key, bool) != bool) {
                changed++
                log(Log.INFO, "[FakeLocation] setting [$key]=$bool source=remote")
            }
        }
        return changed
    }

    /**
     * 自检：模块 APK 信息 + 框架版本/能力（后台线程只跑一次）。
     * <p>
     * API 102 直接提供了 {@code getFrameworkName/Version} 与 {@code getFrameworkProperties}，
     * 不用再靠"读不到配置"去猜框架是否可用 —— {@code PROP_CAP_REMOTE} 就是
     * remote preferences 的能力位。
     */
    private fun selfCheck() {
        try {
            val info = module.moduleApplicationInfo
            log(
                Log.INFO,
                "[FakeLocation] module apk: pkg=${info.packageName} dataDir=${info.dataDir}"
            )
        } catch (e: Throwable) {
            log(Log.WARN, "[FakeLocation] getModuleApplicationInfo failed: ${e.message}")
        }
        try {
            val remote = (module.frameworkProperties and XposedInterface.PROP_CAP_REMOTE) != 0L
            log(
                Log.INFO,
                "[FakeLocation] framework: ${module.frameworkName} ${module.frameworkVersion}" +
                        "(code=${module.frameworkVersionCode}) api=${module.apiVersion} remote=$remote"
            )
        } catch (e: Throwable) {
            log(Log.WARN, "[FakeLocation] framework info failed: ${e.message}")
        }
    }

    /**
     * 唯一的配置通道：LSPosed 框架的 remote preferences。
     * <p>
     * 这份值是本应用推上去的，存在框架进程里，**与本应用是否存活无关**。
     * 只在后台线程调用。
     */
    private fun readFromRemotePreferences(): Map<String, *>? = try {
        module.getRemotePreferences(AppSettings.FILE).all
            .takeIf { it.isNotEmpty() }
            ?.let { HashMap(it) }
    } catch (e: Throwable) {
        log(Log.WARN, "[FakeLocation] remote preferences failed: ${e.message}")
        null
    }

    private companion object {
        /** 配置刷新最小间隔：改完开关最多这么久生效，同时压住后台 binder 频率 */
        const val REFRESH_INTERVAL_MS = 3000L
    }
}
