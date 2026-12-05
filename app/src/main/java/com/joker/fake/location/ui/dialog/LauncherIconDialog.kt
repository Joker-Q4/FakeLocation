package com.joker.fake.location.ui.dialog

import android.content.Context
import com.fuck.e.R
import com.fuck.e.databinding.ItemOptionRowBinding
import com.joker.fake.location.ui.main.LauncherIcon
import com.joker.fake.location.ui.main.LauncherIconSwitcher

/**
 * 「桌面图标」选择弹框。
 *
 * 只负责把 [LauncherIcon] 渲染成可点的行，并把点击回传给宿主：
 * 真正的切换动作需要弹 Toast、需要处理 PackageManager 拒绝，属于 Activity 的职责。
 *
 * @param onSelected 用户点了某一项（参数是目标样式，不是"已切换成功"）
 *
 * @author Joker
 * @since 2026-12-02
 */
class LauncherIconDialog(
    context: Context,
    private val onSelected: (LauncherIcon) -> Unit
) : OptionListDialog<LauncherIcon>(
    context,
    R.string.launcher_icon_dialog_title,
    R.string.launcher_icon_dialog_subtitle
) {

    override val options: List<LauncherIcon> = LauncherIcon.entries

    /**
     * 打开时一次性问清楚当前启用的是哪个 alias，
     * 之后 4 行比较的是同一个值（见 [OptionListDialog.onBeforeShow]）。
     */
    private var currentIcon: LauncherIcon = LauncherIcon.DEFAULT

    override fun onBeforeShow() {
        currentIcon = LauncherIconSwitcher.current(context)
    }

    override fun isSelected(item: LauncherIcon): Boolean = currentIcon == item

    override fun bindRow(row: ItemOptionRowBinding, item: LauncherIcon) {
        bindOption(
            row = row,
            title = item.titleRes,
            desc = item.descRes,
            icon = item.previewRes,
            selected = isSelected(item)
        )
    }

    override fun onOptionSelected(item: LauncherIcon) {
        onSelected(item)
    }
}
