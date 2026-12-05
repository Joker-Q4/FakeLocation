package com.joker.fake.location.ui.widget

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * 带最大高度的 [RecyclerView]。
 *
 * 用途：「已保存的位置」弹框里的列表 —— 条目少时要贴合内容（不能固定成一块空白），
 * 条目多时不能把弹框顶出屏幕，超出的部分交给内部滚动。
 *
 * ==== 为什么不用 `post { 改 layoutParams }` ====
 *
 * 那个写法是项目的**历史 bug 来源**（弹框里从地图页选点返回时偶发掉帧）：
 *
 *   1. 弹框先按「全部条目的高度」完成一次测量与布局，画面已经显示出来；
 *   2. 下一帧 `post` 里的代码发现超高，改 `layoutParams.height` 并 `requestLayout()`；
 *   3. 整个弹框（卡片 + 标题 + 列表 + 按钮）重新测量、重新布局，
 *      RecyclerView 的每个可见子 View 也要重排 —— 肉眼看到的就是「弹框缩了一下」。
 *
 * 而且它只在「列表恰好跨过阈值那一刻」触发，所以表现为**偶现**：
 * 从地图页选完点回来，列表刚多一条，如果正好越过上限就掉帧，没越过就没事。
 *
 * 现在把限制放在**测量阶段**（[onMeasure] 用 `AT_MOST` 包一层），一次布局就定稿，
 * 没有第二次重排。这也是 [MaxHeightNestedScrollView] 用的同一套做法。
 *
 * 用法：布局里写 `app:maxHeight="..."`（需自定义 attrs）或代码里设 [maxHeightPx]。
 * 目前只有一处用到，直接在代码里设，不额外加自定义属性。
 */
class MaxHeightRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    /** 最大高度（像素）。0 表示不限制 */
    var maxHeightPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                // 只在**真的变了**时重排：弹框每次 show 都会设一次，
                // 值相同就不该白白触发一轮测量。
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
