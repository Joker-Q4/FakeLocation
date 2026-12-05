package com.joker.fake.location.ui.map

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.location.AMapLocationListener
import com.amap.api.maps.AMap
import com.amap.api.maps.AMap.OnCameraChangeListener
import com.amap.api.maps.AMap.OnMapLoadedListener
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.LocationSource
import com.amap.api.maps.LocationSource.OnLocationChangedListener
import com.amap.api.maps.TextureMapView
import com.amap.api.maps.model.BitmapDescriptor
import com.amap.api.maps.model.BitmapDescriptorFactory
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.MyLocationStyle
import com.amap.api.services.core.AMapException
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.core.PoiItem
import com.amap.api.services.geocoder.GeocodeResult
import com.amap.api.services.geocoder.GeocodeSearch
import com.amap.api.services.geocoder.GeocodeSearch.OnGeocodeSearchListener
import com.amap.api.services.geocoder.RegeocodeQuery
import com.amap.api.services.geocoder.RegeocodeResult
import com.amap.api.services.poisearch.PoiResult
import com.amap.api.services.poisearch.PoiSearch
import com.amap.api.services.poisearch.PoiSearch.OnPoiSearchListener
import com.fuck.e.R
import com.gyf.immersionbar.ImmersionBar
import com.joker.fake.location.settings.Appearance
import com.joker.fake.location.ui.PermissionUtil
import com.joker.fake.location.ui.adapter.SearchResultAdapter
import com.joker.fake.location.ui.main.LocationStore
import com.joker.fake.location.utils.DialogUtil
import com.joker.fake.location.utils.ToastUtil
import com.joker.fake.location.utils.ViewUtil


/** logcat 过滤用 */
private const val TAG = "MapActivity"

/**
 * 地图选点页：高德地图 + 关键字搜索 + 逆地理编码
 *
 * @author Joker
 * @since 2025-07-12
 */
