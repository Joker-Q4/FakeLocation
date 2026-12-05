package com.joker.fake.location.ui.widget

import android.content.Context
import android.util.AttributeSet
import androidx.core.widget.NestedScrollView

/**
 * 带最大高度的 [NestedScrollView]。
 *
 * 用途：模块状态弹框里的作用域列表 —— 勾十几个应用时不能把弹框顶出屏幕，
 * 但内容少的时候又要贴合内容（不能固定成一块空白）。
 *
 * 为什么不用「`scroll.post { 改 layoutParams.height }`」那种写法：
 * 那是在弹框已经显示之后再去改高度，用户会看到弹框先按内容排版、下一帧再"跳"一下。
 * 这里把限制放在 **测量阶段**（[onMeasure] 用 `AT_MOST` 包一层），
 * 一次布局就定稿，没有二次重排。
 *
 * 用法：布局里写 `app:maxHeight="300dp"`，或者在代码里设 [maxHeightPx]。
 */
class MaxHeightNestedScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : NestedScrollView(context, attrs, defStyleAttr) {

    /** 最大高度（像素）。0 表示不限制 */
    var maxHeightPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = maxHeightPx
        if (max > 0) {
            // AT_MOST：内容矮就按内容，内容高就截到 max，超出的部分交给滚动
            val limited = MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, limited)
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
