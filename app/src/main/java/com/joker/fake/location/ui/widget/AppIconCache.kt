package com.joker.fake.location.ui.widget

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.LruCache

/**
 * 应用图标的内存缓存（模块状态列表用）。
 *
 * 为什么需要缓存：作用域里勾几十个应用很常见，而 `PackageManager.getApplicationIcon()`
 * 每次都要去解析目标 APK 的资源 —— 这个列表每次「刷新」都会重建全部行，
 * 不缓存就是几十次重复解析。
 *
 * 为什么可以放主线程同步加载：`PackageManagerService` 自己就有应用信息缓存，
 * 首次加载一个图标是毫秒级；做成异步反而会出现「先空着、过一会儿图标才补上」的跳动，
 * 得不偿失。这里用 [LruCache] 兜住重复访问就够了。
 *
 * 缓存的是 `Drawable`，与我们的主题无关 —— 应用图标是目标应用自己的资源，不随换肤变化。
 *
 * @author Joker
 * @since 2026-12-02
 */
object AppIconCache {

    /** 每个图标落在几十 KB 量级，64 个条目对列表来说足够、也不会顶到内存上限 */
    private const val MAX_ENTRIES = 64

    /**
     * 值包一层 [Holder]：图标可能是 null（包已卸载 / 跨用户）。
     * 直接 `put(key, null)` 在 LruCache 里和"没命中"无法区分，会导致每次刷新都重新查一遍。
     */
    private class Holder(val icon: Drawable?)

    private val cache = LruCache<String, Holder>(MAX_ENTRIES)

    /**
     * 取应用图标；拿不到时返回 null，调用方负责显示占位块。
     */
    @JvmStatic
    fun load(context: Context, packageName: String): Drawable? {
        cache.get(packageName)?.let { return it.icon }
        val icon = try {
            context.packageManager.getApplicationIcon(packageName)
        } catch (e: Throwable) {
            // NameNotFoundException：作用域里的包已经卸载，或属于别的用户
            null
        }
        cache.put(packageName, Holder(icon))
        return icon
    }
}
