package com.joker.fake.location.settings

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import com.fuck.e.R

/**
 * 主题模式（浅色 / 深色 / 跟随系统）。
 *
 * [nightMode] 直接就是 [AppCompatDelegate] 的常量：切换只需把值丢给
 * `AppCompatDelegate.setDefaultNightMode`，AppCompat 会按 DayNight 资源重建界面，
 * 不需要自己 recreate 或手动刷新每个控件。
 *
 * @author Joker
 * @since 2026-12-02
 */
enum class ThemeMode(
    /** 传给 AppCompatDelegate 的模式值 */
    val nightMode: Int,
    /** 弹框里的名字 */
    @param:StringRes val titleRes: Int,
    /** 弹框里的一句话说明 */
    @param:StringRes val descRes: Int,
    /** 弹框里的预览图标 */
    @param:DrawableRes val iconRes: Int
) {

    /** 跟随系统「深色主题」开关（Android 10+ 的系统设置） */
    FOLLOW_SYSTEM(
        AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
        R.string.theme_mode_follow_system,
        R.string.theme_mode_follow_system_desc,
        R.drawable.ic_theme_auto_24
    ),

    /** 强制浅色 */
    LIGHT(
        AppCompatDelegate.MODE_NIGHT_NO,
        R.string.theme_mode_light,
        R.string.theme_mode_light_desc,
        R.drawable.ic_theme_light_24
    ),

    /** 强制深色 */
    DARK(
        AppCompatDelegate.MODE_NIGHT_YES,
        R.string.theme_mode_dark,
        R.string.theme_mode_dark_desc,
        R.drawable.ic_theme_dark_24
    );

    companion object {

        /**
         * 按存下来的 nightMode 值反查枚举，未知值回落到「跟随系统」。
         */
        fun ofNightMode(nightMode: Int): ThemeMode =
            entries.firstOrNull { it.nightMode == nightMode } ?: FOLLOW_SYSTEM
    }
}

/**
 * 外观设置的读写与应用。
 *
 * 存的是 [ThemeMode.nightMode] 而不是枚举序号：枚举以后加减成员时，
 * 老用户的设置不会错位（序号会整体平移，值不会）。
 *
 * **刻意不放进 `xposed_prefs`**：那个文件的文件名与 key 是对模块侧的契约
 * （`AppSettings.FILE`），模块进程会整份读走。主题是纯 UI 状态，
 * 混进去等于每次拨主题都要往 LSPosed 框架推一次配置。
 *
 * @author Joker
 * @since 2026-12-02
 */
object Appearance {

    /** 偏好文件名（纯本地 UI 状态，模块侧不读） */
    private const val FILE = "appearance_prefs"

    /** 存 [ThemeMode.nightMode] */
    private const val KEY_NIGHT_MODE = "night_mode"

    private val LOCK = Any()

    @Volatile
    private var sPrefs: SharedPreferences? = null

    /**
     * 取偏好
     */
    @JvmStatic
    fun prefs(context: Context): SharedPreferences = synchronized(LOCK) {
        sPrefs ?: context.applicationContext
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .also { sPrefs = it }
    }

    /**
     * 当前设置（默认跟随系统）
     */
    @JvmStatic
    fun current(context: Context): ThemeMode =
        ThemeMode.ofNightMode(
            prefs(context).getInt(KEY_NIGHT_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        )

    /**
     * 写入并立即应用。
     *
     * 调用后 AppCompat 会让所有 Activity 按新的 night 限定符重建 ——
     * 调用方不需要（也不应该）再手动 `recreate()`，否则会重建两次。
     */
    @JvmStatic
    fun setMode(context: Context, mode: ThemeMode) {
        prefs(context).edit { putInt(KEY_NIGHT_MODE, mode.nightMode) }
        // 值没变时 setDefaultNightMode 是空操作，不会白重建一次界面
        AppCompatDelegate.setDefaultNightMode(mode.nightMode)
    }

    /**
     * 启动时套用已保存的设置（[com.joker.fake.location.FakeApplication.onCreate] 调）。
     *
     * 必须早于任何 Activity 创建：晚于 `setContentView` 的话会先按浅色建好界面再重建一次，
     * 用户能看到明显的闪一下。
     */
    @JvmStatic
    fun applyStored(context: Context) {
        AppCompatDelegate.setDefaultNightMode(current(context).nightMode)
    }

    /**
     * 当前是否处于深色（按**生效的资源配置**判断，不看设置值）。
     *
     * 系统栏图标明暗、地图等「不跟着 @color 走」的地方要用它：
     * 跟随系统模式下设置值是 FOLLOW_SYSTEM，但此刻实际可能是深色。
     */
    @JvmStatic
    fun isNight(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
}
