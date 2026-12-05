package com.joker.fake.location.ui.map.tile

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import com.joker.fake.location.ui.map.tile.AmapRegeo.fetchRegeo
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 逆地理编码：问「这个坐标在地图上叫什么」。
 *
 * 走**高德网页版**的 `/service/regeo`，不需要 Key，返回全是 **GCJ-02**（与保存的选点同一套）。
 * 官方 REST（`restapi.amap.com/v3/geocode/regeo`）实测无 Key 直接回 `INVALID_USER_KEY`，
 * 而 `/service/search`、`/service/poiInfo` 现在一个返回空列表、一个返回整页 HTML ——
 * 都不再用。**能用的只有这一个接口**，字段按实测写死（见 [fetchRegeo]）。
 *
 * ==== 实测返回结构（2026-12 抓的，别再靠猜） ====
 *
 * ```json
 * {
 *   "data": {
 *     "code": "1",
 *     "message": "Successful.",
 *     "province": "浙江省",
 *     "city": "杭州市",
 *     "district": "拱墅区",
 *     "desc": "浙江省,杭州市,拱墅区",
 *     "hn": "318号",
 *     "road_list": [
 *       {"name": "古新河(桃花河)绿道", "distance": "53", "level": "5"}
 *     ],
 *     "cross_list": [
 *       {"name": "密渡桥路--古新河绿道"}
 *     ],
 *     "pos": "在百盛金座附近, 在古新河(桃花河)绿道旁边, 靠近密渡桥路--古新河(桃花河)绿道路口",
 *     "sea_area": {"adcode": "", "name": ""}
 *   }
 * }
 * ```
 *
 * 上面这段是**合法 JSON**（两个数组各只留一条，其余条目省略），可以直接粘去校验或当夹具。
 *
 * 四个容易写错的地方：
 * 1. 省市区在 **data 顶层**，不嵌套在 `addressComponent` 里；
 * 2. `desc` 是**逗号**分隔的「省,市,区」，不是斜杠（本模块没读它，地址是自己拼的，
 *    这里记下来是因为抓包时最容易拿它当分隔符来源）；
 * 3. `hn` 是门牌号（`318号`）但**没有街道名**，街道要从 `road_list[0].name` 横向配；
 * 4. **`pos` 才是最详细的那一句** —— 「在百盛金座附近、在古新河绿道旁边、靠近某路口」，
 *    第一版完全没用它，所以用户只看到「拱墅区」三个字，这就是「信息不详细」的根因。
 *
 * @author Joker
 * @since 2026-12-05
 */
object AmapRegeo {

    private const val TAG = "AmapRegeo"

    private const val UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private const val REFERER = "https://www.amap.com/"

    /** 缓存上限：按条数算，200 条够覆盖一屏拖动的全部落点 */
    private const val CACHE_MAX = 200

