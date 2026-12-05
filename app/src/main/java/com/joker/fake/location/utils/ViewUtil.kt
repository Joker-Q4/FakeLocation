package com.joker.fake.location.utils

import android.graphics.Typeface
import android.view.View
import android.widget.TextView

/**
 * 视图工具：批量设置可见性 / 字体，以及按统一常量设置输入类型。
 * <p>
 * 原来这里还有一批「动态构建设置项」的工厂方法（{@code newSimpleItemView} /
 * {@code newSwitchItemView} / {@code newSpinnerItemView} / {@code newDialogButton} …），
 * 它们服务的插件式 UI 框架（`ui/view`、`ui/interfaces`）已经整体移除，这里只保留仍在用的部分。
 * <p>
 * **不要在本文件里 {@code import android.R}**：那个 import 会让 `R.xxx` 静默解析到系统资源，
 * 之后在这里写 `R.string.xxx` 会直接编译失败（项目 R 已经被 import 覆盖掉了）。
 * 需要系统属性时写全限定名 {@code android.R.attr.xxx}。
 *
 * @author Joker
 * @since 2025-07-12
 */
class ViewUtil {

    companion object {
        /**
         * 设置单个 View 的可见性（view 为空时忽略）
         */
        fun setVisibility(view: View?, visibility: Int) {
            if (view == null || view.visibility == visibility) return
            view.visibility = visibility
        }

        /**
         * 批量设置可见性
         */
        fun setVisibility(visibility: Int, vararg views: View) {
            if (views.isEmpty()) return
            for (view in views) {
                setVisibility(view, visibility)
            }
        }

        /**
         * 批量设置字体
         */
        fun setTypeface(typeface: Typeface?, vararg textViews: TextView) {
            if (typeface == null || textViews.isEmpty()) return
            for (textView in textViews) {
                textView.setTypeface(typeface)
            }
        }

        /**
         * 安全取文本（空时返回 null）
         */
        fun getText(textView: TextView?): String? {
            return if (textView != null) charSequenceToString(textView.text) else null
        }

        /**
         * CharSequence → String
         */
        fun charSequenceToString(charSequence: CharSequence): String {
            return charSequence.toString()
        }
    }
}
