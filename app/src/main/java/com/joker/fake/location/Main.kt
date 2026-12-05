package com.joker.fake.location

import android.util.Log
import androidx.annotation.Keep
import com.fuck.e.BuildConfig
import com.joker.fake.location.hook.hookLocationMethods
import com.joker.fake.location.hook.hookSettingsIntMethods
import com.joker.fake.location.hook.hookSettingsMethods
import com.joker.fake.location.hook.processSystemProps
import com.joker.fake.location.hook.safe
import com.joker.fake.location.settings.ModuleConfig
import com.joker.fake.location.utils.TAG
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

/**
 * Xposed 模块入口（libxposed API 102）。
 *
 * 这里只做三件事：注册 hook、热重载时重装 hook、对不需要的进程调用 [detach]。
 * 具体分组在 `hook/` 包：
 * [hookLocationMethods]（模拟定位标记）、[hookSettingsMethods]（mock_location）、
 * [hookSettingsIntMethods]（开发者选项 / ADB）、[processSystemProps]（USB 状态）。
 * 开关读取与后台刷新在 [ModuleConfig] 里。
 *
 * **热重载（API 102）**：模块 APK 更新后框架会把本类重新实例化到新一代 classloader，
 * 但**不会重放** [onPackageLoaded] / `onPackageReady`。官方默认的 `onHotReloaded` 只把
 * 上一代 hook 全部 unhook —— 那等于"更新模块后反检测静默失效"。这里显式重装，
 * 并让每个 hook 带固定 id（见 `HookSupport.hookId`），重复安装是原子替换而不是叠加。
 *
 * 注意：`onPackageLoaded` 里**不读开关、不做任何 IO** ——
 * `SystemProperties.get` 会在目标应用启动阶段就被调用，读配置一旦阻塞就会把目标应用卡到 ANR。
 *
 * @author Joker
 * @since 2025-07-12
 */
@Keep
class Main : XposedModule() {

    private companion object {
        /** 系统进程在热重载回调里没有包名，借用 `android` 走「只装前两组 hook」的分支 */
        const val SYSTEM_PACKAGE = "android"
    }