    private const val TIMEOUT_MS = 6000

    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "regeo").apply { isDaemon = true }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 坐标（保留 5 位小数 ≈ 1 米）→ 结果
     */
    private val cache = object : LruCache<String, Result>(CACHE_MAX) {
        override fun sizeOf(key: String, value: Result): Int = 1
    }

    /**
     * 正在请求中的坐标 → 等这份结果的回调（拖动来回微调会让同一坐标被请求多次）
     */
    private val inFlight = ConcurrentHashMap<String, CopyOnWriteArrayList<(Result?) -> Unit>>()

    /**
     * 一条逆地理结果
     *
     * @param title 标题行：优先「街道+门牌」（`密渡桥路 318号`），
     *              没有门牌就用最近道路名，再没有就用行政区，最后用坐标
     * @param detail 补充行：`pos` 那句话（「在百盛金座附近…」），没有则为空
     * @param area 省市区（`浙江省杭州市拱墅区`），拼进完整地址用
     * @param street 街道 + 门牌（可能为空）
     */
    class Result(
        val title: String,
        val detail: String,
        val area: String,
        val street: String
    ) {

        /**
         * 存进「已保存位置」用的完整地址：`省市区 街道门牌 · pos`
         *
         * 去重顺序按信息量，重复的片段只留一次 —— 同一句话在标题和副标题里各出现一次很丑。
         */
        fun fullAddress(): String {
            val parts = ArrayList<String>(3)
            if (area.isNotBlank()) {
                parts.add(area)
            }
            if (street.isNotBlank() && !title.contains(street)) {
                parts.add(street)
            }
            val head = parts.joinToString(" ")
            return when {
                detail.isBlank() && head.isBlank() -> title
                detail.isBlank() -> if (head.contains(title)) head else "$head · $title".trim(
                    ' ',
                    '·'
                )

                head.isBlank() -> "$title · $detail"
                head.contains(title) -> "$head · $detail"
                else -> "$head $title · $detail"
            }
        }

        /** 标题栏第一行 */
        fun display(): String = title

        /** 标题栏第二行（可能为空，调用方自己决定隐不隐藏） */
        fun subtitle(): String = detail
    }

    // =========================== 对外 ===========================

    /**
     * 异步查一个坐标；回调在主线程，失败时参数为 null
     */
    @JvmStatic
    fun lookup(lat: Double, lng: Double, callback: (Result?) -> Unit) {
        val key = keyOf(lat, lng)
        cache.get(key)?.let {
            deliver(callback, it)
            return
        }

        val waiters = CopyOnWriteArrayList<(Result?) -> Unit>()
        waiters.add(callback)
        val running = inFlight.putIfAbsent(key, waiters)
        if (running != null) {
            running.add(callback)
            // 竞态兜底：请求刚好在这两步之间结束（登记已摘、结果已进缓存），这里自己补一次
            cache.get(key)?.let { deliver(callback, it) }
            return
        }

        pool.execute {
            var result: Result? = null
            try {
                result = fetch(lat, lng)
                if (result != null) {
                    cache.put(key, result)
                }
            } finally {
                inFlight.remove(key, waiters)
                for (waiter in waiters) {
                    deliver(waiter, result)
                }
            }
        }
    }

    /**
     * 不用网络的兜底：只给格式化坐标
     */
    @JvmStatic
    fun coordinateResult(lat: Double, lng: Double): Result =
        Result(formatCoord(lat, lng), "", "", "")

    // =========================== 内部 ===========================

    private fun keyOf(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.5f,%.5f", lat, lng)

    private fun formatCoord(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.6f, %.6f", lat, lng)

    private fun deliver(callback: (Result?) -> Unit, result: Result?) {
        mainHandler.post { callback(result) }
    }

    /**
     * 把接口返回拼成「标题 + 补充」
     */
    private fun fetch(lat: Double, lng: Double): Result? {
        val data = fetchRegeo(lat, lng) ?: return null

        val province = data.optString("province", "")
        val city = data.optString("city", "")
        val district = data.optString("district", "")
        val houseNumber = data.optString("hn", "")
        val pos = data.optString("pos", "")

        // 最近道路：road_list 已按距离升序，第一条就是最近的
        val roadList = data.optJSONArray("road_list")
        val nearestRoad = roadList?.optJSONObject(0)?.optString("name", "").orEmpty()

        // 行政区：去重（直辖市的 city 常为空或与 province 相同）
        val area = listOf(province, city, district)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("")

        // 街道门牌：hn 只有门牌（"318号"），没有街道名 —— 街道从最近道路补
        val street = when {
            nearestRoad.isNotBlank() && houseNumber.isNotBlank() -> "$nearestRoad $houseNumber"
            nearestRoad.isNotBlank() -> nearestRoad
            houseNumber.isNotBlank() -> houseNumber
            else -> ""
        }

        // 标题：街道门牌 > 最近道路 > 行政区 > 坐标
        val title = when {
            street.isNotBlank() -> street
            area.isNotBlank() -> area
            else -> formatCoord(lat, lng)
        }

        if (title.isBlank()) {
            return null
        }
        return Result(title, pos, area, street)
    }

    /**
     * 打 `/service/regeo`，返回 `data` 对象；失败返回 null
     *
     * 结构见类注释：省市区在顶层、`desc` 是逗号分隔、`pos` 是最详细的一句话。
     */
    private fun fetchRegeo(lat: Double, lng: Double): JSONObject? {
        val body =
            get("https://www.amap.com/service/regeo?longitude=$lng&latitude=$lat") ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: return null
        // code == "1" 才是成功；"0" 表示查不到（比如海上、境外）
        if (data.optString("code", "0") != "1") {
            Log.w(TAG, "regeo code=${data.optString("code")} msg=${data.optString("message")}")
            return null
        }
        return data
    }

    /**
     * 发一个 GET，返回 UTF-8 文本；失败返回 null
     */
    private fun get(url: String): String? {
        var conn: HttpURLConnection? = null
        var reader: BufferedReader? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", UA)
                // 网页接口会校验 Referer，缺了直接返回空
                setRequestProperty("Referer", REFERER)
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            if (conn.responseCode !in 200..299) {
                return null
            }
            reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            reader.readText()
        } catch (e: Throwable) {
            Log.w(TAG, "请求失败 -> ${e.message}")
            null
        } finally {
            runCatching { reader?.close() }
            conn?.disconnect()
        }
    }
}
