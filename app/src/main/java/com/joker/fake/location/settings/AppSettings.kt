package com.joker.fake.location.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 全局设置（同时是 Xposed 模块的配置源，文件名与 key 属于对外契约）。
 *
 * 开关只存一份：本应用的 `shared_prefs/xposed_prefs.xml`。每次写入后都会通过
 * [RemotePrefs] 把整份配置推给 LSPosed 框架，
 * 模块（跑在目标应用进程里）再从框架读回来 —— 所以本应用被杀掉/关掉都不影响开关生效。
 *
 * 开关项本身由 [HookToggle] 定义，这里只负责读写与迁移。
 *
 * @author Joker
 * @since 2026-11-30
 */
object AppSettings {

    /** 偏好文件名（模块侧 getRemotePreferences 用，不带 .xml） */
    const val FILE = "xposed_prefs"

    /** 位置漂移（定位点半径 10 米内随机游走），默认关 */
    const val KEY_DRIFT = "enable_drift"

    /** 旧版总开关：只在升级迁移时读，不再写 */
    private const val LEGACY_HIDE_DEVELOPER = "hide_developer_mode"

    /** 旧版总开关：只在升级迁移时读，不再写 */
    private const val LEGACY_HIDE_MOCK = "hide_mock_location"

    /**
     * 曾经拆出来、后来又合并回去的模拟定位四项。
     *
     * 迁移顺序：先看旧总开关，再看这几个（更早的一版把它们拆开过），
     * 取第一个存在的值作为新 `hide_mock` 的初值，然后把它们全部删掉。
     */
    private val LEGACY_MOCK_KEYS = arrayOf(
        LEGACY_HIDE_MOCK,
        "hide_mock_api",
        "hide_mock_extras",
        "hide_mock_field_mask",
        "hide_mock_setting"
    )

    private val LOCK = Any()

    @Volatile
    private var sPrefs: SharedPreferences? = null

    /**
     * 取配置
     */
    @JvmStatic
    fun prefs(context: Context): SharedPreferences = synchronized(LOCK) {
        sPrefs ?: context.applicationContext
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .also { sPrefs = it }
    }

    /**
     * 确保所有开关在偏好里都有**真实值**（首次启动 / 升级后调用）。
     *
     * 这一点很关键：如果用户从没拨过开关，prefs 里一个 key 都没有，
     * 模块读到的 map 就是空的，于是永远回落到默认值，表现就是「开关怎么改都没用」。
     * 写完（或本来就有）之后都同步一次给框架，保证框架那份不会一直是空表。
     *
     * 迁移：老版本只有两个总开关，升级后按它的值铺到对应分组的所有细分开关上，
     * 用户不会因为版本更新而突然「全部打开」或「全部关闭」。
     */
    @JvmStatic
    fun ensureDefaults(context: Context?) {
        if (context == null) {
            return
        }
        val p = prefs(context)
        // 旧版总开关的取值（没有就按默认 true）
        val legacyDev =
            !p.contains(LEGACY_HIDE_DEVELOPER) || p.getBoolean(LEGACY_HIDE_DEVELOPER, true)
        val legacyMock = LEGACY_MOCK_KEYS
            .firstOrNull { p.contains(it) }
            ?.let { p.getBoolean(it, true) }
            ?: true
        val missingDrift = !p.contains(KEY_DRIFT)
        val missingToggle = HookToggle.entries.any { !p.contains(it.key) }
        if (missingDrift || missingToggle) {
            // 必须先同步落盘再推给框架：apply() 会让框架读到旧值
            p.edit(commit = true) {
                if (missingDrift) {
                    putBoolean(KEY_DRIFT, false)
                }
                for (toggle in HookToggle.entries) {
                    if (!p.contains(toggle.key)) {
                        val fallback = if (toggle.group == HookGroup.MOCK) legacyMock else legacyDev
                        putBoolean(toggle.key, fallback)
                    }
                }
                // 迁移完把废弃的 key 清掉：它们已经不会再被读取或推送
                LEGACY_MOCK_KEYS.forEach { remove(it) }
                if (p.contains(LEGACY_HIDE_DEVELOPER)) {
                    remove(LEGACY_HIDE_DEVELOPER)
                }
            }
        }
        // 无论有没有改动都推一次：升级安装后框架里可能是空的
        RemotePrefs.pushAllAsync(context)
    }

    /**
     * 位置漂移是否开启（默认关）
     */
    @JvmStatic
    fun isDriftEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIFT, false)

    /**
     * 单个 hook 开关的当前值
     */
    @JvmStatic
    fun isToggleEnabled(context: Context, toggle: HookToggle): Boolean =
        prefs(context).getBoolean(toggle.key, toggle.default)

    /**
     * 写入单个 hook 开关，并同步给框架。
     *
     * 用 `apply()`：它在返回前就把值写进内存 map（后续 get 立刻能读到），
     * 落盘异步进行 —— 推送读的是同一份 SharedPreferences，不存在「先推后落盘」的竞态，
     * 而 `commit()` 会在拨开关时给主线程来一次同步磁盘写。
     */
    @JvmStatic
    fun setToggle(context: Context, toggle: HookToggle, value: Boolean) {
        prefs(context).edit { putBoolean(toggle.key, value) }
        RemotePrefs.pushAllAsync(context)
    }

    /**
     * 写入单个布尔开关（位置漂移这类非 hook 项用），并同步给框架
     */
    @JvmStatic
    fun setBool(context: Context, key: String, value: Boolean) {
        prefs(context).edit { putBoolean(key, value) }
        RemotePrefs.pushAllAsync(context)
    }

    /**
     * 读一个字符串配置（界面偏好这类非 hook 项用）。
     *
     * 与 [isToggleEnabled] 分开：hook 开关是布尔、走 `getRemotePreferences`；
     * 界面偏好是字符串，模块侧不读，只是存在同一份 prefs 里方便统一推送。
     *
     * @param defaultValue 没写过时返回它
     */
    @JvmStatic
    fun getString(context: Context, key: String, defaultValue: String?): String? =
        prefs(context).getString(key, defaultValue)

    /**
     * 写一个字符串配置并同步给框架
     */
    @JvmStatic
    fun setString(context: Context, key: String, value: String) {
        prefs(context).edit { putString(key, value) }
        RemotePrefs.pushAllAsync(context)
    }
}
