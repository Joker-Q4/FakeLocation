package com.joker.fake.location.settings

import android.content.Context
import androidx.core.content.edit
import com.joker.fake.location.ui.map.MapPickerMode

/**
 * 「从哪儿进选位置」的偏好读写。
 *
 * 单独一个 `object` 而不是塞进 [AppSettings]：那个文件是对模块侧的契约
 * （`xposed_prefs` 里每一条都会被推进 LSPosed 框架），而这个值是**纯 UI 偏好** ——
 * 模块进程一个字节都用不上，混进去等于每拨一次选点方式就往框架推一次配置。
 *
 * 和 [Appearance] 是同一套做法：单独的文件、不走 [RemotePrefs]。
 *
 * @author Joker
 * @since 2026-12-05
 */
object MapPickerPrefs {

    /** 偏好文件名（纯本地 UI 状态，模块侧不读） */
    private const val FILE = "map_picker_prefs"

    /** 存 [MapPickerMode.prefValue] 而不是序号：枚举加成员时老用户的设置不会错位 */
    private const val KEY_MODE = "map_picker_mode"

    /**
     * 当前选点方式
     */
    @JvmStatic
    fun mode(context: Context): MapPickerMode {
        val raw = context.applicationContext
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_MODE, MapPickerMode.DEFAULT.prefValue)
        return MapPickerMode.entries.firstOrNull { it.prefValue == raw } ?: MapPickerMode.DEFAULT
    }

    /**
     * 写入选点方式
     */
    @JvmStatic
    fun setMode(context: Context, mode: MapPickerMode) {
        context.applicationContext
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit { putString(KEY_MODE, mode.prefValue) }
    }
}
