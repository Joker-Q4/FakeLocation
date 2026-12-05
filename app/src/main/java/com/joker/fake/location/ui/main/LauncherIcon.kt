package com.joker.fake.location.ui.main

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.fuck.e.R

/**
 * 桌面图标样式（对应 AndroidManifest 里的 4 个 activity-alias）。
 *
 * 为什么是 alias 而不是「改 icon 资源」：应用的图标在安装时就被系统解析进
 * PackageManager 了，运行时的 APK 是只读的，没有任何 API 能改自己 `android:icon`。
 * 能做的是「让桌面上可见的那个组件换一个」——每个 alias 在清单里写死一套 icon + label，
 * 运行时只启用一个、禁用其余，桌面看到的图标就变了。
 *
 * [componentClass] 必须和清单里的 `android:name` **完全一致**（完整类名）。
 * 注意它和 applicationId（com.fuck.e）不是一回事：ComponentName 的包名取
 * `context.packageName`，类名取这里写死的那个字符串。改清单时这个字段要一起改，
 * 否则 setComponentEnabledSetting 会抛 IllegalArgumentException。
 *
 * @author Joker
 * @since 2026-12-02
 */
enum class LauncherIcon(
    /** 清单里 activity-alias 的完整类名 */
    val componentClass: String,
    /** 弹框里的名字 */
    @param:StringRes val titleRes: Int,
    /** 弹框里的一句话说明 */
    @param:StringRes val descRes: Int,
    /** 弹框里的预览图（就是桌面图标本身） */
    @param:DrawableRes val previewRes: Int
) {

    /** 默认：定位针 + 应用原名 */
    DEFAULT(
        "com.joker.fake.location.ui.main.LauncherDefault",
        R.string.launcher_icon_default,
        R.string.launcher_icon_default_desc,
        R.mipmap.ic_launcher
    ),

    /** 伪装成日历 */
    CALENDAR(
        "com.joker.fake.location.ui.main.LauncherCalendar",
        R.string.launcher_icon_calendar,
        R.string.launcher_icon_calendar_desc,
        R.mipmap.ic_launcher_calendar
    ),

    /** 伪装成计算器 */
    CALCULATOR(
        "com.joker.fake.location.ui.main.LauncherCalculator",
        R.string.launcher_icon_calculator,
        R.string.launcher_icon_calculator_desc,
        R.mipmap.ic_launcher_calculator
    ),

    /** 伪装成时钟 */
    CLOCK(
        "com.joker.fake.location.ui.main.LauncherClock",
        R.string.launcher_icon_clock,
        R.string.launcher_icon_clock_desc,
        R.mipmap.ic_launcher_clock
    );

    /**
     * 这个 alias 在本机上的组件名
     */
    fun componentName(context: Context): ComponentName =
        ComponentName(context.packageName, componentClass)
}

/**
 * 桌面图标的读取与切换。
 *
 * 唯一的不变式：**任何时刻至少启用一个 alias**。全部禁用之后桌面上不会再有入口，
 * 用户只能去系统设置里「应用信息 → 卸载」，等于把应用锁在门外。
 * 所以 [apply] 的顺序是「先启用目标，再禁用其余」——中途被异常打断也只会短暂出现两个图标。
 *
 * @author Joker
 * @since 2026-12-02
 */
object LauncherIconSwitcher {

    private const val TAG = "LauncherIconSwitcher"

    /**
     * 当前生效的图标样式。
     *
     * 以 PackageManager 里的**显式状态**为准（用户的真实选择），
     * 只有四个 alias 都还是 COMPONENT_ENABLED_STATE_DEFAULT 时才回落到清单里
     * enabled=true 的那个（[LauncherIcon.DEFAULT]）——也就是刚装好、从没切换过的状态。
     */
    fun current(context: Context): LauncherIcon {
        val pm = context.packageManager
        for (icon in LauncherIcon.entries) {
            val state = runCatching { pm.getComponentEnabledSetting(icon.componentName(context)) }
                .getOrElse {
                    Log.w(TAG, "读不到组件状态：${icon.componentClass}", it)
                    return@getOrElse PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                }
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return icon
            }
        }
        // 全是 DEFAULT：说明从没切换过，清单里 LauncherDefault 的 enabled=true 生效
        return LauncherIcon.DEFAULT
    }

    /**
     * 切换到指定图标并持久化。
     *
     * `DONT_KILL_APP` 不能省：PackageManager 处理「组件启停」时的默认行为是把承载它的
     * 进程杀掉，用户看到的就是换完图标应用闪一下就没了、进程里的前台服务也被系统连带清掉。
     * 带上这个 flag，进程和正在运行的 Activity 都不受影响，图标照样立即生效。
     *
     * @return true 表示已生效；false 表示 PackageManager 拒绝了这次修改（异常已记录）
     */
    fun apply(context: Context, icon: LauncherIcon): Boolean {
        val pm = context.packageManager
        return try {
            // 1. 先把目标打开：桌面上立刻多出一个新图标
            pm.setComponentEnabledSetting(
                icon.componentName(context),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            // 2. 再关掉其余三个：桌面上的旧图标消失，最终只剩一个
            for (other in LauncherIcon.entries) {
                if (other == icon) {
                    continue
                }
                pm.setComponentEnabledSetting(
                    other.componentName(context),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            true
        } catch (e: Exception) {
            // IllegalArgumentException：清单里没有这个 alias（class 名写错 / 被 ROM 裁掉）
            // SecurityException：极少数定制 ROM 限制了组件启停
            Log.e(TAG, "切换桌面图标失败：$icon", e)
            false
        }
    }
}
