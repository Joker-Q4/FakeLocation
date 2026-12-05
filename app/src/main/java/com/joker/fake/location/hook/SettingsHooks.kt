package com.joker.fake.location.hook

import android.content.ContentResolver
import android.provider.Settings
import android.util.Log
import com.joker.fake.location.settings.HookToggle
import com.joker.fake.location.settings.ModuleConfig
import com.joker.fake.location.utils.TAG
import io.github.libxposed.api.XposedInterface

/**
 * Settings.Global 里的开发者相关 key → 对应开关。
 *
 * Android 8+ 开发者选项 / USB 调试 / 无线调试都落在 Global 表。
 */
private val GLOBAL_ITEMS: Map<String, HookToggle> = mapOf(
    "development_settings_enabled" to HookToggle.DevSettingsNew,
    "adb_enabled" to HookToggle.AdbNew,
    "adb_wifi_enabled" to HookToggle.AdbWifi
)

/**
 * Settings.Secure 里的同名 key → 对应开关（旧 API 通道）。
 *
 * Android 7 及以下这些值放在 Secure 表，所以要和 Global 分开成两个开关：
 * 有的 ROM 两处都读，用户需要能分别控制。
 */
private val SECURE_ITEMS: Map<String, HookToggle> = mapOf(
    "development_settings_enabled" to HookToggle.DevSettingsOld,
    "adb_enabled" to HookToggle.AdbOld
)

/**
 * 开发者模式 / ADB 状态：把 `Settings.Global` / `Settings.Secure` 的 `getInt` 结果清零
 */
internal fun XposedInterface.hookSettingsIntMethods(config: ModuleConfig) {
    // 预分配：这两个 Hooker 每次 Settings.getInt 都要用，不能在热路径上现建
    val newApiHooker = zeroingHooker(config, GLOBAL_ITEMS)
    val oldApiHooker = zeroingHooker(config, SECURE_ITEMS)

    val contentResolver = ContentResolver::class.java
    val string = String::class.java
    val int = Integer.TYPE

    hookMethod(
        "settings-int-global",
        Settings.Global::class.java, "getInt", arrayOf(contentResolver, string, int), newApiHooker
    )
    hookMethod(
        "settings-int-global",
        Settings.Global::class.java, "getInt", arrayOf(contentResolver, string), newApiHooker
    )
    hookMethod(
        "settings-int-secure",
        Settings.Secure::class.java, "getInt", arrayOf(contentResolver, string, int), oldApiHooker
    )
    hookMethod(
        "settings-int-secure",
        Settings.Secure::class.java, "getInt", arrayOf(contentResolver, string), oldApiHooker
    )
}

/**
 * 命中且**对应开关打开**时清零，否则原样放行。
 *
 * 注意：**不能**在这里无条件打日志 —— 这个方法每次 {@code Settings.getInt} 都会被调用，
 * 而 LSPosed 日志是一次 binder 往返，未命中时打日志等于给目标应用的每次设置读取加一次 IPC。
 */
private fun XposedInterface.zeroingHooker(
    config: ModuleConfig,
    items: Map<String, HookToggle>
): XposedInterface.Hooker = object : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val key = chain.args.getOrNull(1) as? String ?: return chain.proceed()
        val toggle = items[key] ?: return chain.proceed()
        if (!config.isEnabled(toggle)) {
            return chain.proceed()
        }
        log(Log.DEBUG, TAG, "[FakeLocation] processed ${chain.executable.name}($key): 0")
        return 0
    }
}

/**
 * 改 Settings.* 里与 mock_location 相关的方法
 *
 * 用 [findClassIfExists] 而不是直接 findClass：类缺失时只跳过，不打断后续 hook。
 */
internal fun XposedInterface.hookSettingsMethods(classLoader: ClassLoader?, config: ModuleConfig) {
    val settingsClassNames = arrayOf(
        "android.provider.Settings.Secure",
        "android.provider.Settings.System",
        "android.provider.Settings.Global"
    )
    settingsClassNames.forEach { className ->
        val clazz = findClassIfExists(className, classLoader)
        if (clazz == null) {
            log(
                Log.WARN,
                TAG,
                "[FakeLocation] class not found (boot loader also failed): $className"
            )
            return@forEach
        }
        hookAllMethods("settings-mock", clazz, "getStringForUser", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val name = chain.args.getOrNull(1) as? String
                if (name == "mock_location" && config.isEnabled(HookToggle.Mock)) {
                    return "0"
                }
                return chain.proceed()
            }
        })
    }
}
