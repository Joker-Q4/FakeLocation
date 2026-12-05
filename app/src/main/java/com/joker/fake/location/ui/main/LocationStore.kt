package com.joker.fake.location.ui.main

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.joker.fake.location.XConstant
import com.joker.fake.location.ui.main.LocationStore.Companion.cachedList
import com.joker.fake.location.ui.model.LocationModel
import java.lang.reflect.Type

/**
 * 已保存位置的持久化（从 `MainActivity` 拆出）。
 *
 * 全部存在 [XConstant.Key.LOCATION] 这个偏好文件里：
 * 列表是 JSON、选中项是 long id。旧版本只存了一条 JSON，这里负责迁移并清掉旧键，
 * 否则用户把列表删空后重启会被「复活」。
 *
 * @author Joker
 * @since 2025-07-12
 */
class LocationStore(context: Context) {

    companion object {
        private const val TAG = "LocationStore"

        /**
         * 按 id 查找位置
         */
        @JvmStatic
        fun findById(list: List<LocationModel>, id: Long): LocationModel? {
            for (model in list) {
                if (model.id == id) {
                    return model
                }
            }
            return null
        }

        private const val KEY_LAST_FIX = "last_fix"

        /**
         * 进程级位置列表缓存。
         *
         * 主题切换靠 recreate 实现，`onCreate` 会再跑一次 `load()`；从偏好里读 JSON 再解析
         * 是重建路径上的卡顿源。这份数据在进程存活期间只有 [save] 会改，所以缓存一份最省事。
         * `@Volatile`：读写都在主线程，加一层保险不影响正确性。
         */
        @Volatile
        private var cachedList: MutableList<LocationModel>? = null

        /**
         * 缓存设备最后一次**真实**定位，供地图页打开时直接落点。
         *
         * 取不到实时定位的那几秒里，地图不该停在"上次打钩选中的位置"，
         * 至少应该落在用户最近一次真实所在处。用 apply() 异步写即可：
         * 丢一次也只是下次少个缓存，不影响正确性。
         */
        @JvmStatic
        fun saveLastFix(context: Context, latitude: Double, longitude: Double) {
            context.applicationContext
                .getSharedPreferences(XConstant.Key.LOCATION, Context.MODE_PRIVATE)
                .edit { putString(KEY_LAST_FIX, "$latitude,$longitude") }
        }

        /**
         * 读回最后一次真实定位；没存过或格式不对返回 null
         */
        @JvmStatic
        fun lastFix(context: Context): DoubleArray? {
            val raw = context.applicationContext
                .getSharedPreferences(XConstant.Key.LOCATION, Context.MODE_PRIVATE)
                .getString(KEY_LAST_FIX, null) ?: return null
            val comma = raw.indexOf(',')
            if (comma <= 0) {
                return null
            }
            return try {
                doubleArrayOf(
                    raw.substring(0, comma).toDouble(),
                    raw.substring(comma + 1).toDouble()
                )
            } catch (_: NumberFormatException) {
                null
            }
        }
    }

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(XConstant.Key.LOCATION, Context.MODE_PRIVATE)

    private val gson = Gson()

    /**
     * 读取位置列表，兼容旧版单条数据。
     *
     * 命中 [cachedList] 时直接返回副本：主题切换会重建 Activity，`onCreate` 里要重新
     * 走一遍这个方法。从 SharedPreferences 读一坨 JSON 再 Gson 解析，在重建路径上是
     * 实打实的卡顿源，而这份数据在进程活着期间根本不会变（变了 [save] 会同步缓存）。
     */
    fun load(): MutableList<LocationModel> {
        cachedList?.let { return ArrayList(it) }
        val list = readFromPrefs()
        cachedList = ArrayList(list)
        return list
    }

    /**
     * 真正读盘 + 解析的那条路径（只在缓存未命中时走）
     */
    private fun readFromPrefs(): MutableList<LocationModel> {
        val list = ArrayList<LocationModel>()

        val listJson = prefs.getString(XConstant.Key.LOCATION_LIST, null)
        if (listJson != null) {
            try {
                val type: Type = object : TypeToken<List<LocationModel>>() {}.type
                val parsed: List<LocationModel>? = gson.fromJson(listJson, type)
                if (parsed != null) {
                    list.addAll(parsed)
                }
            } catch (e: Exception) {
                Log.e(TAG, "解析位置列表失败", e)
            }
        }

        // 兼容迁移：列表为空但旧版有单条数据 → 迁移过来
        if (list.isEmpty()) {
            val oldJson = prefs.getString(XConstant.Key.LOCATION, null)
            if (oldJson != null) {
                try {
                    val oldModel = gson.fromJson(oldJson, LocationModel::class.java)
                    if (oldModel?.address != null) {
                        if (oldModel.id == 0L) {
                            // 与 LocationModel 统一：别再用裸毫秒时间戳，同一毫秒会撞 id
                            oldModel.id = LocationModel.nextId()
                        }
                        list.add(oldModel)
                        save(list)
                    }
                    // 迁移完必须清掉旧的单条数据键，否则用户把列表全部删空后，
                    // 下次启动又会走这里把已删除的位置「复活」
                    prefs.edit { remove(XConstant.Key.LOCATION) }
                } catch (e: Exception) {
                    Log.e(TAG, "迁移旧位置数据失败", e)
                }
            }
        }
        return list
    }

    /**
     * 保存整个列表
     */
    fun save(list: List<LocationModel>) {
        cachedList = ArrayList(list)
        prefs.edit { putString(XConstant.Key.LOCATION_LIST, gson.toJson(list)) }
    }

    /**
     * 读取选中项 id；列表里已不存在时返回 -1
     */
    fun loadSelectedId(list: List<LocationModel>): Long {
        val id = prefs.getLong(XConstant.Key.LOCATION_SELECTED_ID, -1)
        if (id != -1L && findById(list, id) == null) {
            return -1
        }
        return id
    }

    /**
     * 记住选中项
     */
    fun saveSelectedId(id: Long) {
        prefs.edit { putLong(XConstant.Key.LOCATION_SELECTED_ID, id) }
    }
}
