package com.joker.fake.location.utils

import android.util.Log

/**
 * 统一日志封装：关闭时整体静默（release 由 `BuildConfig.LOG_DEBUG` 决定，
 * 在 `FakeApplication.onCreate` 里由 `Alog.setDebug(...)` 打开）。
 *
 * 只保留实际用到的两个级别 [i] / [e]：
 * 需要自定义 tag 或带异常栈时直接用 [Log]，不再为每种组合各写一个重载。
 *
 * @author Joker
 * @since 2025-07-12
 */
object Alog {

    const val TAG = "Xposed"

    @Volatile
    private var sDebug = false

    /**
     * 当前是否输出日志（release 包默认关闭）
     */
    @JvmStatic
    fun isDebug(): Boolean = sDebug

    /**
     * 设置日志总开关
     */
    @JvmStatic
    fun setDebug(debug: Boolean) {
        sDebug = debug
    }

    /**
     * info 级日志
     */
    @JvmStatic
    fun i(msg: String) {
        if (sDebug) {
            Log.i(TAG, msg)
        }
    }

    /**
     * error 级日志
     */
    @JvmStatic
    fun e(msg: String) {
        if (sDebug) {
            Log.e(TAG, msg)
        }
    }
}
