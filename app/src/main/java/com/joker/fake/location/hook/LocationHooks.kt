package com.joker.fake.location.hook

import android.os.Bundle
import android.util.Log
import com.joker.fake.location.settings.HookToggle
import com.joker.fake.location.settings.ModuleConfig
import com.joker.fake.location.utils.TAG
import io.github.libxposed.api.XposedInterface

/** Location.HAS_MOCK_PROVIDER_MASK 的 AOSP 默认值，取不到常量时兜底使用 */
private const val DEFAULT_HAS_MOCK_PROVIDER_MASK = 0x10

/**
 * 抹掉模拟定位标记。
 *
 * 一个开关（[HookToggle.Mock]）覆盖三类真实 hook 点：
 * - [HookToggle.Mock]：`isMock` / `isFromMockProvider` 的返回值，以及 `setMock` / `setIsFromMockProvider` 的入参
 * - [HookToggle.Mock]：Bundle extras 里的 `mockLocation`（getExtras / setExtras / set 内的 mExtras）
 * - [HookToggle.Mock]：`Location.set()` 之后清掉内部字段 `mFieldsMask` 的 HAS_MOCK_PROVIDER 位
 */
internal fun XposedInterface.hookLocationMethods(classLoader: ClassLoader?, config: ModuleConfig) {
    val locationClass = findClassIfExists("android.location.Location", classLoader)
    if (locationClass == null) {
        log(Log.WARN, TAG, "[FakeLocation] cannot find android.location.Location")
        return
    }

    // isFromMockProvider() / isMock()：开关打开时直接返回 false
    listOf("isFromMockProvider", "isMock").forEach { name ->
        hookAllMethods("location", locationClass, name) { chain ->
            if (config.isEnabled(HookToggle.Mock)) false else chain.proceed()
        }
    }

    // setIsFromMockProvider() / setMock()：把 true 改写成 false
    listOf("setIsFromMockProvider", "setMock").forEach { name ->
        hookAllMethods("location", locationClass, name, object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (!config.isEnabled(HookToggle.Mock)) {
                    return chain.proceed()
                }
                val mock = chain.args.getOrNull(0) as? Boolean
                return if (mock == true) chain.proceedWith(false) else chain.proceed()
            }
        })
    }

    // getExtras()：返回前清洗 Bundle
    hookAllMethods("location", locationClass, "getExtras", object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!config.isEnabled(HookToggle.Mock)) {
                return chain.proceed()
            }
            val extras = try {
                chain.proceed() as? Bundle
            } catch (_: Throwable) {
                null
            }
            return if (extras == null) null else getPatchedBundle(extras)
        }
    })

    // setExtras()：写入前清洗 Bundle
    hookAllMethods("location", locationClass, "setExtras", object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val extras = chain.args.getOrNull(0) as? Bundle ?: return chain.proceed()
            if (!config.isEnabled(HookToggle.Mock)) {
                return chain.proceed()
            }
            return chain.proceedWith(getPatchedBundle(extras))
        }
    })

    // set()：调用后按需清掉 mFieldsMask 的 mock 位、清洗 mExtras
    // 掩码常量在部分版本/ROM 上可能不存在，取不到就用 AOSP 默认值
    val hasMockProviderMask = try {
        findField(locationClass, "HAS_MOCK_PROVIDER_MASK")?.getInt(null)
    } catch (_: Throwable) {
        null
    } ?: DEFAULT_HAS_MOCK_PROVIDER_MASK

    hookAllMethods("location", locationClass, "set") { chain ->
        val result = chain.proceed()
        if (config.isEnabled(HookToggle.Mock)) {
            patchMaskField(chain.thisObject, hasMockProviderMask)
            patchExtrasField(chain.thisObject)
        }
        result
    }
}

/**
 * 清掉 `Location` 实例 `mFieldsMask` 上的 mock 位（字段缺失/改不动都不抛异常）
 */
private fun XposedInterface.patchMaskField(location: Any?, hasMockProviderMask: Int) {
    try {
        (fieldValue(location, "mFieldsMask") as? Int)?.let { mask ->
            setField(location, "mFieldsMask", mask and hasMockProviderMask.inv())
        }
    } catch (e: Throwable) {
        log(Log.WARN, TAG, "[FakeLocation] patch mFieldsMask failed: ${e.message}")
    }
}

/**
 * 清掉 `Location` 实例 `mExtras` 里的 mock 标记
 */
private fun XposedInterface.patchExtrasField(location: Any?) {
    try {
        (fieldValue(location, "mExtras") as? Bundle)?.let { extras ->
            setField(location, "mExtras", getPatchedBundle(extras))
        }
    } catch (e: Throwable) {
        log(Log.WARN, TAG, "[FakeLocation] patch mExtras failed: ${e.message}")
    }
}

/**
 * "mockLocation" 存在时改成 false，其余原样返回
 *
 * @param origBundle 原始 Bundle（非空）
 * @return 同一个 Bundle 实例，直接把 "mockLocation" 清成 false
 */
private fun getPatchedBundle(origBundle: Bundle): Bundle {
    if (origBundle.containsKey("mockLocation")) {
        origBundle.putBoolean("mockLocation", false)
    }
    return origBundle
}
