package com.joker.fake.location.settings

import androidx.annotation.StringRes
import com.fuck.e.R

/**
 * 开关分组（枚举顺序即首页的显示顺序）。
 *
 * @author Joker
 * @since 2026-12-02
 */
enum class HookGroup {
    /** 开发者选项 / USB 调试开关本身（Settings 表里的值） */
    DEVELOPER,

    /** USB / ADB 的 SystemProperties 状态 */
    USB,

    /** 模拟定位标记（Location 对象与设置项） */
    MOCK
}

/**
 * 一个可单独开关的 hook 点。
 *
 * 原来只有 `hide_developer_mode` / `hide_mock_location` 两个总开关：
 * 想关掉「无线调试」这一项，就必须连开发者选项、ADB、USB 属性一起放掉。
 * 拆开之后每一项对应一个真实的 hook 目标，用户可以只放行自己需要的那一条。
 *
 * **key 是对外契约**（写进 LSPosed 框架的 remote preferences），不要改。
 *
 * @param key 偏好键名
 * @param group 所属分组
 * @param titleRes 首页显示的名字
 * @param default 首次安装 / 迁移时的默认值
 *
 * @author Joker
 * @since 2026-12-02
 */
enum class HookToggle(
    val key: String,
    val group: HookGroup,
    @StringRes val titleRes: Int,
    val default: Boolean = true
) {
    // ---------- 开发者模式 ----------
    /** Android 8+：开发者选项在 Settings.Global */
    DevSettingsNew("hide_dev_settings_new", HookGroup.DEVELOPER, R.string.toggle_dev_settings_new),

    /** Android 7 及以下：开发者选项在 Settings.Secure */
    DevSettingsOld("hide_dev_settings_old", HookGroup.DEVELOPER, R.string.toggle_dev_settings_old),

    /** Settings.Global 里的 adb_enabled（USB 调试总开关） */
    AdbNew("hide_adb_new", HookGroup.DEVELOPER, R.string.toggle_adb_new),

    /** Settings.Secure 里的 adb_enabled（旧 API） */
    AdbOld("hide_adb_old", HookGroup.DEVELOPER, R.string.toggle_adb_old),

    /** 无线调试（adb_wifi_enabled） */
    AdbWifi("hide_adb_wifi", HookGroup.DEVELOPER, R.string.toggle_adb_wifi),

    // ---------- USB / ADB 属性 ----------
    /** init.svc.adbd → stopped */
    PropAdbd("hide_prop_adbd", HookGroup.USB, R.string.toggle_prop_adbd),

    /** sys.usb.state / sys.usb.config → mtp */
    PropUsbConfig("hide_prop_usb_config", HookGroup.USB, R.string.toggle_prop_usb_config),

    /** persist.sys.usb.reboot.func → mtp */
    PropUsbReboot("hide_prop_usb_reboot", HookGroup.USB, R.string.toggle_prop_usb_reboot),

    /** sys.usb.ffs.ready → 0 / false */
    PropFfsReady("hide_prop_ffs_ready", HookGroup.USB, R.string.toggle_prop_ffs_ready),

    // ---------- 模拟定位 ----------
    /**
     * 隐藏模拟定位标记：**一个开关覆盖四类 hook 点**。
     *
     * 这四类痕迹其实是同一件事的不同面：
     * 1. `isMock` / `isFromMockProvider` 返回值，以及 `setMock` / `setIsFromMockProvider` 的入参；
     * 2. Bundle extras 里的 `mockLocation`；
     * 3. `Location.set()` 之后内部字段 `mFieldsMask` 的 HAS_MOCK_PROVIDER 位；
     * 4. `Settings.*` 里的 `mock_location`。
     *
     * 只关掉其中一条反而更容易被检测到（比如返回值干净了、extras 里还留着标记），
     * 所以不做细分。
     */
    Mock("hide_mock", HookGroup.MOCK, R.string.toggle_mock);

    companion object {
        /** 取某一组的所有开关（保持枚举声明顺序） */
        fun of(group: HookGroup): List<HookToggle> = entries.filter { it.group == group }
    }
}
