package com.joker.fake.location.ui.map

import android.app.Activity
import android.content.Context
import android.location.LocationManager
import android.view.LayoutInflater
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.fuck.e.R
import com.fuck.e.databinding.DialogMapPickerBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.joker.fake.location.ui.main.LocationStore
import com.joker.fake.location.ui.map.tile.AmapRegeo
import com.joker.fake.location.ui.map.tile.TileMapView
import com.joker.fake.location.utils.DialogUtil
import com.joker.fake.location.utils.LocationUtil
import com.joker.fake.location.utils.ToastUtil
import java.util.Locale

/**
 * 内嵌选点弹框：**不需要高德 Key** 的选点方式。
 *
 * 地图中心就是选中点，拖动时标题栏的坐标实时跟着变，停手 400 ms 去查地名。
 *
 * ==== 只有地图，没有手填 ====
 *
 * 手填坐标会让用户被迫理解「GCJ-02 / WGS-84」，而这个弹框的价值就是「不用想坐标」。
 * 需要精确输入时用「打开地图页」那条路。
 *
 * ==== 底图跟随主题，不给单独开关 ====
 *
 * 深色界面里弹出一张亮地图很刺眼，所以夜间 / 普通由 [com.joker.fake.location.settings.Appearance.isNight] 决定，
 * 随 `AppCompatDelegate` 重建时自动跟着变。卫星底图也一并去掉 ——
 * 这个弹框是用来"认路定点"的，路网比影像有用。
 *
 * ==== 修过的坑（这些都是实测会出问题的，不是「可能」） ====
 *
 * 1. **地图区整块空白**：`WRAP_CONTENT` 窗口里放 `0dp/weight` 会量出 0 高度。
 *    改成固定高度（见布局注释）。
 * 2. **坐标不动、松手才跳**：拖动时只累加像素偏移、抬手才折算经纬度，
 *    回调出去的一直是旧坐标。现在每次移动都同步更新。
 * 3. **拖动方向与手势相反**：纬度那行写成过 `+ dy`。世界像素 Y 与纬度反向，
 *    必须是 `- dy`；公式推导见 [TileMapView.panByPixels] 的注释。
 * 4. **缩放不跟手 / 锚点跑掉**：连续缩放 + 两指锚点，符号与拖动同一套。
 * 5. **地名张冠李戴**：回包时中心已被拖走，仍把旧地名写上去。现在回包先比一次坐标。
 * 6. **第二次打开不在地图上**：`show()` 刚返回时 `width/height` 还是 0，
 *    首帧算出的中心是错的。改成 `post` 到下一帧再套中心。
 *
 * 经纬度一律 **GCJ-02**，与 `LocationModel` / [LocationStore] 完全一致，
 * `MockLocationService` 写系统前才统一 `gcj02_To_Gps84`。
 *
 * @author Joker
 * @since 2026-12-05
 */
