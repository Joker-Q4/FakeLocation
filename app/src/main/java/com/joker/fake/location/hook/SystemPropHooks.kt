package com.joker.fake.location.hook

import android.util.Log
import com.joker.fake.location.settings.HookToggle
import com.joker.fake.location.settings.ModuleConfig
import com.joker.fake.location.utils.TAG
import io.github.libxposed.api.XposedInterface

/** SystemProperties 的方法名 */
private const val PROP_GET = "get"
private const val PROP_GETPROP = "getprop"
private const val PROP_GET_BOOLEAN = "getBoolean"
private const val PROP_GET_INT = "getInt"
private const val PROP_GET_LONG = "getLong"

/** USB / ADB 相关属性：一律表现成「插着线但没开调试」 */
private const val PROP_USB_STATE = "sys.usb.state"
private const val PROP_USB_CONFIG = "sys.usb.config"
private const val PROP_USB_REBOOT_FUNC = "persist.sys.usb.reboot.func"
private const val PROP_SVC_ADBD = "init.svc.adbd"
private const val PROP_FFS_READY = "sys.usb.ffs.ready"

/**
 * 属性名 → 开关。每一项都能单独关掉。
 */
private val PROP_TOGGLES: Map<String, HookToggle> = mapOf(
    PROP_SVC_ADBD to HookToggle.PropAdbd,
    PROP_USB_STATE to HookToggle.PropUsbConfig,
    PROP_USB_CONFIG to HookToggle.PropUsbConfig,
    PROP_USB_REBOOT_FUNC to HookToggle.PropUsbReboot,
    PROP_FFS_READY to HookToggle.PropFfsReady
)

/**
 * USB / ADB 状态：hook `SystemProperties` 的 get*，按 key 改写返回值
 */
internal fun XposedInterface.processSystemProps(classLoader: ClassLoader?, config: ModuleConfig) {
    val clazz = findClassIfExists("android.os.SystemProperties", classLoader)
    if (clazz == null) {
        log(Log.WARN, TAG, "[FakeLocation] cannot find SystemProperties")
        return
    }

    val hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            // 顺序很重要：先比 key，绝大多数属性读取在这一步就返回，
            // 连开关都不用读（这条 hook 会被 Choreographer/资源加载等启动路径高频调用）。
            // 重载并不都以 String 作为第一个参数，取不到就直接放行。
            val key = chain.args.getOrNull(0) as? String ?: return chain.proceed()
            val method = chain.executable.name
            val isStringGetter = method == PROP_GET || method == PROP_GETPROP

            // 只把 get()/getprop() 与 ffsReady 当信号，避免干扰正常的属性读取
            if (!isStringGetter && key != PROP_FFS_READY) {
                return chain.proceed()
            }
            val toggle = PROP_TOGGLES[key] ?: return chain.proceed()
            if (!config.isEnabled(toggle)) {
                return chain.proceed()
            }

            return when (key) {
                // ffsReady 有多个重载，要按返回类型给值
                PROP_FFS_READY -> when (method) {
                    PROP_GET, PROP_GETPROP -> "0"
                    PROP_GET_BOOLEAN -> false
                    PROP_GET_INT -> 0
                    PROP_GET_LONG -> 0L
                    else -> chain.proceed()
                }

                // 其余只处理字符串重载：给非 String 重载返回字符串，调用方会在拆箱时崩
                PROP_SVC_ADBD -> "stopped"
                PROP_USB_STATE, PROP_USB_CONFIG, PROP_USB_REBOOT_FUNC -> "mtp"
                else -> chain.proceed()
            }
        }
    }

    listOf(PROP_GET, PROP_GETPROP, PROP_GET_BOOLEAN, PROP_GET_INT, PROP_GET_LONG).forEach { name ->
        hookAllMethods("sysprop", clazz, name, hooker)
    }
}
