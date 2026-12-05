package com.joker.fake.location.hook

import android.util.Log
import com.joker.fake.location.utils.TAG
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable

/**
 * 所有 hook 统一使用 libxposed 官方异常模式 [XposedInterface.ExceptionMode.PROTECTIVE]：
 * hook 里抛出的异常由框架捕获并记日志，调用照常往下走，不会把目标应用搞崩。
 *
 * 官方默认是 `DEFAULT`（跟随 `module.prop` 的全局配置，未配置时等价于 PROTECTIVE），
 * 这里显式写死，避免以后改 `module.prop` 时意外变成 PASSTHROUGH（异常直接抛给目标应用）。
 */
internal val EXCEPTION_MODE: XposedInterface.ExceptionMode =
    XposedInterface.ExceptionMode.PROTECTIVE

/**
 * 单个 hook 阶段失败时只记录日志，不影响其它阶段
 */
internal inline fun XposedInterface.safe(name: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        log(Log.ERROR, TAG, "[!] $name failed: ${e.message}", e)
    }
}

/**
 * 给 hook 生成一个**跨代稳定**的 id（libxposed API 102）。
 *
 * id 的作用：同一模块在同一个 executable 上，用同一个 id 再 hook 一次会**原子替换**旧 hook，
 * 而不是叠出两条链。这让两类场景变安全：
 * 1. 一个进程里加载了多个包（sharedUserId / createPackageContext），[com.joker.fake.location.Main] 会被回调多次，
 *    重复安装同一批 hook 只会替换、不会叠加；
 * 2. 热重载时新代码重新安装 hook，同 id 直接接管旧的。
 *
 * 必须把**参数类型**算进 id：`hookAllMethods` 会 hook 一个类里的所有同名重载，
 * 只用「类名#方法名」会让多个重载互相替换，最后只剩一个。
 */
private fun hookId(stage: String, executable: Executable): String {
    val parameterTypes = executable.parameterTypes.joinToString(",") { it.name }
    return "$stage:${executable.declaringClass.name}#${executable.name}($parameterTypes)"
}

/**
 * 按方法名 hook 一个类里的所有同名重载
 *
 * @param stage 阶段名，只用于拼 hook id（如 `location` / `settings-int` / `sysprop`）
 */
internal fun XposedInterface.hookAllMethods(
    stage: String,
    clazz: Class<*>,
    methodName: String,
    hooker: XposedInterface.Hooker
) {
    var hooked = 0
    clazz.declaredMethods.filter { it.name == methodName }.forEach { method ->
        try {
            hook(method)
                .setExceptionMode(EXCEPTION_MODE)
                .setId(hookId(stage, method))
                .intercept(hooker)
            hooked++
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "[!] hook ${clazz.name}#$methodName failed: ${e.message}")
        }
    }
    if (hooked == 0) {
        log(Log.WARN, TAG, "[!] ${clazz.name}#$methodName not found")
    }
}

/**
 * 按精确签名 hook 一个方法（找不到就只记日志）
 *
 * @param stage 阶段名，只用于拼 hook id
 */
internal fun XposedInterface.hookMethod(
    stage: String,
    clazz: Class<*>,
    methodName: String,
    parameterTypes: Array<Class<*>>,
    hooker: XposedInterface.Hooker
) {
    try {
        val method = clazz.getDeclaredMethod(methodName, *parameterTypes)
        hook(method)
            .setExceptionMode(EXCEPTION_MODE)
            .setId(hookId(stage, method))
            .intercept(hooker)
    } catch (e: Throwable) {
        // 带上完整参数列表：同一方法常有多个重载（如 Settings#getInt 两参/三参），
        // 只打参数个数根本分不清是哪一条 hook 失败
        val signature = parameterTypes.joinToString(", ") { it.name }
        log(Log.WARN, TAG, "[!] hook ${clazz.name}#$methodName($signature) failed: ${e.message}")
    }
}

/**
 * 反射查找类（不存在返回 null，不抛异常）。
 *
 * 两个坑都在这里踩过：
 * 1. [Class.forName] 用的是**二进制名**，[android.provider.Settings.Secure]
 *    必须写成 `android.provider.Settings$Secure` —— 直接传点号永远查不到
 *    （日志里表现为 `class not found: android.provider.Settings.Secure`）；
 * 2. Boot 类用应用自己的 PathClassLoader 有时取不到，要再用 Boot classLoader 兜底。
 */
internal fun findClassIfExists(name: String, classLoader: ClassLoader?): Class<*>? {
    for (candidate in classCandidates(name)) {
        if (classLoader != null) {
            try {
                return Class.forName(candidate, false, classLoader)
            } catch (_: Throwable) {
                // 换下一种写法 / 换 classLoader
            }
        }
        try {
            return Class.forName(candidate)
        } catch (_: Throwable) {
            // 继续
        }
    }
    return null
}

/**
 * 把 `a.b.C.D` 展开成候选二进制名：`a.b.C.D`、`a.b.C$D`、`a.b$C$D`…
 */
private fun classCandidates(name: String): List<String> {
    val candidates = ArrayList<String>(4)
    var current = name
    candidates.add(current)
    var idx = current.lastIndexOf('.')
    while (idx > 0) {
        current = current.substring(0, idx) + '$' + current.substring(idx + 1)
        candidates.add(current)
        idx = current.lastIndexOf('.', idx - 1)
    }
    return candidates
}