    private val config: ModuleConfig by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ModuleConfig(this)
    }

    /**
     * 包加载回调：注册所有 hook，每个都包在 [safe] 里互不影响
     */
    override fun onPackageLoaded(param: PackageLoadedParam) {
        val packageName = param.packageName

        // 自己的进程不用 hook。detach()（API 102）是官方的「停止接收后续回调」：
        // 只 return 的话，同一进程里再加载别的包仍会回调进来，白跑一遍安装逻辑。
        if (isSelfPackage(packageName)) {
            log(Log.INFO, TAG, "[FakeLocation] self process, detach: $packageName")
            detach()
            return
        }

        // 自检：确认模块是否跑进这个应用。配置自检放在后台线程，别拖慢目标应用启动。
        log(Log.INFO, TAG, "[FakeLocation] loaded: pkg=$packageName api=$apiVersion")

        // 立刻排一轮后台配置刷新
        config.requestRefresh()

        installHooks(packageName, param.defaultClassLoader)
    }

    /**
     * 热重载前（在**旧**代码里回调）：把本代自己起的东西停干净，再放行。
     *
     * 返回值就是投票权：`true` = 声明旧代可以退休、允许框架继续重载；
     * `false` = 取消这次热重载（服务触发的那种会被框架报成 FAILED）。
     * 这里永远同意 —— 模块没有必须抵制的状态。
     *
     * 按 API 102 的契约，返回 `true` 之前要把「本代自己拥有的」资源清掉，否则旧
     * classloader 会一直被钉住：
     * - **线程**：唯一一个是 [ModuleConfig] 的后台刷新线程，它持有本代的 `XposedInterface`
     *   与 Runnable（见 [ModuleConfig.shutdown]），交给 `config.shutdown()` 即可；
     * - **native**：本模块没有 native 线程、没有 JNI 全局引用，不需要 `UnregisterNatives`
     *   或 `JNI_OnUnload`；
     * - **hook / 回调**：装进系统类的只有框架自己的 `HookHandle`（它的 hooker 持有 `config`），
     *   框架会把这些 handle 作为 `oldHookHandles` 交给 [onHotReloaded]，在那边全部
     *   `unhook()` 之后框架就不再持有旧代 —— 所以这里不用卸 hook。
     *
     * 用 `runCatching` 兜住 `shutdown()`：这个方法一抛，框架会把整次热重载判成失败，
     * 而「线程池没停掉」不该因此把用户永远卡在旧版本上。
     */
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        runCatching { config.shutdown() }
        // HotReloadingParam 只有 getExtras / setSavedInstanceState，连 processName 都没有
        // （它不继承 ModuleLoadedParam），所以这里只报阶段；包名留给 onHotReloaded 反推。
        log(Log.INFO, TAG, "[FakeLocation] hot reloading: old generation shutting down")
        return true
    }

    /**
     * 热重载后（**新**代码）：卸载上一代 hook，再按当前进程重新安装。
     *
     * 顺序是「先卸后装」而不是反过来：hook id 相同的情况下，先装会原子替换掉旧 hook，
     * 此时旧 handle 已失效，再对它 `unhook()` 的语义取决于框架实现（可能顺手带走新的那条）。
     * 先卸再装没有这种歧义；中间的空窗只有几条反射调用的时间，且在途调用用的是启动时的
     * hook chain 快照，不受影响。
     */
    override fun onHotReloaded(param: HotReloadedParam) {
        for (handle in param.oldHookHandles) {
            runCatching { handle.unhook() }
                .onFailure {
                    log(
                        Log.WARN,
                        TAG,
                        "[FakeLocation] unhook ${handle.executable.name} failed: ${it.message}"
                    )
                }
        }

        val packageName = packageNameOf(param)
        // 新一代的开关缓存还是空的，先把刷新排上（与 onPackageLoaded 对齐）
        config.requestRefresh()
        // 要 hook 的全是 Boot 类（Location / Settings / SystemProperties），
        // 新代码里拿不到目标应用的 classLoader 也不需要它，传 null 走 Class.forName 兜底。
        installHooks(packageName, null)
        log(
            Log.INFO,
            TAG,
            "[FakeLocation] hot reloaded: process=${param.processName} pkg=$packageName " +
                    "old=${param.oldHookHandles.size}"
        )
    }

    /**
     * 按进程类型安装 hook 分组。
     *
     * @param packageName 用于判断"要不要碰开发者模式/ADB"的包名
     * @param classLoader 目标应用的 classLoader；热重载路径拿不到，传 null
     */
    private fun installHooks(packageName: String, classLoader: ClassLoader?) {
        // 隐藏 mock 标记 + Settings 里的 mock_location
        safe("hookLocationMethods") { hookLocationMethods(classLoader, config) }
        safe("hookSettingsMethods") { hookSettingsMethods(classLoader, config) }

        // 系统应用（framework / Settings 等）只做上面的两项，不碰开发者模式
        if (isSystemPackage(packageName)) {
            return
        }

        // 屏蔽开发者模式 / ADB / USB 调试状态
        safe("hookSettingsIntMethods") { hookSettingsIntMethods(config) }
        safe("processSystemProps") { processSystemProps(classLoader, config) }
    }

    /**
     * 是否本应用自己的包（用完全匹配，否则 com.fuck.example 之类也会被误判成自己）
     */
    private fun isSelfPackage(packageName: String): Boolean =
        packageName == BuildConfig.APPLICATION_ID ||
                packageName.startsWith(BuildConfig.APPLICATION_ID + ".")

    /**
     * 是否系统侧包（framework / Settings / providers）
     */
    private fun isSystemPackage(packageName: String): Boolean =
        packageName.startsWith("android") || packageName.startsWith("com.android")

    /**
     * 从热重载回调里反推包名。
     *
     * [HotReloadedParam] 只给进程名，没有包名：主进程名就是包名，子进程是 `pkg:xxx`；
     * system_server 没有包名，用 [SYSTEM_PACKAGE] 表示。
     */
    private fun packageNameOf(param: HotReloadedParam): String = when {
        param.isSystemServer -> SYSTEM_PACKAGE
        param.processName == "system_server" -> SYSTEM_PACKAGE
        else -> param.processName.substringBefore(':')
    }
}