open class MapActivity : AppCompatActivity(), LocationSource, AdapterView.OnItemClickListener,
    View.OnClickListener {

    private var mMapView: TextureMapView? = null
    private var mListView: ListView? = null
    private var mTvPrompt: TextView? = null

    private var mAMap: AMap? = null
    private var mSearchResultAdapter: SearchResultAdapter? = null
    private var mAMapLocationClient: AMapLocationClient? = null
    private var mOnLocationChangedListener: OnLocationChangedListener? = null
    private var mGeocodeSearch: GeocodeSearch? = null
    private var mQuery: PoiSearch.Query? = null
    private var mPoiSearch: PoiSearch? = null
    private var mCurMarker: Marker? = null
    private var mSearchLatLonPoint: LatLonPoint? = null
    private var mLocationMarker: Marker? = null
    private var isItemClickAction = false

    /** 列表当前滚动状态：非 IDLE 时把结果刷新挂起，停稳后再一次性应用 */
    private var listScrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE

    /** 滚动中收到的结果刷新，等 `SCROLL_STATE_IDLE` 时执行 */
    private var pendingResultsUpdate: (() -> Unit)? = null

    /** 打开时带进来的目标点（上次选中的位置），有它就不用等 GPS 才有画面 */
    /** 上次把「最后一次定位」写盘的时间（节流：每 10s 最多写一次） */
    private var lastFixSavedAt = 0L

    /** 是否已经跟着第一次定位结果移动过镜头（避免每次定位都抢镜头，拖动时特别明显） */
    private var isCameraFollowed = false

    /**
     * 当前这份定位 client 是否已经发起过 {@code startLocation()}。
     * <p>
     * 高德地图在 {@code setLocationSource()} 与 {@code isMyLocationEnabled = true} 时会
     * **多次**调用 {@link #activate}。如果每次调用都 startLocation()，等于并发跑好几轮
     * 「一次性定位」：先成功的那轮把蓝点画出来了，后失败的那轮回调 errorCode != 0，
     * 于是弹一句「定位失败，请开启定位后再重新尝试」—— 而地图上明明已经定位到了。
     * <p>
     * 失败时会复位，保证用户再点「我的位置」还能重试。
     */
    private var locationStarted = false

    /**
     * 本次页面生命周期内是否已经成功拿到过定位。
     * <p>
     * 成功过一次之后，后续的失败回调只记日志、不弹提示：一次性定位的收尾回调、
     * 重试超时都会走到这里，用户看到位置已经对了，再提醒他「定位失败」纯属误导。
     */
    private var hasLocationFix = false

    /**
     * 上一次定位是否失败（且没拿到坐标）。
     * <p>
     * 失败后要允许再次 activate() 重试；成功过则不需要重复发起。
     * 单靠 locationStarted 会把「失败」和「已成功」当成同一种状态，
     * 于是失败一次之后「我的位置」就再也没反应了。
     */
    private var lastLocationFailed = false

    /**
     * 地图是否已经出过第一帧（{@code onMapLoaded}）。
     * <p>
     * 没出图之前不拉起定位 SDK：高德定位初始化要加载 so、发网络请求，
     * 和地图瓦片抢主线程和带宽，表现就是「进地图页要等一下才看到地图」。
     */
    private var isMapLoaded = false

    /**
     * `onMapLoaded` 的时间戳（`SystemClock.uptimeMillis()`）。
     *
     * 换成 3D SDK（TextureMapView）之后，瓦片是在 GL 渲染线程画的，不再占 UI 线程，
     * 这个稳定期已经不是「防掉帧」的必需品了；保留它只是为了让结果列表别和
     * 地图首屏动画抢注意力（首帧出图那一刻列表突然弹出来会显得很突兀）。
     * 值也从 1500ms 降到 400ms —— 3D 下没有必须等待的瓦片解码窗口了。
     */
    private var mapLoadedAt = 0L

    /** 是否已经排过「地图加载超时兜底」的定时器（避免 activate 多次重复排） */
    private var locationFallbackScheduled = false

    /** 当前是否有一个待执行的逆地理编码（拖动时不必每帧都去 removeCallbacks） */
    private var geocodeScheduled = false

    /** 上一次真正发过逆地理编码的中心点，位移太小时直接跳过，省掉一次网络往返 + 列表刷新 */
    private var lastGeocodeLat = 0.0
    private var lastGeocodeLng = 0.0

    /**
     * 两个 Marker 的图标只解析一次。
     * 原来每次建 Marker 都调 BitmapDescriptorFactory.fromResource()，等于每次都在主线程解码位图。
     */
    private val centerPinIcon: BitmapDescriptor by lazy {
        themedMarker(R.drawable.ic_map_pin, 40)
    }
    private val currentLocationIcon: BitmapDescriptor by lazy {
        buildLocationDot()
    }

    /** 拖动地图时的逆地理编码防抖，避免每移动一次就发一次网络请求 */
    private val geocodeHandler = Handler(Looper.getMainLooper())
    private val geocodeRunnable = Runnable {
        geocodeScheduled = false
        geocodeAddress()
    }

    /** 瓦片稳定期结束后，把挂起的结果刷新应用到列表 */
    private val resultFlushHandler = Handler(Looper.getMainLooper())
    private val resultFlushRunnable = Runnable { flushPendingResults() }

    /** 地图加载超时兜底：到点还没 onMapLoaded，也照样发起定位 */
    private val locationFallbackRunnable = Runnable {
        locationFallbackScheduled = false
        startLocationInternal()
    }

    /**
     * 初始化地图、定位客户端、POI 列表与权限；有上次选中坐标时直接定位过去
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_map)
        val actionBar = actionBar
        actionBar?.setDisplayHomeAsUpEnabled(true)
        val left: ImageView = findViewById(R.id.tb_left)
        val search: ImageView = findViewById(R.id.tb_search)
        val right: ImageView = findViewById(R.id.tb_right)
        val toolBar: Toolbar = findViewById(R.id.toolBar)
        left.setOnClickListener(this)
        search.setOnClickListener(this)
        right.setOnClickListener(this)

        mMapView = findViewById(R.id.map_view)
        mMapView?.onCreate(savedInstanceState)
        // 注意：mapType 必须等 mAMap 赋值之后再设（见下面 mAMap = mMapView?.map 那行），
        // 否则 mAMap 还是 null，`mAMap?.mapType = ...` 会被安全调用直接吞掉 —— 表现就是
        // 深色模式下地图仍然是亮色瓦片。
        mListView = findViewById(R.id.list_view)
        mTvPrompt = findViewById(R.id.tv_prompt)
        mSearchResultAdapter = SearchResultAdapter(this)
        mListView?.adapter = mSearchResultAdapter
        mListView?.onItemClickListener = this
        // 滚动期间不刷新列表：刚进地图页时，逆地理编码的回包常常正好落在
        // 用户刚开始滑动的那一下 —— notifyDataSetChanged 会让 ListView 丢掉
        // 复用视图、重新测量全部可见行，一帧就能掉到 30ms 以上。
        mListView?.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, scrollState: Int) {
                listScrollState = scrollState
                if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                    flushPendingResults()
                }
            }

            override fun onScroll(
                view: AbsListView,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int
            ) {
                // 只要滚动位置，不需要做事
            }
        })
        refreshResultsPanel()
        mAMap = mMapView?.map
        // 深色主题交给 3D SDK 的夜间地图类型（真实夜间瓦片：暗底 + 低饱和路网 + 亮路名的字号），
        // 不再像 2D 时代那样给整块地图叠一层 35% 黑遮罩 —— 遮罩只能把白瓦片压灰，
        // 地形和路名会一起糊掉。
        mAMap?.mapType =
            if (Appearance.isNight(this)) AMap.MAP_TYPE_NIGHT else AMap.MAP_TYPE_NORMAL
        mAMap?.uiSettings?.isZoomControlsEnabled = false
        // 指南针和比例尺都是在相机变化时实时重绘的覆盖物，
        // 拖动地图时它们每帧都要刷新，关掉能明显减少掉帧（2D SDK 没有 tilt / rotate 手势接口）
        mAMap?.uiSettings?.isCompassEnabled = false
        mAMap?.uiSettings?.isScaleControlsEnabled = false
        mAMap?.setLocationSource(this)
        mAMap?.uiSettings?.isMyLocationButtonEnabled = true
        // 精度圈按 accuracy 画，网络定位时 accuracy 常是几百米到几公里，会糊住半张地图
        mAMap?.myLocationStyle = buildMyLocationStyle()
        mAMap?.setOnCameraChangeListener(MyOnCameraChangeListener())
        mAMap?.setOnMapLoadedListener(MyOnMapLoadedListener())
        // 地图尺寸变化（键盘弹出、分屏、旋转）时重新把图钉钉到新的正中：
        // 它走的是屏幕像素定位，不跟地图一起投影，所以只有 View 尺寸变了才需要重钉
        mMapView?.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                pinMarkerToScreenCenter()
            }
        }
        mGeocodeSearch = GeocodeSearch(applicationContext)
        mGeocodeSearch?.setOnGeocodeSearchListener(MyOnGeocodeSearchListener())

        // 带进来的目标点：直接把镜头挪过去。
        // 之后由 onCameraChangeFinish 统一走到"移动中心标记 + 逆地理编码"，
        // 用户不用等 GPS 冷启动（户外 5~30 秒）就能看到地址和 POI。
        applyInitialCenter(intent)

        // 权限已经授予时不再走一次异步申请，直接打开"我的位置"
        if (PermissionUtil.isGranted(this, PermissionUtil.mapPermissions())) {
            mAMap?.isMyLocationEnabled = true
        } else {
            PermissionUtil.request(this, PermissionUtil.mapPermissions()) { _, denied ->
                if (denied.isEmpty()) {
                    mAMap?.isMyLocationEnabled = true
                } else {
                    ToastUtil.show(R.string.map_toast_permission_failed)
                }
            }
        }
        ImmersionBar.with(this)
            .keyboardEnable(false)
            .titleBar(toolBar)
            // 顶栏用的是 ?attr/colorPrimary：浅色模式下是深青（要白图标），
            // 深色模式下 primary 提亮成浅青（要深色图标），所以状态栏图标得跟着模式反一下。
            // 不设的话 ImmersionBar 默认走白图标，深色模式里就变成浅底白字。
            .statusBarDarkFont(Appearance.isNight(this))
            .init()
    }

    /**
     * singleTop 复用同一个实例时，系统只回调 onNewIntent（不会再走 onCreate），
     * 必须在这里把新 Intent 接过来，否则第二次点「从地图添加新位置」画面还停在上一次的位置。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 换成最新的 Intent，getIntent() 之后拿到的才是本次参数
        setIntent(intent)
        applyInitialCenter(intent)
    }

    /**
     * 打开地图时的初始视野。
     *
     * 优先级：**设备最后一次真实定位 → Intent 带进来的点 → 等实时定位**。
     *
     * 原来直接用 Intent 里的点（= 首页当前打钩选中的位置），所以每次进来都停在
     * 上次确认过的地方，而不是"我现在在哪"。现在先落在最近一次真实定位上，
     * 实时定位一到还会再接管一次镜头（见 onLocationChanged）。
     *
     * 用 hasExtra 判断"有没有带目标点"，不要拿 0.0 当哨兵：
     * 纬度 0（赤道）和经度 0（本初子午线）都是合法坐标。
     */
    private fun applyInitialCenter(intent: Intent?) {
        val lastFix = LocationStore.lastFix(this)
        if (lastFix != null) {
            Log.i(TAG, "初始视野用最后一次定位: ${lastFix[0]}, ${lastFix[1]}")
            showPrompt()
            mAMap?.moveCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(lastFix[0], lastFix[1]), 16f)
            )
            return
        }
        if (intent == null
            || !intent.hasExtra(EXTRA_LATITUDE)
            || !intent.hasExtra(EXTRA_LONGITUDE)
        ) {
            // 没缓存也没带点：直接等实时定位（onLocationChanged 会接管镜头）
            return
        }
        val lat = intent.getDoubleExtra(EXTRA_LATITUDE, 0.0)
        val lng = intent.getDoubleExtra(EXTRA_LONGITUDE, 0.0)
        showPrompt()
        mAMap?.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 16f))
    }

    /**
     * 显示底部提示（原来是每处各写一遍 setText + setVisibility）
     */
    private fun showPrompt() {
        mTvPrompt?.setText(R.string.map_loading)
        ViewUtil.setVisibility(mTvPrompt, View.VISIBLE)
    }

    /**
     * 「我的位置」样式。
     *
     * 默认样式会按 `location.accuracy` 画精度圈：网络定位时 accuracy 常常是
     * 几百米甚至几公里，圈会大得盖住半张地图（就是"圈特别大"的来源）。
     * 这里把描边和填充都设成全透明 —— 不画圈，只留定位点本身；
     * 点的颜色换成主题主色，和图标、按钮统一。
     */
    private fun buildMyLocationStyle(): MyLocationStyle {
        val style = MyLocationStyle()
        // 只显示不跟随：跟随逻辑由 activate() + onLocationChanged 自己控制
        style.myLocationType(MyLocationStyle.LOCATION_TYPE_SHOW)
        style.strokeColor(Color.TRANSPARENT)
        style.radiusFillColor(Color.TRANSPARENT)
        style.showMyLocation(true)
        style.myLocationIcon(buildLocationDot())
        return style
    }

    /**
     * 主题色定位点：白圈 + 主色实心，手绘成小位图交给高德（不额外塞 PNG）
     */
    private fun buildLocationDot(): BitmapDescriptor {
        val size = (16 * resources.displayMetrics.density).toInt().coerceAtLeast(24)
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.style = Paint.Style.FILL
        val center = size / 2f
        paint.color = Color.WHITE
        canvas.drawCircle(center, center, center, paint)
        paint.color = ContextCompat.getColor(this, R.color.md_primary)
        canvas.drawCircle(center, center, center * 0.66f, paint)
        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }

    /**
     * 把矢量图标渲染成高德要的位图。
     *
     * SDK 只接受 BitmapDescriptor，原来每个标记都塞一份 PNG（而且只有 hdpi，
     * 在 xxhdpi 上会被放大发糊）。这里统一从矢量渲染，尺寸按 dp 走，任何密度都清晰。
     */
    @Suppress("SameParameterValue")
    private fun themedMarker(resId: Int, sizeDp: Int): BitmapDescriptor {
        val size = (sizeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        ContextCompat.getDrawable(this, resId)?.let { drawable ->
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
        }
        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }

    companion object {
        /**
         * 中心图钉的纵向锚点：`ic_map_pin` 现在把**白色外圈的尖端**画在画布底边（y=40），
         * 所以 1.0 就是「针尖 = 锚点」。
         *
         * 之前图形停在 38、锚点写 0.9/0.95，依赖 SDK 按比例换算 anchor ——
         * 实测它和预期差一截，表现就是「白色箭头没朝向正中心」。
         * 现在把几何直接画到底边，锚点取满，不依赖任何分数换算。
         */
        private const val CENTER_PIN_ANCHOR_Y = 1.0f

        /** 定位超时（高德默认 30s，等满就是"地图加载慢"的观感来源；5s 足够拿一次网络定位） */
        private const val LOCATION_TIME_OUT_MS = 5000L

        /**
         * 地图出图后到「允许填充结果列表」之间的缓冲。
         *
         * 2D 时代这个值是 1500ms，理由是：2D 的 MapView 在**主线程**用 Canvas 画瓦片，
         * 出图后周边瓦片还在解码上传，这段时间填充/滚动列表必掉帧（实测 31.5% jank、50th 73ms）。
         *
         * 换成 3D 的 TextureMapView 后瓦片在 GL 线程渲染，UI 线程不再被占，这个窗口没有存在的必要了；
         * 只留 400ms 纯粹是观感 —— 首帧一出来列表就"啪"地弹出来太突兀。
         */
        private const val TILE_SETTLE_MS = 400L

        /**
         * 地图 {@code onMapLoaded} 迟迟不来（瓦片慢 / 网络差）时的兜底等待。
         * 到点还没出图也强行发起定位，避免"地图慢 → 就永远不定位"。
         */
        private const val LOCATION_START_FALLBACK_MS = 3000L

        /** 拖动地图后延迟多久才发逆地理编码，用于合并连续移动 */
        private const val GEOCODE_DEBOUNCE_MS = 350L

        /** 中心点移动小于这个距离（米）就复用上次的逆地理编码结果，不再发请求 */
        private const val GEOCODE_MIN_MOVE_M = 5f

        /**
         * 逆地理编码的搜索半径（米）。
         * <p>
         * 原来用的 2000 米：高德会把圆内的 POI 全捞回来（几十条），
         * 网络往返、JSON 解析、列表重建全都变重，表现出来就是"拖一下要等一会儿才出地址"。
         * 选点只需要知道「这里是哪儿」，200 米足够，通常返回 3~8 条，列表也滑得动。
         */
        private const val GEOCODE_RADIUS_M = 200f

        /** 入口参数：带进来的目标点 */
        const val EXTRA_LATITUDE = "latitude"
        const val EXTRA_LONGITUDE = "longitude"
    }

    /**
     * 销毁地图与定位客户端，注销监听，避免持有 Activity
     *
     * 顺序有讲究：**先停定位 → 清覆盖物 → 注销检索监听 → 最后销毁 TextureMapView**。
     * `mAMap.clear()` 必须在 `mMapView.onDestroy()` 之前，否则 AMap 内部已释放会抛异常；
     * 而检索监听器是强引用，不注销会让已销毁的 Activity 继续收到回调（并拖住它不被回收）。
     */
    override fun onDestroy() {
        // 取消未执行的逆地理编码 / 定位兜底，避免泄漏 + 请求打到已销毁的页面
        geocodeHandler.removeCallbacks(geocodeRunnable)
        geocodeHandler.removeCallbacks(locationFallbackRunnable)
        geocodeScheduled = false
        locationFallbackScheduled = false

        // 高德建议先销毁定位客户端，再销毁 TextureMapView（顺序反了容易在退出时刷错误日志）
        mAMapLocationClient?.let {
            it.stopLocation()
            it.onDestroy()
        }
        mAMapLocationClient = null

        // 清掉中心标记 / 当前位置标记：不 clear 的话 AMap 在销毁前仍持有覆盖物与 BitmapDescriptor
        mAMap?.clear()
        mAMap = null
        mCurMarker = null
        mLocationMarker = null

        // 注销检索回调（监听器强引用 Activity）
        mGeocodeSearch?.setOnGeocodeSearchListener(null)
        mGeocodeSearch = null
        mPoiSearch?.setOnPoiSearchListener(null)
        mPoiSearch = null

        mMapView?.onDestroy()
        mMapView = null
        super.onDestroy()
    }

    /**
     * 页面不可见时停掉定位，省电
     */
    override fun onPause() {
        super.onPause()
        mMapView?.onPause()
    }

    /**
     * 结果面板内容切换：有结果就显示列表、隐藏提示；没结果反过来。
     *
     * 面板本身**始终占位**（高度固定为屏高的 40%，见 activity_map.xml），
     * 所以这里只换内容、不切面板显隐 —— 地图从来不会被挤一下。
     *
     * 为什么不用 `wrap_content` 让面板自己收：ListView 在 wrap_content 下会把所有行
     * 一次性展开测量，条目一多面板就顶满屏幕，地图被挤成 0 高度直接拖不动。
     * 所以高度必须在布局里定死，内容显隐由这里控制。
     */
    private fun refreshResultsPanel() {
        // 面板本身**始终占位**（固定屏高 40%，地图拿剩下的 60%），高度从第一帧就固定，
        // 结果出现时地图不会被挤一下。变的只是面板里的内容：
        // 有结果 → 列表显示、提示让位；没结果 → 反过来。
        val hasItems = mSearchResultAdapter?.isEmpty == false
        ViewUtil.setVisibility(mTvPrompt, if (hasItems) View.GONE else View.VISIBLE)
    }

    /**
     * 把一份新的 POI 结果提交给列表。
     *
     * 滚动中不直接 `notifyDataSetChanged`：那会让 ListView 丢掉复用视图、
     * 重新测量所有可见行，正在滑动时就是一次肉眼可见的卡顿。
     * 这里先挂起，等 `SCROLL_STATE_IDLE` 再一次性应用（见 onCreate 里的滚动监听）。
     *
     * [onApplied] 在数据真正落到 adapter **之后**才回调 —— 调用方要读
     * `adapter.getItem(0)`（比如把镜头移到第一条）时必须挂在这里，
     * 否则滚动中被延后时会读到上一批数据。
     */
    private fun submitResults(
        beginAddress: String?,
        items: List<PoiItem?>?,
        onApplied: (() -> Unit)? = null
    ) {
        val apply: () -> Unit = {
            mSearchResultAdapter?.beginAddress = beginAddress
            mSearchResultAdapter?.selectedPosition = 0
            mSearchResultAdapter?.items = items
            mSearchResultAdapter?.notifyDataSetChanged()
            refreshResultsPanel()
            onApplied?.invoke()
        }
        val settleLeft = TILE_SETTLE_MS - (SystemClock.uptimeMillis() - mapLoadedAt)
        if (listScrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE || settleLeft > 0) {
            // 要么用户正在滑，要么瓦片还没稳定：先挂起，条件满足后由 flushPendingResults 应用
            pendingResultsUpdate = apply
            if (settleLeft > 0) {
                resultFlushHandler.removeCallbacks(resultFlushRunnable)
                resultFlushHandler.postDelayed(resultFlushRunnable, settleLeft)
            }
        } else {
            apply()
        }
    }

    /**
     * 尝试应用挂起的结果：**滚动停止**且**瓦片过了稳定期**两个条件都满足才执行。
     * 任一条件不满足就先返回，等对应的回调（滚动结束 / 定时器）再来一次。
     */
    private fun flushPendingResults() {
        val apply = pendingResultsUpdate ?: return
        if (listScrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
            return
        }
        if (SystemClock.uptimeMillis() - mapLoadedAt < TILE_SETTLE_MS) {
            return
        }
        pendingResultsUpdate = null
        Log.i(
            TAG,
            "结果列表填充：距地图出图 ${SystemClock.uptimeMillis() - mapLoadedAt}ms，瓦片已稳定"
        )
        apply()
    }

    /**
     * 保存 TextureMapView 状态：不转发的话，转屏/分屏重建后地图会丢相机位置
     * （高德要求与 onCreate(savedInstanceState) 成对使用）
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mMapView?.onSaveInstanceState(outState)
    }

    /**
     * 回到可见时恢复定位
     */
    override fun onResume() {
        super.onResume()
        mMapView?.onResume()
    }

    /**
     * 点选 POI 结果：移动地图到该点并逆地理编码
     */
    override fun onItemClick(parent: AdapterView<*>?, view: View, position: Int, id: Long) {
        if (position != (mSearchResultAdapter?.selectedPosition ?: -1)) {
            val poiItem: PoiItem? = mSearchResultAdapter?.getItem(position)
            // 取不到坐标就直接返回：moveCamera(null) 会在高德内部抛 NPE
            val latLng: LatLng =
                poiItem?.latLonPoint?.let { LatLng(it.latitude, it.longitude) } ?: return
            isItemClickAction = true
            mAMap?.moveCamera(CameraUpdateFactory.newLatLngZoom(latLng, 16f))
            mSearchResultAdapter?.selectedPosition = position
            mSearchResultAdapter?.notifyDataSetChanged()
            refreshResultsPanel()
        }
    }

    /**
     * 定位回调：拿到坐标后移动地图（已指定目标点时不抢镜头）
     */
    override fun activate(onLocationChangedListener: OnLocationChangedListener) {
        mOnLocationChangedListener = onLocationChangedListener
        if (mAMapLocationClient == null) {
            mAMapLocationClient = AMapLocationClient(applicationContext)
            val option = AMapLocationClientOption()
            // 只定位一次即可
            option.isOnceLocation = true
            // 要最近一次结果，避免用上很旧的缓存坐标
            option.isOnceLocationLatest = true
            option.locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
            // 关键：我们只用经纬度（地址由 GeocodeSearch 负责），
            // 关掉逆地理编码能省掉一次网络往返，首点速度快很多
            option.isNeedAddress = false
            // 默认 httpTimeOut 是 30s，等满就是"地图加载慢"的观感来源
            option.httpTimeOut = LOCATION_TIME_OUT_MS
            option.isLocationCacheEnable = true
            mAMapLocationClient?.setLocationListener(MyAMapLocationListener())
            mAMapLocationClient?.setLocationOption(option)
            // 新 client：允许发起一次定位
            locationStarted = false
        }

        // 不在这里直接 startLocation()：
        // 地图第一帧还没渲染完就拉起定位 SDK，会和瓦片请求抢主线程与带宽，
        // 表现就是「进地图页要等一下才看到地图」。出图之后再打（onMapLoaded），
        // 出不来则由 3 秒兜底补上。
        if (isMapLoaded) {
            startLocationInternal()
        } else {
            scheduleLocationFallback()
        }
    }

    /**
     * 真正发起一次定位。
     * <p>
     * 从 {@link #activate} 里拆出来，顺便保证：同一份 client 只打一发；
     * 上一次失败了就放行重试，这样「我的位置」按钮在失败之后仍然可用。
     */
    private fun startLocationInternal() {
        val client = mAMapLocationClient ?: return
        if (locationStarted && !lastLocationFailed) {
            return
        }
        lastLocationFailed = false
        locationStarted = true
        client.startLocation()
    }

    /**
     * 排一个「地图加载超时」兜底定时器，避免地图慢的时候永远不定位
     */
    private fun scheduleLocationFallback() {
        if (locationFallbackScheduled) {
            return
        }
        locationFallbackScheduled = true
        geocodeHandler.postDelayed(locationFallbackRunnable, LOCATION_START_FALLBACK_MS)
    }

    /**
     * 停止定位回调
     */
    override fun deactivate() {
        mOnLocationChangedListener = null
        if (mAMapLocationClient != null) {
            mAMapLocationClient?.stopLocation()
            mAMapLocationClient?.onDestroy()
        }
        mAMapLocationClient = null
        // client 已销毁：重新 activate 时会重建，三个状态跟着复位
        locationStarted = false
        hasLocationFix = false
        lastLocationFailed = false
    }

    /**
     * 返回选择的结果
     */
    private fun returnChooseResult() {
        if (mSearchResultAdapter?.isEmpty != false) {
            // 没有结果
            setResult(RESULT_OK, Intent())
            finish()
            return
        }

        // 返回的结果
        val adapter = mSearchResultAdapter
        val poiItem: PoiItem? = adapter?.getItem(adapter.selectedPosition)
        if (poiItem == null) {
            // 数据异常（列表被清空等）：按「没有结果」处理，避免 NPE
            setResult(RESULT_OK, Intent())
            finish()
            return
        }

        val data = Intent()
        data.putExtra("address", mSearchResultAdapter?.poiItemToString(poiItem))
        data.putExtra(EXTRA_LATITUDE, poiItem.latLonPoint.latitude)
        data.putExtra(EXTRA_LONGITUDE, poiItem.latLonPoint.longitude)
        setResult(RESULT_OK, data)
        finish()
    }

    /**
     * 显示搜索提示框
     */
    private fun showSearchDialog() {
        val preferences: SharedPreferences =
            getSharedPreferences(packageName + "_preferences", MODE_PRIVATE)
        DialogUtil.showSearchDialog(this, preferences.getString("key_word", ""), object :
            DialogUtil.OnSearchListener {
            /**
             * 搜索回调：关键字为空时提示，否则发起 POI 检索
             */
            override fun onSearch(keyWord: String?) {
                if (TextUtils.isEmpty(keyWord)) {
                    ToastUtil.show(R.string.map_toast_empty_keyword)
                    return
                }
                // 开始搜索
                keyWord?.let { doSearchQuery(it) }
                // 保存最后搜索记录
                preferences.edit { putString("key_word", keyWord) }
            }
        })
    }

    /**
     * 创建（只创建一次）固定在地图中心的选点标记。
     * <p>
     * 之前每回调一次 onMapLoaded 就 addMarker 一个新的，旧标记又不移除，
     * 拖几次地图就叠了一堆标记，越拖越卡。
     */
    private fun ensureCenterMarker() {
        if (mLocationMarker != null) {
            return
        }
        mLocationMarker = mAMap?.addMarker(
            MarkerOptions()
                // 锚点落在**针尖**上：ic_map_pin 是 40×40 画布，白圈尖端画在底边 y=40，
                // 所以 1.0 就是「针尖 = 锚点」，不再依赖任何分数换算。
                .anchor(0.5f, CENTER_PIN_ANCHOR_Y)
                // 兜底坐标：3D 的 addMarker 需要 position 非空，随后会被 setPositionByPixels 覆盖
                .position(mAMap?.cameraPosition?.target ?: LatLng(39.908692, 116.397477))
                .icon(centerPinIcon)
        )
        mLocationMarker?.zIndex = 1f
        pinMarkerToScreenCenter()
    }

    /**
     * 把中心图钉**钉死在屏幕中央**（像素坐标系），相机怎么动它都不动。
     *
     * 这里换掉了之前「把 marker.position 绑到相机 target、在 onCameraChangeFinish 里同步」的写法。
     * 那种写法有个必然的观感缺陷：拖地图时 marker 绑的是**旧的地理坐标**，屏幕位置会跟着地图跑，
     * 松手后才「延迟跳回中间」。
     *
     * `Marker.setPositionByPixels` 是屏幕像素定位，不参与投影 —— 拖动、缩放、旋转都不会让它移动，
     * 也就不需要在 `onCameraChange` 里每帧同步（那是纯浪费）。
     * 只需要在地图尺寸变化（键盘、分屏、旋转）时重新钉一次。
     */
    private fun pinMarkerToScreenCenter() {
        val marker = mLocationMarker ?: return
        val view = mMapView ?: return
        if (view.width <= 0 || view.height <= 0) {
            return
        }
        // 钉在 MapView 的**几何中心**，不要做任何「可见中心」补偿。
        // 理由：相机 target 的投影点就在几何中心，而「当前位置」那个圆点（buildLocationDot）
        // 与 POI 高亮用的也是同一个投影点 —— 只有把针尖放在这里，它才会压住圆点的圆心。
        // 之前按 (height - 28dp) / 2 算「可见中心」，针尖反而比圆点高了 30 多 dp。
        marker.setPositionByPixels(view.width / 2, view.height / 2)
    }

    /**
     * 对当前中心点做逆地理编码，结果写到提示栏。
     * <p>
     * 中心点几乎没动（小于 {@link #GEOCODE_MIN_MOVE_M}）就直接复用上次结果，不再发请求——
     * 小幅度拖一下地图没必要重新查一遍地址，也能避免列表无谓刷新造成的卡顿。
     */
    private fun geocodeAddress() {
        val point = mSearchLatLonPoint ?: return
        if (lastGeocodeLat != 0.0 || lastGeocodeLng != 0.0) {
            val results = FloatArray(1)
            Location.distanceBetween(
                lastGeocodeLat, lastGeocodeLng, point.latitude, point.longitude, results
            )
            if (results[0] < GEOCODE_MIN_MOVE_M) {
                return
            }
        }
        lastGeocodeLat = point.latitude
        lastGeocodeLng = point.longitude
        val query = RegeocodeQuery(point, GEOCODE_RADIUS_M, GeocodeSearch.AMAP)
        mGeocodeSearch?.getFromLocationAsyn(query)
    }

    /**
     * 搜索Poi信息
     * @param keyWord
     */
    private fun doSearchQuery(keyWord: String) {
        // pageNum 从 1 开始：老版本 6.5.0 容忍 0，7.x 起会把 0 当非法参数直接回 2000，
        // 表现就是"搜索没反应 / 列表空"
        mQuery = PoiSearch.Query(keyWord, "", "").apply {
            pageSize = 20
            pageNum = 1
        }
        mPoiSearch = PoiSearch(this, mQuery)
        mPoiSearch?.setOnPoiSearchListener(MyOnPoiSearchListener())
        mPoiSearch?.searchPOIAsyn()
        Log.i(TAG, "POI 搜索开始: keyword=$keyWord")
    }

    /**
     * 高德检索错误码 → 文案
     * <p>
     * 1001/1007/1008/1009/1010/1011 key 或签名问题；1003/1004 配额；
     * 2000/2001/2002 参数非法（页号、关键字）；3000/3002/3003 服务端；其余按无结果处理。
     */
    private fun searchErrorText(code: Int): Int = when (code) {
        1001, 1007, 1008, 1009, 1010, 1011 -> R.string.map_toast_search_key_invalid
        1003, 1004 -> R.string.map_toast_search_quota
        2000, 2001, 2002 -> R.string.map_toast_search_bad_param
        3000, 3002, 3003 -> R.string.map_toast_search_service
        else -> R.string.map_toast_no_result
    }

    /**
     * 返回 / 搜索 / 确认 三个按钮的点击分发
     */
    override fun onClick(v: View?) {
//        onOptionsItemSelected
        if (v == null) {
            return
        }
        if (v.id == R.id.tb_left) {
            finish()
        } else if (v.id == R.id.tb_right) {
            returnChooseResult()
        } else if (v.id == R.id.tb_search) {
            showSearchDialog()
        }
    }

    /**
     * 高德定位错误码 → 能指导用户的文案
     * <p>
     * 12 缺少定位（或 WiFi）权限；7 / 6 key 与包名签名不匹配；4 / 20 / 11 网络异常；
     * 其余（2 / 13 / 14 / 15 / 16）都是定位本身失败。
     */
    private fun locationErrorText(code: Int): Int = when (code) {
        12 -> R.string.map_toast_location_no_permission
        6, 7 -> R.string.map_toast_location_key_invalid
        4, 11, 20 -> R.string.map_toast_location_network
        else -> R.string.map_toast_location_failed
    }

    /**
     * 这个错误码是否值得用 Toast 打断用户。
     * <p>
     * 只有「用户必须亲自去处理」的两类才提示：缺定位 / WiFi 权限（12）、
     * Key 与包名签名不匹配（6 / 7）。
     * GPS 信号弱（14）、网络抖动（4 / 11 / 16 / 20）、暂时无卫星（2 / 13 / 15）
     * 都是可恢复的，弹 Toast 只会让用户以为功能坏了 —— 这类降级成提示栏里的引导。
     */
    private fun shouldToastLocationError(code: Int): Boolean =
        code == 12 || code == 6 || code == 7

    /**
     * 坐标是否可用。
     * <p>
     * 高德失败回调里的经纬度是 (0,0)，要挡掉；同时防一手越界值（换坐标系/解析异常时出现过）。
     * 注意不能用「纬度或经度为 0 就算无效」：赤道与本初子午线上的点都是合法坐标。
     */
    private fun isValidFix(latitude: Double, longitude: Double): Boolean {
        return !(latitude == 0.0 && longitude == 0.0) && latitude >= -90.0 && latitude <= 90.0 &&
                longitude >= -180.0 && longitude <= 180.0
    }

    /**
     * 定位回调：拿到坐标后移动地图（已指定目标点时不抢镜头）
     */
    private inner class MyAMapLocationListener : AMapLocationListener {
        /**
         * 定位回调：首次定位把地图移到该点并逆地理编码
         */
        override fun onLocationChanged(aMapLocation: AMapLocation?) {
            if (mOnLocationChangedListener == null || mAMapLocationClient == null || aMapLocation == null) {
                return
            }

            val latitude = aMapLocation.latitude
            val longitude = aMapLocation.longitude
            val hasFix = isValidFix(latitude, longitude)

            if (aMapLocation.errorCode != 0) {
                // 错误码是唯一能区分「没权限 / key 不匹配 / 网络不通」的依据，必须留痕。
                // 但**有坐标就不能当失败**：高德在 GPS 信号弱（14）、只有网络定位、
                // 命中缓存时，会同时给出非 0 的 errorCode 和可用的经纬度。
                Log.w(
                    TAG,
                    "高德定位回调 errorCode=${aMapLocation.errorCode} " +
                            "info=${aMapLocation.errorInfo} lat=$latitude lng=$longitude " +
                            "usable=$hasFix alreadyFixed=$hasLocationFix"
                )
                if (!hasFix && hasLocationFix) {
                    // 之前已经成功定位过：这是多轮定位里落后那轮的失败回调 / 重试超时，
                    // 地图上的位置早就是对的，再弹「定位失败」只会误导用户
                    return
                }
                if (!hasFix) {
                    // 真没拿到坐标。
                    // ① 不再 deactivate()：销毁 client 会让「我的位置」按钮彻底失效，
                    //    表现是「定位失败一次以后再也点不出来」；
                    // ② 只有「用户必须亲自去处理」的错误才用 Toast 打断，其余降级成
                    //    提示栏里的一句引导 —— 否则每次进地图页都弹一次，很烦。
                    lastLocationFailed = true
                    if (shouldToastLocationError(aMapLocation.errorCode)) {
                        ToastUtil.show(locationErrorText(aMapLocation.errorCode))
                    } else if (mSearchResultAdapter?.isEmpty != false) {
                        mTvPrompt?.setText(R.string.map_location_failed_hint)
                        ViewUtil.setVisibility(mTvPrompt, View.VISIBLE)
                    }
                    return
                }
            }

            // 走到这里说明坐标可用，记下「已经成功过」，后续的失败回调一律静默
            hasLocationFix = true

            // 记下最近一次真实定位，供下次进地图直接落点（节流，避免每帧写盘）
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastFixSavedAt > 10_000L) {
                lastFixSavedAt = nowMs
                LocationStore.saveLastFix(
                    this@MapActivity,
                    aMapLocation.latitude,
                    aMapLocation.longitude
                )
            }

            // 当前位置
            val curLatLng = LatLng(aMapLocation.latitude, aMapLocation.longitude)

            // 通知位置信息
            mOnLocationChangedListener?.onLocationChanged(aMapLocation)
            if (mCurMarker == null) {
                // 设置当前位置（图标复用，避免每次定位都解码位图）
                mCurMarker = mAMap?.addMarker(
                    MarkerOptions()
                        .anchor(0.5f, 0.5f)
                        .icon(currentLocationIcon)
                )
            }

            // 移动到指定位置
            mCurMarker?.position = curLatLng

            // 第一帧实时定位到达就接管镜头 —— 哪怕刚才已经用「最后一次定位」落过点：
            // 缓存只是让画面别空着，用户真正要看的是自己现在在哪。
            // 已经手动点过列表条目（isItemClickAction）时不再抢镜头。
            if (!isCameraFollowed && !isItemClickAction) {
                isCameraFollowed = true
                // 用 moveCamera 而不是 animateCamera：动画期间相机每帧都在变，
                // onCameraChange 回调 + 地图重绘要持续 300~500ms，低端机上就是明显一顿。
                // 这一步只是「从默认中心跳到我的位置」，瞬移反而更利落。
                mAMap?.moveCamera(CameraUpdateFactory.newLatLngZoom(curLatLng, 16f))
            }
        }
    }

    /**
     * 相机移动监听：拖动结束后触发防抖的逆地理编码
     */
    private inner class MyOnCameraChangeListener : OnCameraChangeListener {
        /**
         * 相机开始移动：取消还在排队的逆地理编码。
         * 手指一动就把网络请求撤掉，拖动过程中不会有回包去刷新列表（那一下最明显）
         */
        override fun onCameraChange(cameraPosition: CameraPosition) {
            // 这里**不要**再同步中心图钉：图钉绑的是「相机 target」，而 target 的投影点
            // 永远在屏幕正中，所以拖动过程中它的屏幕位置本来就不变；每帧重设一次
            // marker.position 只会让 SDK 白白重排、重绘一次 marker（拖动时肉眼可见的卡）。
            // 真正的同步放在 onCameraChangeFinish 里做一次就够了。
            // 拖动时这个方法每帧都会回调。原来无条件 removeCallbacks（每次都要遍历消息队列），
            // 一小时下来是上万次无谓操作；用标志位挡掉，绝大多数帧直接返回。
            if (geocodeScheduled) {
                geocodeHandler.removeCallbacks(geocodeRunnable)
                geocodeScheduled = false
            }
        }

        /**
         * 相机停止移动：只更新选点坐标 + 触发（防抖的）逆地理编码。
         * 中心标记钉在屏幕上，不需要在这里跟着动
         */
        override fun onCameraChangeFinish(cameraPosition: CameraPosition) {
            // 图钉是像素定位（setPositionByPixels），相机停下来也**不用**再去同步它，
            // 它自始至终钉在屏幕正中。这里只处理选点坐标 + 逆地理编码。
            val target = cameraPosition.target ?: return
            mSearchLatLonPoint = LatLonPoint(target.latitude, target.longitude)
            if (isItemClickAction) {
                // 这是点选 POI 引起的移动：位置由点击结果决定，不用再查一遍地址
                isItemClickAction = false
                return
            }
            // 一次手势可能触发好几次 onCameraChangeFinish。
            // 中心点几乎没动的话连防抖都不用排 —— 提前挡掉能省掉大量 Handler 调度
            // 和随后那次无谓的网络判断。
            if (isSameGeocodeArea(target.latitude, target.longitude)) {
                return
            }
            scheduleGeocode()
        }
    }

    /**
     * 与上一次真正发过请求的中心点是否几乎重合（小于 {@link #GEOCODE_MIN_MOVE_M} 米）
     */
    private fun isSameGeocodeArea(latitude: Double, longitude: Double): Boolean {
        if (lastGeocodeLat == 0.0 && lastGeocodeLng == 0.0) {
            return false
        }
        val results = FloatArray(1)
        Location.distanceBetween(lastGeocodeLat, lastGeocodeLng, latitude, longitude, results)
        return results[0] < GEOCODE_MIN_MOVE_M
    }

    /**
     * 拖动地图的逆地理编码防抖（350ms），避免每帧都发请求
     */
    private fun scheduleGeocode() {
        geocodeHandler.removeCallbacks(geocodeRunnable)
        geocodeScheduled = true
        geocodeHandler.postDelayed(geocodeRunnable, GEOCODE_DEBOUNCE_MS)
    }

    /**
     * 地图加载完成监听
     */
    private inner class MyOnMapLoadedListener : OnMapLoadedListener {
        /**
         * 地图加载完成：出图之后再拉起定位，首帧更快
         */
        override fun onMapLoaded() {
            isMapLoaded = true
            mapLoadedAt = SystemClock.uptimeMillis()
            ensureCenterMarker()
            // 地图已经出来了，这时候再拉定位，不会和瓦片请求抢资源
            startLocationInternal()
        }
    }

    /**
     * 逆地理编码回调
     */
    private inner class MyOnGeocodeSearchListener : OnGeocodeSearchListener {
        /**
         * 逆地理编码回调：把地址写到提示栏，失败给兜底文案
         */
        override fun onRegeocodeSearched(result: RegeocodeResult?, resultCode: Int) {
            if (resultCode != AMapException.CODE_AMAP_SUCCESS) {
                // 只是「查地址」失败，定位本身可能是成功的（地图已经到位）。
                // release 下 Alog 是静默的，这里必须走 Log，否则线上完全看不出原因。
                Log.w(TAG, "逆地理编码失败: code=$resultCode")
                // 列表里已经有结果（用户正在看/准备选的那份）就不要用提示盖掉它
                if (mSearchResultAdapter?.isEmpty != false) {
                    mTvPrompt?.setText(R.string.map_regeo_failed)
                    ViewUtil.setVisibility(mTvPrompt, View.VISIBLE)
                }
                return
            }
            if (result?.regeocodeAddress == null || result.regeocodeAddress.pois == null) {
                Log.w(TAG, "逆地理编码没有结果")
                if (mSearchResultAdapter?.isEmpty != false) {
                    mTvPrompt?.setText(R.string.map_no_result)
                    ViewUtil.setVisibility(mTvPrompt, View.VISIBLE)
                }
                return
            }
            val regeocodeAddress = result.regeocodeAddress

            // 当前位置
            val curPoiItem = PoiItem(
                "regeo", mSearchLatLonPoint, "标记的位置", regeocodeAddress.formatAddress
            )
            val tmpList: MutableList<PoiItem> = ArrayList()
            tmpList.add(curPoiItem)
            tmpList.addAll(regeocodeAddress.pois)
            ViewUtil.setVisibility(mTvPrompt, View.GONE)
            submitResults(
                regeocodeAddress.province + regeocodeAddress.city + regeocodeAddress.district,
                tmpList
            )
        }

        /**
         * 地理编码回调（当前未使用）
         */
        override fun onGeocodeSearched(geocodeResult: GeocodeResult, code: Int) {}
    }

    /**
     * POI 检索回调
     */
    private inner class MyOnPoiSearchListener : OnPoiSearchListener {
        /**
         * POI 检索回调：刷新结果列表，空结果给提示
         */
        override fun onPoiSearched(poiResult: PoiResult?, resultCode: Int) {
            if (resultCode != AMapException.CODE_AMAP_SUCCESS) {
                // 错误码必须留痕并告知用户：旧实现只打 Alog（release 静默）就 return，
                // 表现就是"点了搜索什么都没发生"
                Log.w(TAG, "POI 搜索失败: code=$resultCode")
                val text = searchErrorText(resultCode)
                mTvPrompt?.setText(text)
                ViewUtil.setVisibility(mTvPrompt, View.VISIBLE)
                ToastUtil.show(text)
                return
            }
            // 7.x 起 PoiResult.getQuery() 可能为 null（不再回填），只认 pois
            if (poiResult == null) {
                Log.w(TAG, "POI 搜索没有返回结果对象")
                ToastUtil.show(R.string.map_toast_no_result)
                return
            }

            // 获取搜索的结果
            val poiItems: List<PoiItem?> = poiResult.pois
            Log.i(TAG, "POI 搜索返回: ${poiItems.size} 条")
            if (poiItems.isEmpty()) {
                mTvPrompt?.setText(R.string.map_no_result)
            }
            ViewUtil.setVisibility(
                mTvPrompt,
                if (poiItems.isEmpty()) View.VISIBLE else View.GONE
            )
            submitResults(null, poiItems) {
                if (poiItems.isEmpty()) {
                    return@submitResults
                }
                // 移动到第一个位置。
                // 取不到坐标就不能动：moveCamera(newLatLngZoom(null, …)) 会在高德内部抛 NPE
                // （onItemClick 里已经踩过这个坑并加了同样的判断）
                val poiItem: PoiItem? = mSearchResultAdapter?.getItem(0)
                val latLng: LatLng? =
                    poiItem?.latLonPoint?.let { LatLng(it.latitude, it.longitude) }
                if (latLng != null) {
                    isItemClickAction = true
                    mAMap?.moveCamera(CameraUpdateFactory.newLatLngZoom(latLng, 16f))
                } else {
                    Log.w(TAG, "POI 首位缺少坐标，跳过镜头移动: ${poiItem?.title}")
                }
            }
        }

        /**
         * 单个 POI 详情回调（当前未使用）
         */
        override fun onPoiItemSearched(poiItem: PoiItem, i: Int) {

        }
    }
}
