package com.joker.fake.location.utils

import android.annotation.SuppressLint
import android.content.Context
import android.widget.Toast

/**
 * Toast 工具：一次 [init] 之后到处直接 [show]，不用再传 Context。
 *
 * 原先的单例 + `getInstance()/setGravity()` 没有任何地方用到，已去掉 ——
 * 这里只需要「显示一条提示」，不需要实例状态。
 *
 * 静态持有的 Context 是 `getApplicationContext()`，生命周期跟随进程，
 * 不是 Activity 泄漏（lint 的 StaticFieldLeak 在这里是误报）。
 *
 * @author Joker
 * @since 2025-07-12
 */
@SuppressLint("StaticFieldLeak")
object ToastUtil {

    @Volatile
    private var sContext: Context? = null

    /**
     * 初始化应用上下文（Application#onCreate 调用一次即可）
     */
    @JvmStatic
    fun init(context: Context?) {
        if (sContext == null && context != null) {
            sContext = context.applicationContext
        }
    }

    /**
     * 短 Toast
     */
    @JvmStatic
    fun show(text: CharSequence?) {
        show(text, Toast.LENGTH_SHORT)
    }

    /**
     * 指定时长的 Toast
     */
    @JvmStatic
    fun show(text: CharSequence?, duration: Int) {
        val ctx = sContext ?: return
        if (text == null) {
            return
        }
        Toast.makeText(ctx, text, duration).show()
    }

    /**
     * 短 Toast（文案取资源）
     */
    @JvmStatic
    fun show(resId: Int) {
        show(resId, Toast.LENGTH_SHORT)
    }

    /**
     * 指定时长的 Toast（文案取资源）
     */
    @JvmStatic
    fun show(resId: Int, duration: Int) {
        val ctx = sContext ?: return
        Toast.makeText(ctx, resId, duration).show()
    }
}
