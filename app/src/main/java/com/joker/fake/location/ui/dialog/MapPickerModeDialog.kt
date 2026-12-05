package com.joker.fake.location.ui.dialog

import android.content.Context
import com.fuck.e.R
import com.fuck.e.databinding.ItemOptionRowBinding
import com.joker.fake.location.settings.MapPickerPrefs
import com.joker.fake.location.ui.map.MapPickerMode

/**
 * 「选点方式」弹框：打开地图页 / 内嵌弹框。
 *
 * 只是把 [MapPickerMode] 渲染成可点的行，并把点击回传给宿主 ——
 * 切换要写偏好、可能要 Toast，属于 Activity 的职责（和 LauncherIconDialog 一样的分工）。
 *
 * 勾选读的是**当前设置**（[MapPickerPrefs.mode]），不是「此刻这张图能不能出」。
 * 想看后者请去地图页，那是运行时状态，不该混进设置界面。
 *
 * @author Joker
 * @since 2026-12-05
 */
class MapPickerModeDialog(
    context: Context,
    private val onSelected: (MapPickerMode) -> Unit
) : OptionListDialog<MapPickerMode>(
    context,
    R.string.map_picker_dialog_title,
    R.string.map_picker_dialog_subtitle
) {

    override val options: List<MapPickerMode> = MapPickerMode.entries

    override fun isSelected(item: MapPickerMode): Boolean = MapPickerPrefs.mode(context) == item

    override fun bindRow(row: ItemOptionRowBinding, item: MapPickerMode) {
        bindOption(
            row = row,
            title = item.titleRes,
            // 不显示说明：这个弹框只有两个选项，名字本身就够说明问题
            // （「打开地图页」/「内嵌弹框」），再加一行小字只是噪音。
            desc = 0,
            icon = item.iconRes,
            selected = isSelected(item)
        )
    }

    override fun onOptionSelected(item: MapPickerMode) {
        onSelected(item)
    }
}
