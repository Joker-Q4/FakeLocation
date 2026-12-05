package com.joker.fake.location.ui.dialog

import android.content.Context
import android.graphics.Outline
import android.view.LayoutInflater
import android.view.View
import android.view.ViewOutlineProvider
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.fuck.e.databinding.DialogOptionListBinding
import com.fuck.e.databinding.ItemOptionRowBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.joker.fake.location.utils.DialogUtil

/**
 * 「N 选一」弹框的公共骨架：标题 + 副标题 + 一组带图标/说明/勾的单选行 + 取消。
 *
 * 子类只描述数据：有哪些选项（[options]）、哪个是当前值（[isSelected]）、
 * 怎么把一项渲染成一行（[bindRow]）、点了之后干什么（[onOptionSelected]）。
 * 窗口、圆角、点击关闭这些交互一次写在这里，两个弹框就不会慢慢长成两个样子。
 *
 * 视图**每次 show 都重建**：一个 View 一旦被 `Dialog.setView` 加进某个 Dialog 的
 * DecorView，就成了那棵树的子 View；直接塞进第二个 Dialog 会抛
 * `IllegalStateException: The specified child already has a parent`。
 * 选项只有几行，重建的开销可以忽略，换来的是「关掉再打开」永远安全。
 *
 * @param T 选项类型
 *
 * @author Joker
 * @since 2026-12-02
 */
abstract class OptionListDialog<T>(
    protected val context: Context,
    @param:StringRes private val titleRes: Int,
    @param:StringRes private val subtitleRes: Int
) {

    private val inflater: LayoutInflater = LayoutInflater.from(context)

    private var dialog: AlertDialog? = null

    /**
     * 预览图的圆角裁切。
     *
     * AdaptiveIconDrawable 画出来是 108×108 的整块方形（背景色 + 居中的前景图形），
     * 直接塞进 ImageView 会显示成一张"方块图"，和桌面上那个被 launcher 裁过的图标对不上。
     * 这里按 12dp 圆角裁一下，观感接近 Android 12+ 的 squircle；
     * 主题那一栏用的是 24dp 矢量小图，裁圆角对它没有影响。
     */
    private val iconOutline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val radius = 12f * view.resources.displayMetrics.density
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    /** 全部选项，顺序即展示顺序 */
    protected abstract val options: List<T>

    /**
     * show 之前调用一次。
     *
     * 给需要「先查一次状态、再逐行比较」的子类用：否则 [isSelected] 会被每行各调一次，
     * 桌面图标那边一次 show 就要问 4×4 次 PackageManager。
     */
    protected open fun onBeforeShow() {}

    /** 某一项是否是当前生效值（决定那一行显不显示勾） */
    protected abstract fun isSelected(item: T): Boolean

    /** 把一项渲染到一行上（一般直接调 [bindOption]） */
    protected abstract fun bindRow(row: ItemOptionRowBinding, item: T)

    /** 用户点了某一项。实现方自己决定要不要关弹框 */
    protected abstract fun onOptionSelected(item: T)

    /**
     * 显示弹框：每次打开都重新问一遍 [isSelected]，
     * 不做本地缓存（设置可能在别处被改过，缓存会画出错的"当前值"）。
     */
    fun show() {
        if (dialog?.isShowing == true) {
            return
        }
        val content = DialogOptionListBinding.inflate(inflater)
        content.tvTitle.setText(titleRes)
        content.tvSubtitle.setText(subtitleRes)
        content.btnCancel.setOnClickListener { dismiss() }

        onBeforeShow()
        for (item in options) {
            val row = ItemOptionRowBinding.inflate(inflater, content.containerOptions, false)
            bindRow(row, item)
            row.root.setOnClickListener { onOptionSelected(item) }
            content.containerOptions.addView(row.root)
        }

        val created = MaterialAlertDialogBuilder(context)
            .setView(content.root)
            .create()
        dialog = created
        DialogUtil.applyCardWindow(created)
        // show 之后部分 ROM 会把窗口背景/宽度改回去，再设一次
        created.setOnShowListener { DialogUtil.applyCardWindow(created) }
        created.setOnDismissListener { dialog = null }
        created.show()
    }

    /**
     * 弹框当前是否可见
     */
    val isShowing: Boolean
        get() = dialog?.isShowing == true

    /**
     * 安全关闭
     */
    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    /**
     * 一行内容的通用填充：图标 / 名字 / 说明 / 勾。
     *
     * 形参顺序是 `title → desc → icon → selected`，和布局里的视觉顺序（图标在最左）不是一回事；
     * 三个子类都用具名参数调用，不要按位置记。
     *
     * @param title    名字，用 `TextAppearance.FakeLocation.RowTitle`（15sp）
     * @param desc     说明文字，用 `RowDesc`（12sp）。传 `0` 表示这一行**不要说明**：
     *                 此时把 `tv_desc` 的文本清空并设为 `GONE`。默认字号下行高不变
     *                 （内容撑不满 68dp 的 `minHeight`），变的只是内容从两行变一行。
     *                 不要用空字符串代替 —— 空字符串仍会占一行 12sp 的字高 + 2dp 上边距，
     *                 列表看起来就空了一块
     * @param icon     预览图资源。统一按 12dp 圆角裁切（见 [iconOutline]），
     *                 adaptive icon 才不会显示成一张方块图
     * @param selected 是否是当前生效值：只有为 `true` 的那一行显示右侧的勾
     */
    protected fun bindOption(
        row: ItemOptionRowBinding,
        @StringRes title: Int,
        @StringRes desc: Int,
        @DrawableRes icon: Int,
        selected: Boolean
    ) {
        row.tvTitle.setText(title)
        if (desc == 0) {
            row.tvDesc.text = null
            row.tvDesc.isVisible = false
        } else {
            row.tvDesc.setText(desc)
            row.tvDesc.isVisible = true
        }
        row.ivIcon.setImageResource(icon)
        row.ivIcon.outlineProvider = iconOutline
        row.ivIcon.clipToOutline = true
        row.ivCheck.isVisible = selected
    }
}
