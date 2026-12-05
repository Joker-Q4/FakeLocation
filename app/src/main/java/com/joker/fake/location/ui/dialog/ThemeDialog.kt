package com.joker.fake.location.ui.dialog

import android.content.Context
import com.fuck.e.R
import com.fuck.e.databinding.ItemOptionRowBinding
import com.joker.fake.location.settings.Appearance
import com.joker.fake.location.settings.ThemeMode

/**
 * 「主题」弹框：浅色 / 深色 / 跟随系统。
 *
 * 点一项就写盘并生效：`AppCompatDelegate.setDefaultNightMode` 会让当前 Activity
 * 按新的 night 限定符重建，界面当场换肤（不需要重启应用，也不需要手动 recreate）。
 * 所以这里点了就直接关弹框 —— 重建会把弹框一起带走，留着反而会重建出一个新的。
 *
 * 勾选读的是 [Appearance.current]（用户的选择），不是"此刻是不是深色"：
 * 跟随系统这一项本身永远是「当前选择」，界面实际明暗由系统决定。
 *
 * @author Joker
 * @since 2026-12-02
 */
class ThemeDialog(
    context: Context,
    private val onSelected: (ThemeMode) -> Unit
) : OptionListDialog<ThemeMode>(
    context,
    R.string.appearance_dialog_title,
    R.string.appearance_dialog_subtitle
) {

    override val options: List<ThemeMode> = ThemeMode.entries

    override fun isSelected(item: ThemeMode): Boolean = Appearance.current(context) == item

    override fun bindRow(row: ItemOptionRowBinding, item: ThemeMode) {
        bindOption(
            row = row,
            title = item.titleRes,
            desc = item.descRes,
            icon = item.iconRes,
            selected = isSelected(item)
        )
    }

    override fun onOptionSelected(item: ThemeMode) {
        onSelected(item)
    }
}