class TileMapDialog(
    private val activity: Activity,
    private val initialLat: Double?,
    private val initialLng: Double?,
    private val initialAddress: String?
) {

    /**
     * 选点回调
     */
    fun interface OnPickedListener {
        /**
         * @param address 地名；查不到时是格式化后的坐标串
         * @param latitude 纬度（GCJ-02）
         * @param longitude 经度（GCJ-02）
         */
        fun onPicked(address: String, latitude: Double, longitude: Double)
    }

    private var dialog: AlertDialog? = null

    /** 当前这次 show 的绑定；关掉即置空（视图不能跨弹框复用） */
    private var binding: DialogMapPickerBinding? = null

    /** 当前展示的完整地址，确认时优先用它 */
    private var placeName: String = ""

    /** 当前这条逆地理结果（两级地址：街道门牌 + pos 补充） */
    private var parsedAddress: AmapRegeo.Result? = null

    /** 上一次真正发过逆地理编码的中心点 */
    private var lastGeocodeLat = Double.NaN
    private var lastGeocodeLng = Double.NaN

    private var onPickedListener: OnPickedListener? = null

    /** 上一次排的逆地理任务，拖动时用新的顶掉旧的 */
    private var pendingRegeo: Runnable = Runnable { }

    /**
     * 选点回调
     */
    fun setOnPickedListener(listener: OnPickedListener?) {
        onPickedListener = listener
    }

    // =========================== 生命周期 ===========================

    /**
     * 显示弹框。已经开着时把地图移回初始点，不重建窗口
     */
    fun show() {
        if (dialog?.isShowing == true) {
            applyCenter()
            return
        }
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }

        val content = DialogMapPickerBinding.inflate(LayoutInflater.from(activity))
        binding = content
        bindViews(content)

        val created = MaterialAlertDialogBuilder(activity)
            .setView(content.root)
            .create()
        dialog = created

        // 窗口背景透明 + 清掉默认内边距，圆角与阴影交给卡片。
        // 宽度比普通弹框（340dp）宽一档：地图要横向空间，340dp 上连一条街都看不全。
        // 仍然是「屏宽减两侧留白」与上限的较小者，窄屏不会溢出。
        DialogUtil.applyCardWindow(created, MAP_DIALOG_MAX_WIDTH_DP)
        created.setOnShowListener {
            // show 之后个别 ROM 会把窗口背景/宽度改回去，再设一次（和其它弹框一致）
            DialogUtil.applyCardWindow(created, MAP_DIALOG_MAX_WIDTH_DP)
            // 小屏兜底：卡片总高 = 标题约 75 + 地图 + 底栏 58 + 内边距 16。
            // 地图区是固定 360dp，360×640dp 这类小屏上会几乎顶满，
            // 这里按「屏高可用部分」反推一个上限，超出就压地图区高度。
            clampMapHeightToScreen(content)
        }
        created.setOnDismissListener {
            dialog = null
            binding = null
        }
        created.show()

        // 必须等这一帧量完再套中心：show() 刚返回时 width/height 还是 0，
        // 那时算出来的「中心点」会被写成默认坐标，第二次打开也回不到原位置。
        content.root.post { applyCenter() }
    }

    /**
     * 弹框是否可见
     */
    val isShowing: Boolean
        get() = dialog?.isShowing == true

    /**
     * 小屏兜底：地图区高度同时受两个上限约束 ——「屏高的 65%」与
     * 「屏高 − 固定开销（标题 75 + 底栏 58 + 卡片内边距 16 + 弹框外边距 32 = 181dp）」。
     *
     * 地图区在布局里固定 460dp，在 360×640dp 这类小屏上，卡片总高会到 609dp，
     * 加上系统栏几乎顶满，观感很挤（而且遮住了背后的操作感）。
     * 这里只在「确实超高」时才缩，正常尺寸的手机不动 —— 保持固定高度带来的稳定布局。
     */
    private fun clampMapHeightToScreen(content: DialogMapPickerBinding) {
        val metrics = content.root.resources.displayMetrics
        val screenHeightDp = metrics.heightPixels / metrics.density
        // 标题 + 底栏 + 内边距 + 弹框外边距的固定开销（按当前布局估）
        val chromeDp = TITLE_BLOCK_DP + BOTTOM_BAR_DP + CARD_PADDING_DP + CARD_MARGIN_DP
        val maxMapDp = screenHeightDp * MAP_HEIGHT_SCREEN_RATIO
        val desiredDp = content.root.context.resources
            .getDimensionPixelSize(R.dimen.map_picker_map_height) / metrics.density
        val targetDp = minOf(desiredDp, maxMapDp, screenHeightDp - chromeDp)
        if (targetDp >= desiredDp) {
            // 本来就放得下，不动
            return
        }
        val lp = content.tileMap.layoutParams
        if (lp != null) {
            lp.height = (targetDp * metrics.density).toInt()
            content.tileMap.layoutParams = lp
        }
    }

    /**
     * 安全关闭
     */
    fun dismiss() {
        dialog?.dismiss()
    }

    // =========================== 绑定 ===========================

    private fun bindViews(content: DialogMapPickerBinding) {
        val map = content.tileMap

        map.setOnCenterChangedListener { lat, lng ->
            content.tvCoord.text = format(lat, lng)
            scheduleRegeo(lat, lng)
        }

        content.btnZoomIn.setOnClickListener { map.zoomBy(1) }
        content.btnZoomOut.setOnClickListener { map.zoomBy(-1) }
        content.btnMyLocation.setOnClickListener { locateMe(content) }

        content.btnCancel.setOnClickListener { dismiss() }
        content.btnConfirm.setOnClickListener { confirm(content) }
    }

    // =========================== 中心点 ===========================

    /**
     * 套上初始中心。
     *
     * 优先级：调用方带来的点（上次选中的位置）→ 设备最后一次真实定位 → 默认点。
     */
    private fun applyCenter() {
        val content = binding ?: return
        val map = content.tileMap
        val lat = initialLat
        val lng = initialLng
        if (lat != null && lng != null && TileMapView.isValid(lat, lng)) {
            map.setCenter(lat, lng)
        } else {
            val lastFix = LocationStore.lastFix(activity)
            if (lastFix != null && TileMapView.isValid(lastFix[0], lastFix[1])) {
                map.setCenter(lastFix[0], lastFix[1])
            }
        }
        placeName = initialAddress.orEmpty()
        parsedAddress = null
        content.tvPlace.text = placeName.ifBlank { activity.getString(R.string.map_picker_loading) }
        // 用空串占位而不是隐藏：隐藏会让卡片总高变化，弹框跟着上下跳（见布局注释）
        content.tvPlaceDetail.text = ""
        val center = map.currentCenter()
        content.tvCoord.text = format(center[0], center[1])
        scheduleRegeo(center[0], center[1], immediate = true)
    }

    /**
     * 排一次逆地理编码。
     *
     * 拖动时 `onCenterChanged` 高频回调，两道闸：移动小于 5 米直接返回；
     * 否则延迟 400 ms 再发，拖动过程中不断顶掉上一次。
     */
    private fun scheduleRegeo(lat: Double, lng: Double, immediate: Boolean = false) {
        if (!TileMapView.isValid(lat, lng)) {
            return
        }
        if (!immediate && isSameArea(lat, lng)) {
            return
        }
        val content = binding ?: return
        val handler = content.root.handler ?: return
        content.tvLoading.isVisible = true

        lastGeocodeLat = lat
        lastGeocodeLng = lng
        val request = Runnable {
            AmapRegeo.lookup(lat, lng) { result ->
                val current = binding ?: return@lookup
                // 回包时中心可能已经被拖走：只在还停在这个点时才写地名，否则会张冠李戴
                val center = current.tileMap.currentCenter()
                if (!isSameArea(center[0], center[1], lat, lng)) {
                    return@lookup
                }
                current.tvLoading.isVisible = false
                if (result != null) {
                    parsedAddress = result
                    renderAddress(current, result)
                } else if (parsedAddress == null) {
                    AmapRegeo.coordinateResult(lat, lng).let {
                        parsedAddress = it
                        renderAddress(current, it)
                    }
                }
            }
        }
        handler.removeCallbacks(pendingRegeo)
        pendingRegeo = request
        if (immediate) {
            handler.post(request)
        } else {
            handler.postDelayed(request, REGEO_DEBOUNCE_MS)
        }
    }

    /**
     * 把逆地理结果写到标题区：第一行是街道门牌，第二行是 pos 那句补充
     */
    private fun renderAddress(content: DialogMapPickerBinding, result: AmapRegeo.Result) {
        placeName = result.fullAddress()
        content.tvPlace.text = result.display()
        // 空串占位而不是隐藏：见布局注释（隐藏会改卡片高度，弹框跳）
        content.tvPlaceDetail.text = result.subtitle()
    }

    private fun isSameArea(lat: Double, lng: Double): Boolean {
        return !(lastGeocodeLat.isNaN() || lastGeocodeLng.isNaN()) && isSameArea(
            lat,
            lng,
            lastGeocodeLat,
            lastGeocodeLng
        )
    }

    /**
     * 两点距离是否小于 [GEOCODE_MIN_MOVE_M] 米
     */
    private fun isSameArea(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Boolean {
        if (lat1 == lat2 && lng1 == lng2) {
            return true
        }
        val result = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lng1, lat2, lng2, result)
        return result[0] < GEOCODE_MIN_MOVE_M
    }

    // =========================== 操作 ===========================

    /**
     * 回到设备当前位置。
     *
     * 用系统 [LocationManager]（不需要 Key）。`getLastKnownLocation` 是同步 binder，
     * 但弹框开着时本来就在等用户操作，留主线程比「切后台再切回来」出结果更快。
     * 系统给的是 WGS-84，这里转一次 GCJ-02 再显示。
     */
    private fun locateMe(content: DialogMapPickerBinding) {
        val location = readSystemLocation()
        if (location == null) {
            ToastUtil.show(R.string.map_picker_no_location)
            return
        }
        val gcj = LocationUtil.gps84_To_Gcj02(location.latitude, location.longitude)
        placeName = ""
        parsedAddress = null
        content.tvPlace.text = activity.getString(R.string.map_picker_loading)
        content.tvPlaceDetail.text = ""
        content.tileMap.setCenter(gcj[0], gcj[1])
        content.tvCoord.text = format(gcj[0], gcj[1])
        scheduleRegeo(gcj[0], gcj[1], immediate = true)
    }

    /**
     * 读设备最后一次定位（GPS 优先，退到网络再退到被动）
     */
    private fun readSystemLocation(): android.location.Location? = try {
        val lm = activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            ?: lm?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)
    } catch (_: SecurityException) {
        null
    } catch (_: Throwable) {
        null
    }

    /**
     * 确认选点：用地图中心
     */
    private fun confirm(content: DialogMapPickerBinding) {
        val center = content.tileMap.currentCenter()
        hideKeyboard()
        val address = placeName.ifBlank { format(center[0], center[1]) }
        dismiss()
        onPickedListener?.onPicked(address, center[0], center[1])
    }

    private fun format(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.6f, %.6f", lat, lng)

    private fun hideKeyboard() {
        val view = activity.currentFocus ?: return
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private companion object {

        /**
         * 地图弹框的卡片宽度上限（dp）。
         *
         * 普通弹框是 340dp（[DialogUtil] 的默认值），地图要宽一档 ——
         * 340dp 上只能看到两三条街，选点基本没法用。
         * 400dp 在 360dp 宽的小屏上仍然会自动收成「屏宽 - 32dp」，不会溢出。
         */
        const val MAP_DIALOG_MAX_WIDTH_DP = 400

        /** 拖动后多久真正发逆地理请求 */
        const val REGEO_DEBOUNCE_MS = 400L

        /** 中心点移动小于这个距离（米）不重查地名 */
        const val GEOCODE_MIN_MOVE_M = 5f

        /** 标题区固定开销（dp）：内外边距 + 三行文字 */
        const val TITLE_BLOCK_DP = 75

        /** 底栏固定开销（dp）：上边距 10 + 按钮 48 */
        const val BOTTOM_BAR_DP = 58

        /** 卡片上下内边距（dp）：top 6 + bottom 10 */
        const val CARD_PADDING_DP = 16

        /** 弹框外边距（dp）：CardView 的 layout_margin 上下各 16 */
        const val CARD_MARGIN_DP = 32

        /**
         * 小屏时地图区最多占屏幕高度的比例。
         *
         * 0.65 而不是 0.55：地图弹框的存在意义就是"看路网"，压到 55% 会让
         * 1080×2340（≈851dp 高）这类常见屏被砍到 468dp，白给了布局里设的 460dp。
         * 65% 能容纳到 ≈553dp，同时仍给标题/底栏/系统栏留够空间。
         */
        const val MAP_HEIGHT_SCREEN_RATIO = 0.65f
    }
}
