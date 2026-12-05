package com.joker.fake.location.utils

import android.content.Context
import android.util.TypedValue

/**
 * dp / px / sp 换算工具。
 *
 * 原来这里还缓存了 `DIP_1 … DIP_410` 三十个静态常量与屏幕宽高，`FakeApplication.onCreate`
 * 每次冷启动都要把三十次 `dip2px` 算一遍 —— 但全项目零引用（布局里一律用 `@dimen`，
 * 代码里按需调 `dip2px`）。缓存的是"某一次启动时的 density"，运行中改字体/密度还会失真，
 * 所以整块删除，只留下换算函数。
 *
 * @author Joker
 * @since 2025-07-12
 */
class DisplayUtil {

    companion object {

        /**
         * 屏幕宽度（px）
         */
        @JvmStatic
        fun getWidthPixels(context: Context): Int =
            context.resources.displayMetrics.widthPixels

        /**
         * 屏幕高度（px）
         */
        @JvmStatic
        fun getHeightPixels(context: Context): Int =
            context.resources.displayMetrics.heightPixels

        /**
         * 屏幕密度
         */
        @JvmStatic
        fun getDensity(context: Context): Float = context.resources.displayMetrics.density

        /**
         * 1 sp 对应的像素数。
         *
         * 不读已废弃的 `DisplayMetrics.scaledDensity`：Android 14 起字体缩放是非线性的，
         * `density * fontScale` 已经算不准，必须交给 [TypedValue.applyDimension]。
         */
        private fun oneSpInPx(context: Context): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, 1f, context.resources.displayMetrics
        )

        /**
         * dp → px
         */
        @JvmStatic
        fun dip2px(context: Context, dipValue: Float): Int =
            dip2px(dipValue, getDensity(context))

        /**
         * px → dp
         */
        @JvmStatic
        fun px2dip(context: Context, pxValue: Float): Int =
            px2dip(pxValue, getDensity(context))

        /**
         * px → sp（与 [sp2px] 同一套换算，跟着系统字体缩放走）
         */
        @JvmStatic
        fun px2sp(context: Context, pxValue: Float): Int {
            val oneSp = oneSpInPx(context)
            if (oneSp <= 0f) {
                return 0
            }
            return (pxValue / oneSp + 0.5f).toInt()
        }

        /**
         * sp → px（跟着系统字体缩放走）
         */
        @JvmStatic
        fun sp2px(context: Context, spValue: Float): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, spValue, context.resources.displayMetrics
        ).toInt()

        /**
         * px → dp
         *
         * @param scale DisplayMetrics.density
         */
        @JvmStatic
        fun px2dip(pxValue: Float, scale: Float): Int = (pxValue / scale + 0.5f).toInt()

        /**
         * dp → px
         *
         * @param scale DisplayMetrics.density
         */
        @JvmStatic
        fun dip2px(dipValue: Float, scale: Float): Int = (dipValue * scale + 0.5f).toInt()

        /**
         * px → sp
         *
         * @param fontScale 1sp 对应的像素数（见 [px2sp]）
         */
        @JvmStatic
        fun px2sp(pxValue: Float, fontScale: Float): Int = (pxValue / fontScale + 0.5f).toInt()

        /**
         * sp → px
         *
         * @param fontScale 1sp 对应的像素数（见 [sp2px]）
         */
        @JvmStatic
        fun sp2px(spValue: Float, fontScale: Float): Int = (spValue * fontScale + 0.5f).toInt()
    }
}
