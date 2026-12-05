package com.joker.fake.location.ui.map.tile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import com.fuck.e.R
import com.joker.fake.location.settings.Appearance
import com.joker.fake.location.ui.map.tile.TileMapView.Companion.loading
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

/**
 * 自绘瓦片地图：拖、缩、点，中间那个图钉就是选中的点。
 *
 * **不依赖高德 SDK、不加载 so、不需要 Key**。瓦片取高德网页版的公开栅格接口
 * （`webrd0x.is.autonavi.com/appmaptile`），坐标系 **GCJ-02** —— 与本应用保存的选点同一套，
 * 画上去不需要任何纠偏。
 *
 * 换瓦片源只改 [TileSource.url] 一处，但 OSM / CARTO / 天地图都是 **WGS-84**，
 * 必须同时补一次坐标转换，否则国内点位整体偏 300~600 m。
 *
 * ==== 四个「看起来能用、实际是 bug」的地方（都已修） ====
 *
 * 1. **拖动不跟手**。曾经在拖动时只累加像素偏移、抬手才折算经纬度，结果拖动过程中
 *    中心点还是旧值，`onCenterChanged` 报出去的是「拖动开始前的坐标」，
 *    标题栏坐标一动不动，松手才跳一下。现在每次移动都同步更新中心点 ——
 *    这里的换算只是几次乘除 + 一个 `ln`/`atan`，一帧一次完全扛得住。
 *
 * 2. **缩放不跟手、还会飘**。曾经靠 `ScaleGestureDetector` 的累积比例去「凑」整级缩放，
 *    要么纹丝不动、要么一下跳好几级，而且缩放中心永远在屏幕正中而不是两指之间。
 *    现在按**连续缩放**处理：内部保留 `continuousZoom: Double`，每帧直接用 `scaleFactor` 乘，
 *    渲染时按 `floor` 取瓦片级、用小数部分做放大比例。两指中心就是缩放锚点。
 *
 * 3. **惯性是假的**。曾经在 `onFling` 里按速度一次性位移一段，没有衰减、没有时长，
 *    观感是「滑一下、地图猛跳一截、立刻停」。现在用 `Scroller` 逐帧推进。
 *
 * 4. **瓦片缓存与请求管理**。按字节算 LRU（按张数算装不下可见区域，会闪）；
 *    加载中集合用无锁 set（`onDraw` 每帧判重，全局锁会卡主线程）；
 *    缺瓦片时先用上一级放大顶替；失败冷却 30 秒。
 *
 * @author Joker
 * @since 2026-12-05
 */
class TileMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /**
     * 中心点 / 缩放变化回调
     */
    fun interface OnCenterChangedListener {
        /**
         * @param lat 中心点纬度（GCJ-02）
         * @param lng 中心点经度（GCJ-02）
         */
        fun onCenterChanged(lat: Double, lng: Double)
    }

    private var centerLat = DEFAULT_LAT
    private var centerLng = DEFAULT_LNG

    /**
     * 连续缩放级别（不是整数）。
     *
     * 内部一律用这个值渲染：瓦片级取 [floor]，小数部分当作放大比例。
     * 对外的 [currentZoom] 才四舍五入成整数 —— 用户问「现在是几级」时给个整数就够了。
     */
    private var continuousZoom = DEFAULT_ZOOM.toDouble()

    /**
     * 底图类型：**跟随主题**，不提供单独开关。
     *
     * 深色界面里弹出一张亮地图很刺眼，所以夜间 / 普通由 `Appearance.isNight` 决定。
     * 主题切换时 AppCompat 会重建 Activity，弹框随之重建，这里重新读一次即可 ——
     * 不需要（也不应该）给用户一个「地图单独设成白天」的选项。
     *
     * 卫星底图已移除：这个控件是用来「认路定点」的，路网比影像有用，
     * 而且卫星瓦片（`style=6`）的数据量和配色在深色主题下都不好处理。
     */
    private var nightMode = Appearance.isNight(context)

    private var listener: OnCenterChangedListener? = null

    private val density = resources.displayMetrics.density

    // ---------- 画笔与几何（全部字段化，避免每帧 new） ----------

    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = EMPTY_TILE_COLOR }
    private val nightPaint = Paint().apply { color = NIGHT_MASK_COLOR }
    private val srcRect = Rect()
    private val dstRect = RectF()

    /**
     * 中心图钉位图。
     *
     * 用的是**和地图页（`MapActivity`）同一个资源** `R.drawable.ic_map_pin` ——
     * 两处地图的选点标记长得一样，用户从地图页换到内嵌弹框不会觉得是两个功能。
     *
     * 早先这里是用 Canvas 手画「圆头 + 两条贝塞尔收拢到针尖」，
     * 问题有三：与地图页的图钉不一致、针尖精度靠 float 堆（描边居中会溢出一半）、
     * 每帧重建 Path。改成矢量渲染成 Bitmap 后这些问题一起消失。
     *
     * 渲染一次缓存起来：`getDrawable().draw()` 每帧都做的话，
     * 相当于 60fps 下持续做矢量光栅化。
     */
    private val markerBitmap: Bitmap by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        renderMarkerBitmap()
    }

    /** 图钉的绘制宽度（px），高度按资源画布（正方形）等比 */
    private val markerSizePx = MARKER_WIDTH_DP * density

    private val markerDstRect = RectF()

    /** 惯性滚动 */
    private val scroller = android.widget.Scroller(context)

    /** 缩放进行中：此时不让 GestureDetector 也去处理移动，否则会和缩放抢着改中心 */
    private var scaling = false

    /**
     * 正在跑的缩放动画（双击 / 按钮）。
     *
     * 做成一个可被替换 / 置空的句柄，是为了让「手指按下」能立刻把它掐掉 ——
     * 动画会和拖动同时改中心，表现为「有时候反向移动」。
     */
    private var zoomAnimator: Runnable? = null

    /**
     * 惯性滚动循环。
     *
     * **位移必须发生在绘制之外**：早先把 `computeScrollOffset()` + `panByPixels`
     * 写在 `onDraw` 里，于是每一帧都是「用旧中心算出 left/top → 再改中心 → 下一帧画」，
     * 画面永远落后中心一拍，惯性期间就表现为持续的来回微跳。
     *
     * 现在由这个 runnable 在动画帧里推进位移，`onDraw` 只按当前中心画。
     */
    private val flingRunner: Runnable = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) {
                return
            }
            val dx = scroller.currX - lastFlingX
            val dy = scroller.currY - lastFlingY
            lastFlingX = scroller.currX
            lastFlingY = scroller.currY
            if (dx != 0 || dy != 0) {
                // currX 与「手指位移」同号（见 onFling 注释），panByPixels 内部统一取负
                panByPixels(dx.toFloat(), dy.toFloat())
            }
            if (!scroller.isFinished) {
                postOnAnimation(this)
            }
        }
    }

    // ---------- 手势 ----------

    private val gestureDetector =
        GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {

            override fun onDown(e: MotionEvent): Boolean {
                // 按下即停：惯性 + 缩放动画都要停。
                // 不停的话，动画每帧仍在改中心，和手指拖动抢写 centerLat/Lng——
                // 这就是「有时候反向移动」的根因。
                scroller.forceFinished(true)
                cancelZoomAnimation()
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                // 缩放期间的滚动由 onTouchEvent 里的「坐标钉死」抑制（distance 恒为 0），
                // 这里不用再判 scaling —— 多一层判断反而会在缩放结束后留下状态残留。
                if (distanceX == 0f && distanceY == 0f) {
                    return false
                }
                wasScrolling = true
                // distanceX/Y 是「手指相对上一帧位移的**负数**」，取负还原成手指方向，
                // 再由 panByPixels 统一换算成中心点移动。
                panByPixels(-distanceX, -distanceY)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                // 单击不挪中心，只回调一次（调用方可能要补一次逆地理编码）
                notifyCenter()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                animateZoomTo(continuousZoom + 1.0, e.x, e.y)
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null || scaling) {
                    return false
                }
                // 用 Scroller 逐帧推：手滑多快就滑多远，末尾自己减速停住。
                //
                // ==== 符号约定（这块改错过三次，写清楚） ====
                //
                // 三条路径最终都要给 panByPixels 一个「手指位移」：
                //   · 拖动   → `-distanceX`（GestureDetector 给的是位移的负数）→ 手指位移 ✔
                //   · 惯性   → Scroller 的 currX 是「内容该走的位移」，与手指位移**同号**
                //             （手指右甩 velocityX>0 → 内容右移 → currX 递增为正）
                // 所以 fling 直接收**原始 velocity**（不取负），currX 就与手指位移同向，
                // 由 panByPixels 内部的负号统一处理。
                //
                // 之前的错误：fling 收了 `-velocity`，惯性阶段整体反向，
                // 表现为「拖动跟手、松手后往反方向跑」。
                lastFlingX = 0
                lastFlingY = 0
                scroller.forceFinished(true)
                scroller.fling(
                    0, 0,
                    velocityX.toInt(), velocityY.toInt(),
                    Int.MIN_VALUE / 2, Int.MAX_VALUE / 2,
                    Int.MIN_VALUE / 2, Int.MAX_VALUE / 2
                )
                // 位移由 flingRunner 在动画帧里推进，不再依赖 onDraw 触发
                postOnAnimation(flingRunner)
                return true
            }
        })

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaling = true
                scroller.forceFinished(true)
                cancelZoomAnimation()
                return true
            }

            /**
             * **缩放本身不在这里做** —— 见 [handleTwoFingerZoom]。
             *
             * 这里只保留 `ScaleGestureDetector` 的手势判定（开始/结束、防误触），
             * 倍率一律不采信：它的 `scaleFactor = (span - spanSlop) / (prevSpan - spanSlop)`
             * 在两指靠拢时分母趋近 0，倍率会剧烈跳动，这正是"缩小先放大一下"的来源。
             *
             * 返回 true 只为让 detector 继续判定手势，不再推进 continuousZoom。
             */
            override fun onScale(detector: ScaleGestureDetector): Boolean = true

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scaling = false
                zoomSpanBase = 0f
                // ==== 松手后**不吸附** ====
                //
                // 曾经这里会把级别对齐到整数级（"瓦片按整级取图，停在 14.37 级会发虚"）。
                // 但吸附意味着松手那一刻画面还会再变一次 —— 用户缩放完，图钉下的地点
                // 又挪了一点，观感就是"缩放不准"。
                //
                // 而"停在 14.37 级发虚"这个理由不成立：`onDraw` 里
                // `tileZoom = floor(zoom)`、`scale = 2^(zoom - tileZoom)`，
                // 本来就是按小数级放大瓦片，14.37 级和 14.0 级的清晰度差别只在
                // 1.28 倍放大 vs 1.0 倍，肉眼看不出。**牺牲准确性去换这点清晰度不值得。**
                //
                // 现在松手即定稿：手指停在哪，级别就是哪。
            }
        }
    )

    init {
        isClickable = true
        isFocusable = true
    }

    // =========================== 对外 API ===========================

    /**
     * 直接设中心点（GCJ-02），不触发回调 —— 调用方自己就知道这是它刚设的
     */
    fun setCenter(lat: Double, lng: Double, zoom: Int = currentZoom()) {
        if (!isValid(lat, lng)) {
            return
        }
        scroller.forceFinished(true)
        centerLat = clampLat(lat)
        centerLng = normalizeLng(lng)
        continuousZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM).toDouble()
        invalidate()
    }

    /**
     * 当前中心点（GCJ-02）
     *
     * @return `[lat, lng]`
     */
    fun currentCenter(): DoubleArray = doubleArrayOf(centerLat, centerLng)

    /**
     * 当前整数缩放级别（连续值四舍五入，用于展示与按钮加减级）
     */
    fun currentZoom(): Int = continuousZoom.roundToInt().coerceIn(MIN_ZOOM, MAX_ZOOM)

    /**
     * 中心点 / 缩放变化回调
     */
    fun setOnCenterChangedListener(listener: OnCenterChangedListener?) {
        this.listener = listener
    }

    /**
     * 底图是否压暗（夜间）。**不给用户单独设置**，跟随 `Appearance.isNight`；
     * 这个方法只供「主题在运行中被切换、但 Activity 没重建」的极端情况兜底。
     */
    fun setNight(night: Boolean) {
        if (nightMode == night) {
            return
        }
        nightMode = night
        invalidate()
    }

    /**
     * 当前是否夜间底图
     */
    fun isNight(): Boolean = nightMode

    /**
     * 加减一级（按钮用）。`delta` 为负即缩小
     */
    fun zoomBy(delta: Int) {
        val target = (currentZoom() + delta).toDouble()
            .coerceIn(MIN_ZOOM.toDouble(), MAX_ZOOM.toDouble())
        // 按钮缩放围绕屏幕中心：用户没有指定锚点，中心是最符合直觉的位置
        animateZoomTo(target, width / 2f, height / 2f)
    }

    // =========================== 经纬度 ↔ 像素 ===========================

    /**
     * 屏幕像素位移 → 改中心点。
     *
     * 方向必须对：手指往右拖（dx > 0）时，地图内容跟着往右走，
     * 也就是「露出来的是西边」——中心点要往**西**移，经度**变小**。
     * ==== 方向推导（这块写反过两次，先把公式钉死） ====
     *
     * 传入的 dx / dy 是**手指位移**（向右、向下为正）。
     *
     * 手指向右拖 → 地图内容向右走 → 露出西边 → 中心点往**西**移 → 经度**变小**：
     *   中心 X = lngToX(center) - dx   ✔（现用）
     *   手指向左拖（dx < 0）→ 减去负数 → X 变大 → 经度变大 → 往东，一致。
     *
     * 手指向下拖 → 地图内容向下走 → 露出北边 → 中心点往**北**移 → 纬度**变大**：
     *   纬度由世界像素 Y 反算，而 Y 与纬度**反向**（纬度越大 Y 越小）；
     *   「往北」= Y 变小 → 中心 Y = latToY(center) - dy   ✔（现用）
     *   手指向上拖（dy < 0）→ 减去负数 → Y 变大 → 纬度变小 → 往南，一致。
     *
     * 所以两个都是减号。之前上下拖动反过来，就是因为纬度那行一度写成了 `+ dy`。
     */
    private fun panByPixels(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) {
            return
        }
        val z = continuousZoom
        // 经度：X 轴与经度同向
        centerLng = normalizeLng(xToLng(lngToX(centerLng, z) - dx, z))
        // 纬度：Y 轴与纬度反向，所以同样是减去手指的屏幕位移
        centerLat = clampLat(yToLat(latToY(centerLat, z) - dy, z))
        postInvalidateOnAnimation()
        notifyCenter()
    }

    /**
     * 以**给定的锚点经纬度**缩放到目标级别。
     *
     * 不再「先算锚点经纬度、再反算中心」—— 那样每次缩放都要做两轮墨卡托换算，
     * 浮点误差会一帧帧累积，几百次缩放之后中心就跑偏了（实测拖几下之后图钉下的地址变了）。
     *
     * 现在的做法：锚点经纬度由调用方持有（缩放开始时算一次），
     * 每帧只做「让锚点回到它该在的屏幕位置」这一件事，误差不累积。
     *
     * @param anchorLat 锚点纬度（GCJ-02），缩放全程不变
     * @param anchorLng 锚点经度（GCJ-02），缩放全程不变
     * @param focusX 锚点在屏幕上的 X
     * @param focusY 锚点在屏幕上的 Y
     */
    private fun zoomToWithAnchor(
        targetContinuous: Double,
        anchorLat: Double,
        anchorLng: Double,
        focusX: Float,
        focusY: Float
    ) {
        val clamped = targetContinuous.coerceIn(MIN_ZOOM.toDouble(), MAX_ZOOM.toDouble())
        if (abs(clamped - continuousZoom) < 1e-6) {
            return
        }
        val w = width / 2.0
        val h = height / 2.0
        val offsetX = focusX - w
        val offsetY = focusY - h

        continuousZoom = clamped

        // ==== 锚点就是屏幕中心时，中心点原样不动 ====
        //
        // 屏幕中心缩放是最常见的路径（双击 / 按钮 / 双指松手）。
        // 如果照公式再走一遍 `lngToX → xToLng` 的往返，每帧都会引入一点浮点误差，
        // 180ms 的动画下来中心会漂几个像素 —— 观感就是"地图轻微乱晃"。
        // 这里直接短路：锚点即中心，那中心就没有理由变。
        if (offsetX == 0.0 && offsetY == 0.0) {
            postInvalidateOnAnimation()
            notifyCenter()
            return
        }

        // 让锚点落回 (focusX, focusY)：X 与经度同向、Y 与纬度反向
        val newCenterX = lngToX(anchorLng, continuousZoom) - offsetX
        val newCenterY = latToY(anchorLat, continuousZoom) + offsetY
        centerLat = clampLat(yToLat(newCenterY, continuousZoom))
        centerLng = normalizeLng(xToLng(newCenterX, continuousZoom))
        postInvalidateOnAnimation()
        notifyCenter()
    }

    /**
     * 按连续级差缩放，**锚点永远是屏幕中心**。
     *
     * 这是实时缩放最省事也最不容易出错的形态：
     *
     * 屏幕中心对应的经纬度 == 当前 centerLat/centerLng（定义如此），
     * 所以围绕中心缩放时**中心点根本不需要动** —— 只要改 `continuousZoom`，
     * `onDraw` 自然会把同一经纬度画在屏幕正中。不做任何 `lngToX → xToLng` 往返，
     * 也就没有浮点误差累积（早先"缩放后地图轻微乱晃"就是往返误差）。
     *
     * @param deltaLevels 级差，正数放大、负数缩小（可以带小数）
     */
    private fun zoomByContinuous(deltaLevels: Double) {
        val target = (continuousZoom + deltaLevels)
            .coerceIn(MIN_ZOOM.toDouble(), MAX_ZOOM.toDouble())
        if (target == continuousZoom) {
            return
        }
        continuousZoom = target
        postInvalidateOnAnimation()
        notifyCenter()
    }

    /**
     * 取屏幕某点对应的经纬度（GCJ-02）
     */
    private fun latLngAt(viewX: Float, viewY: Float): DoubleArray {
        val w = width / 2.0
        val h = height / 2.0
        val offsetX = viewX - w
        val offsetY = viewY - h
        val lng = xToLng(lngToX(centerLng, continuousZoom) + offsetX, continuousZoom)
        val lat = yToLat(latToY(centerLat, continuousZoom) - offsetY, continuousZoom)
        return doubleArrayOf(clampLat(lat), normalizeLng(lng))
    }

    /**
     * 双击 / 按钮的平滑缩放。
     *
     * **一个动画器变量管住它，并且允许被手势打断**：
     * 上一版没有句柄，双击/按钮起的缩放动画会一直跑到 180 ms 之后，
     * 用户这时按下手指拖动，动画每帧仍在 `zoomTo` 改中心 —— 两套逻辑抢着写 `centerLat/Lng`，
     * 表现就是「有时候一下反向移动」。现在按下手指就 `cancelZoomAnimation()`。
     */
    private fun animateZoomTo(target: Double, focusX: Float, focusY: Float) {
        val from = continuousZoom
        val to = target.coerceIn(MIN_ZOOM.toDouble(), MAX_ZOOM.toDouble())
        if (abs(to - from) < 1e-3) {
            return
        }
        cancelZoomAnimation()
        // 锚点经纬度在整个动画期间固定（focusX/Y 也可能随时变，这里钉死一份）
        val anchor = latLngAt(focusX, focusY)
        val startAt = System.currentTimeMillis()
        val runner = object : Runnable {
            override fun run() {
                if (zoomAnimator !== this) {
                    // 已被取消或被新的动画顶掉：**立刻退出**，不再写 centerLat/Lng。
                    // 之前少了这一步的严格性 —— 被顶掉的那一帧仍可能跑进来改一次中心，
                    // 表现为缩放末尾"顿一下"。
                    return
                }
                val t = ((System.currentTimeMillis() - startAt) / ZOOM_ANIM_MS).coerceIn(0.0, 1.0)
                // ease-out：起步快、收尾轻
                val eased = 1.0 - (1.0 - t) * (1.0 - t)
                zoomToWithAnchor(from + (to - from) * eased, anchor[0], anchor[1], focusX, focusY)
                if (t < 1.0) {
                    postOnAnimation(this)
                } else {
                    zoomAnimator = null
                }
            }
        }
        zoomAnimator = runner
        postOnAnimation(runner)
    }

    /**
     * 停掉正在跑的缩放动画（手指按下 / 开始新的缩放时调用）
     */
    private fun cancelZoomAnimation() {
        zoomAnimator = null
    }

    private fun notifyCenter() {
        listener?.onCenterChanged(centerLat, centerLng)
    }

    // =========================== 绘制 ===========================

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            return
        }

        // 惯性**不在这里**推进：见 [flingRunner]。
        // 曾经把 scroller.computeScrollOffset() + panByPixels 写在 onDraw 里，
        // 结果是「先算出 left/top（用的是旧中心）→ 再改中心 → 等下一帧」，
        // 每一帧的画面都比中心慢一拍，惯性期间就是持续的来回微跳（抖动）。
        // 现在位移只发生在 flingRunner 里，onDraw 只负责「按当前中心画」。

        canvas.drawColor(EMPTY_TILE_COLOR)

        val zoom = continuousZoom
        // 瓦片级取整（向下），小数部分作为放大比例；19 / 20 级没有新瓦片，18 级就是天花板
        val tileZoom = floor(zoom).toInt().coerceAtMost(TILE_MAX_ZOOM).coerceAtLeast(MIN_ZOOM)
        val scale = 2.0.pow(zoom - tileZoom)

        // 视图左上角在**该瓦片级**的世界坐标（浮点，不取整）。
        // 注意不能用 lngToX(centerLng, zoom) 再除回去：那等于把小数级别的世界像素
        // 硬压到整级网格上，边缘会差半张瓦片。
        val centerX = lngToX(centerLng, tileZoom.toDouble())
        val centerY = latToY(centerLat, tileZoom.toDouble())
        val left = centerX - w / 2.0 / scale
        val top = centerY - h / 2.0 / scale

        val tx0 = floor(left / TILE_SIZE).toInt()
        val tx1 = floor((left + w / scale) / TILE_SIZE).toInt()
        val ty0 = floor(top / TILE_SIZE).toInt()
        val ty1 = floor((top + h / scale) / TILE_SIZE).toInt()
        val maxIndex = (1 shl tileZoom) - 1

        // ==== 抖动就是因为这里每帧 roundToInt ====
        //
        // 早先是 `sx = ((tx*256 - left) * scale).roundToInt()`：left 是浮点、每帧都在变，
        // round 会把亚像素位移量化掉 —— 手指移 0.4px 时 sx 不变、移 0.6px 时跳 1px，
        // 观感是「卡一下再跳」；而且每张瓦片各自取整，相邻两张会错开 1px，接缝处闪。
        //
        // 正确做法：**用 Canvas 的平移矩阵承载亚像素**，瓦片自己按整格画。
        //   · 平移量 = -left * scale（含小数），画布统一偏移；
        //   · 每张瓦片的落点 = (tx*256 - floor(left/256)*256) * scale，只算相对量，
        //     再交给矩形取整 —— 因为平移已经在矩阵里，这里的取整只影响"这张图放在哪一格"，
        //     不会影响整层地图的亚像素位置。
        val baseTx = tx0
        canvas.withTranslation(
            -(left - baseTx * TILE_SIZE).toFloat() * scale.toFloat(),
            -(top - ty0 * TILE_SIZE).toFloat() * scale.toFloat()
        ) {

            for (tx in tx0..tx1) {
                for (ty in ty0..ty1) {
                    // 相对基准格的整数像素落点：left 的小数部分已经由 canvas.translate 处理，
                    // 这里不会被量化
                    val sx = ((tx - baseTx) * TILE_SIZE * scale).roundToInt()
                    val sy = ((ty - ty0) * TILE_SIZE * scale).roundToInt()
                    val side = (TILE_SIZE * scale).roundToInt()
                    dstRect.set(
                        sx.toFloat(),
                        sy.toFloat(),
                        (sx + side).toFloat(),
                        (sy + side).toFloat()
                    )
                    if (tx < 0 || ty < 0 || tx > maxIndex || ty > maxIndex) {
                        canvas.drawRect(dstRect, emptyPaint)
                        continue
                    }
                    val bitmap = tileCache.get(tileKey(tileZoom, tx, ty))
                    if (bitmap != null) {
                        canvas.drawBitmap(bitmap, null, dstRect, tilePaint)
                    } else {
                        if (!drawParentTile(canvas, tileZoom, tx, ty, sx, sy, side)) {
                            canvas.drawRect(dstRect, emptyPaint)
                        }
                        requestTile(tileZoom, tx, ty)
                    }
                }
            }
        }
        // withTranslation 的收尾在 lambda 内完成，这里不需要 restore

        // 夜间：栅格接口没有真正的夜间瓦片（高德 App 的夜间是引擎渲染的），只能整层压暗。
        // 是否压暗跟随主题（见 [nightMode]），不做单独开关。
        if (nightMode) {
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), nightPaint)
        }

        drawCenterMarker(canvas, w, h)
    }

    /**
     * 中心图钉：直接画 `R.drawable.ic_map_pin`，**和地图页用同一个资源**。
     *
     * ==== 为什么不再手画 ====
     *
     * 早先是用 Canvas 拼「圆头 + 两条贝塞尔收拢到针尖」，为了对齐中心点绕了很多弯：
     * 描边居中会让白边在针尖处多出半个线宽、只能用「整体上移 ringHalf」来补；
     * 针尖用单点 + round join 会转出圆角，改成 0.6dp 窄底边；每帧还要重建 Path。
     *
     * 换成矢量位图后这些问题一起消失，而且**标记样式与地图页一致** ——
     * 用户从「打开地图页」换到「内嵌弹框」，选点标记长得一样，不会以为换了功能。
     *
     * ==== 针尖对齐 ====
     *
     * `ic_map_pin` 是 40×40 画布、针尖画在**底边**（y=40），所以：
     * 目标矩形底边压在 `h/2`，针尖就正好落在屏幕中心。
     * 这也正是地图页 `anchor(0.5, 1.0)` 的等价做法。
     */
    private fun drawCenterMarker(canvas: Canvas, w: Int, h: Int) {
        val bitmap = markerBitmap
        if (bitmap.isRecycled) {
            return
        }
        val half = markerSizePx / 2f
        val cx = w / 2f
        // 底边压在屏幕中心 → 针尖对准选中的点
        val bottom = h / 2f
        markerDstRect.set(cx - half, bottom - markerSizePx, cx + half, bottom)
        canvas.drawBitmap(bitmap, null, markerDstRect, tilePaint)
    }

    /**
     * 把 `ic_map_pin` 矢量渲染成位图（只做一次）。
     *
     * 用 `getDrawable` 而不是 `BitmapDescriptorFactory`：后者是高德 SDK 的东西，
     * 这个控件刻意不依赖它。`drawable.setBounds + draw(canvas)` 是标准做法。
     */
    private fun renderMarkerBitmap(): Bitmap {
        val size = markerSizePx.toInt().coerceAtLeast(1)
        // 用 KTX 的 createBitmap：与 MapActivity 里渲染 Marker 的写法一致
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_map_pin)
        if (drawable != null) {
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
        }
        return bitmap
    }

    // =========================== 触摸 ===========================

    private var lastFlingX = 0
    private var lastFlingY = 0

    /** 本次手势里是否发生过拖动（决定抬手时要不要补 performClick） */
    private var wasScrolling = false

    /** 双指中点基准（NaN 表示还没建立基准） */
    private var lastTwoFingerX = Float.NaN
    private var lastTwoFingerY = Float.NaN

    /**
     * 把双指平移基准对齐到指定的屏幕点。
     *
     * @param x 基准点 X；NaN 表示清空、等下一帧重建
     * @param y 基准点 Y；NaN 表示清空、等下一帧重建
     */
    private fun setTwoFingerBaseline(x: Float, y: Float) {
        lastTwoFingerX = x
        lastTwoFingerY = y
    }

    /** 最近一次触摸事件里两指的中点（没有两指时为 null） */
    private var currentPointerMid: FloatArray? = null

    /** 上一帧两指间距，用于区分「捏合」与「两指同向推」 */
    private var spanAtLastFrame = 0f

    /** 缩放用的间距基准：本帧间距 / 这个基准 = 本帧缩放比 */
    private var zoomSpanBase = 0f

    /** 低于这个间距不缩放（像素）：两指贴太近时测量噪声会盖过真实变化 */
    private val minZoomSpanPx = MIN_ZOOM_SPAN_DP * density

    private fun currentTwoFingerMid(): FloatArray? = currentPointerMid

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 抢触摸，避免被外层容器拦截
        parent?.requestDisallowInterceptTouchEvent(true)

        // ==== 顺序很重要：先喂 scaleDetector，再处理双指平移 ====
        //
        // `onScaleBegin` 会把 `scaling` 置 true；如果先跑 handleTwoFingerPan，
        // 缩放开始的那一帧 `scaling` 还是旧值 false，平移会执行一次，
        // 于是"刚捏合就轻微跳一下"。先喂 detector，`scaling` 当帧就是新值。
        scaleDetector.onTouchEvent(event)

        if (event.pointerCount >= 2) {
            currentPointerMid = floatArrayOf(pointerMidX(event), pointerMidY(event))
            handleTwoFingerPan(event)
            // 缩放也在这一份 MotionEvent 上算 —— 与平移同源、同帧，
            // 不会出现"detector 认为的间距"和"我们算的中点"来自不同帧的错配。
            handleTwoFingerZoom(event)
        } else {
            currentPointerMid = null
            zoomSpanBase = 0f
            if (event.actionMasked == MotionEvent.ACTION_POINTER_UP ||
                event.actionMasked == MotionEvent.ACTION_UP
            ) {
                // 手指数变化：重置中点基准，避免下一帧算出一个巨大的跳跃量
                setTwoFingerBaseline(Float.NaN, Float.NaN)
            }
        }

        // GestureDetector **始终**喂事件（包括缩放期间）：
        // 早先是 `if (!scaleDetector.isInProgress)` 才喂，导致双指手势结束后
        // GestureDetector 的状态机还停在 ACTION_DOWN，恢复单指的第一帧被当成
        // 「从按下点拖到现在」，地图直接跳一大截。
        // 单指平移由 onScroll 处理；缩放期间 onScroll 会被 scaling 挡掉，
        // 所以两条路径不会同时生效。
        if (scaleDetector.isInProgress) {
            // 缩放期间不让 GestureDetector 处理移动，但要让它的状态机跟上
            feedGestureDetector(event, suppressScroll = true)
        } else {
            feedGestureDetector(event, suppressScroll = false)
        }

        if (event.actionMasked == MotionEvent.ACTION_UP && !wasScrolling) {
            // 单击已经被 GestureDetector 的 onSingleTapUp 处理过了；这里补一次 performClick
            // 是为了通过无障碍检查（TalkBack 的「点击」动作走 performClick 而不是触摸事件）。
            performClick()
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            lastFlingX = 0
            lastFlingY = 0
            wasScrolling = false
            scroller.forceFinished(true)
        }
        return true
    }

    /**
     * 把事件喂给 GestureDetector；缩放期间用「改写坐标」的方式抑制滚动。
     *
     * 不能直接不喂 —— 那样它的状态机会和真实手势脱节（见 onTouchEvent 注释）。
     * 这里把事件的坐标钉成上一点，`onScroll` 算出来的位移恒为 0，等于"喂了但不平移"。
     */
    private fun feedGestureDetector(event: MotionEvent, suppressScroll: Boolean) {
        if (!suppressScroll) {
            gestureDetector.onTouchEvent(event)
            return
        }
        val pinned = MotionEvent.obtain(event)
        try {
            // 所有指针都挪到同一个点上：GestureDetector 内部算出的 distance 会是 0
            val x = event.getX(0)
            val y = event.getY(0)
            repeat(pinned.pointerCount) {
                pinned.setLocation(x, y)
            }
            gestureDetector.onTouchEvent(pinned)
        } finally {
            pinned.recycle()
        }
    }

    /**
     * 双指缩放：**在同帧的 MotionEvent 上算间距比**，不依赖 `ScaleGestureDetector`。
     *
     * ==== 为什么不信 detector.scaleFactor ====
     *
     * 它是 `(span - spanSlop) / (prevSpan - spanSlop)`。两指靠拢（缩小）时分母趋近 0，
     * 倍率会剧烈跳动 —— 这就是"缩小先放大一下"的来源，框架内部算的，改不了。
     *
     * ==== 基准只在这里维护，不和平移共用 ====
     *
     * [zoomSpanBase] 只有这个函数读写。早先平移分支里顺手把它清成 0，
     * 于是下一帧 `span / 0` 或 `span / 上一帧的旧值` 都会得到错误倍率 ——
     * 表现是"有时候准有时候不准"，取决于那一帧平移分支有没有跑。
     *
     * @param event 当前帧的触摸事件（已确认 pointerCount >= 2）
     */
    private fun handleTwoFingerZoom(event: MotionEvent) {
        val span = pointerSpanRaw(event)
        if (span <= 0f) {
            // 不足两根手指：清基准，等下一次两指落下重建
            zoomSpanBase = 0f
            return
        }
        if (event.actionMasked != MotionEvent.ACTION_MOVE) {
            // 手指刚落下 / 抬起的那一帧只建立基准，不缩放
            zoomSpanBase = span
            return
        }
        // 间距过小 / 基准缺失：只更新基准，不缩放
        if (span <= minZoomSpanPx || zoomSpanBase <= minZoomSpanPx) {
            zoomSpanBase = span
            return
        }
        val ratio = span / zoomSpanBase
        zoomSpanBase = span

        // 单帧比值限幅 [0.8, 1.25]：丢帧或手抖时不会一下跳好几级
        val clamped = ratio.coerceIn(0.8f, 1.25f)
        val step = log2(clamped) * ZOOM_GAIN
        if (abs(step) < 1e-6) {
            return
        }
        zoomByContinuous(step)
    }

    /**
     * 原始两指间距（像素），直接取前两个活跃指针的欧氏距离。
     *
     * 不用 `detector.currentSpan`：那是 N 个指针两两距离的平均，
     * 3 指操作时会混入无关距离；直接取两指更符合"捏合"的语义。
     *
     * **`ACTION_POINTER_UP` 时不排除抬起的那根**：那一帧 `pointerCount` 仍是 2，
     * 但把正在抬起的指针剔掉就只剩 1 个 → 返回 0 → 基准被写成 0 → 下一帧算出
     * `span/0` 的暴走倍率。缩放用"抬起前最后两指的真实间距"，比排除更安全。
     */
    private fun pointerSpanRaw(event: MotionEvent): Float {
        val count = event.pointerCount
        if (count < 2) {
            return 0f
        }
        // 固定取 index 0 和 1：ACTION_POINTER_UP 时这两根都还在事件里
        val dx = event.getX(1) - event.getX(0)
        val dy = event.getY(1) - event.getY(0)
        return hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    /**
     * 双指整体平移：跟踪两指中点的位移。
     *
     * 用 `MotionEvent` 自己求平均，而不是 `ScaleGestureDetector.focusX/Y`：
     * 后者在缩放开始/结束时会跳变，拿它当中点会让地图一顿。
     *
     * ==== 怎么区分「捏合」和「两指同向推」====
     *
     * 两者都会让中点移动，但捏合时**两指间距在变**，同向推时间距不变。
     * 所以用「本帧间距变化」占「中点位移」的比例来判定：
     * · 间距变化占比大 → 是捏合，交点位移**不作为平移**（否则会抵消缩放，
     *   表现就是「只能放大、不能缩小」）；
     * · 间距几乎不变 → 是同向推，执行平移。
     *
     * 阈值取 0.5：位移里超过一半来自"张开/靠拢"就判为捏合。
     */
    private fun handleTwoFingerPan(event: MotionEvent) {
        if (event.pointerCount < 2) {
            return
        }
        if (event.actionMasked != MotionEvent.ACTION_MOVE) {
            // 建立/刷新基准，不产生位移
            setTwoFingerBaseline(pointerMidX(event), pointerMidY(event))
            spanAtLastFrame = pointerSpanRaw(event)
            return
        }
        val cx = pointerMidX(event)
        val cy = pointerMidY(event)
        val span = pointerSpanRaw(event)
        if (lastTwoFingerX.isNaN()) {
            setTwoFingerBaseline(cx, cy)
            spanAtLastFrame = span
            return
        }
        val dx = cx - lastTwoFingerX
        val dy = cy - lastTwoFingerY
        val midMove = hypot(dx.toDouble(), dy.toDouble())
        val spanChange = abs((span - spanAtLastFrame).toDouble())
        setTwoFingerBaseline(cx, cy)
        spanAtLastFrame = span

        if (midMove == 0.0) {
            return
        }
        // 位移主要来自张开/靠拢 → 是捏合，不平移（否则会抵消缩放的观感）
        if (spanChange / midMove > PINCH_SPAN_RATIO) {
            return
        }
        panByPixels(dx, dy)
    }

    /**
     * 当前活跃的两个指针的中点 X。
     *
     * `ACTION_POINTER_UP` 时 `actionIndex` 指向正在抬起的那根，要跳过它取剩下两根；
     * 其余情况取前两个即可。
     */
    private fun pointerMidX(event: MotionEvent): Float {
        val indices = activePointerIndices(event)
        if (indices.isEmpty()) {
            return event.getX(0)
        }
        return (indices.sumOf { event.getX(it).toDouble() } / indices.size).toFloat()
    }

    /** 当前活跃的两个指针的中点 Y */
    private fun pointerMidY(event: MotionEvent): Float {
        val indices = activePointerIndices(event)
        if (indices.isEmpty()) {
            return event.getY(0)
        }
        return (indices.sumOf { event.getY(it).toDouble() } / indices.size).toFloat()
    }

    /**
     * 取最多两个「仍然按着」的指针索引
     */
    private fun activePointerIndices(event: MotionEvent): List<Int> {
        val lifting = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            event.actionIndex
        } else {
            -1
        }
        val result = ArrayList<Int>(2)
        for (i in 0 until event.pointerCount) {
            if (i == lifting) {
                continue
            }
            result.add(i)
            if (result.size == 2) {
                break
            }
        }
        return result
    }

    override fun performClick(): Boolean {
        super.performClick()
        // 真正的响应在 GestureDetector.onSingleTapUp 里，这里只满足无障碍语义
        return true
    }

    // =========================== 瓦片 ===========================

    /**
     * 缺瓦片时用上一级（最多上两级）已缓存的瓦片放大顶替
     *
     * @param side 当前级别下瓦片的边长（像素）
     * @return true 表示画上了
     */
    private fun drawParentTile(
        canvas: Canvas,
        z: Int,
        tx: Int,
        ty: Int,
        sx: Int,
        sy: Int,
        side: Int
    ): Boolean {
        for (dz in 1..2) {
            val pz = z - dz
            if (pz < MIN_ZOOM) {
                return false
            }
            val parent = tileCache.get(tileKey(pz, tx shr dz, ty shr dz)) ?: continue
            val sub = 1 shl dz
            val srcSize = TILE_SIZE / sub
            val col = tx and (sub - 1)
            val row = ty and (sub - 1)
            srcRect.set(col * srcSize, row * srcSize, (col + 1) * srcSize, (row + 1) * srcSize)
            dstRect.set(sx.toFloat(), sy.toFloat(), (sx + side).toFloat(), (sy + side).toFloat())
            canvas.drawBitmap(parent, srcRect, dstRect, tilePaint)
            return true
        }
        return false
    }

    /**
     * 请求一张瓦片，同一张的重复请求会被 [loading] 去重
     */
    private fun requestTile(z: Int, x: Int, y: Int) {
        val key = tileKey(z, x, y)
        if (tileCache.get(key) != null) {
            return
        }
        val failed = failedAt[key]
        if (failed != null && System.currentTimeMillis() - failed < FAILED_COOLDOWN_MS) {
            return
        }
        if (!loading.add(key)) {
            return
        }
        tilePool.execute {
            // 底图只有路网一种（夜间靠压暗层实现，不需要另取瓦片），
            // 所以下载函数不再需要 type 参数
            val bitmap = downloadTile(z, x, y)
            loading.remove(key)
            if (bitmap != null) {
                failedAt.remove(key)
                tileCache.put(key, bitmap)
                // OnAnimation 版本：多张瓦片同时回来时合并成一帧重绘，不会一张一张闪
                mainHandler.post { postInvalidateOnAnimation() }
            } else {
                failedAt[key] = System.currentTimeMillis()
            }
        }
    }

    companion object {

        /**
         * 瓦片源 —— 整个控件里唯一和高德有关的地方。
         *
         * 换成 OSM / CARTO / 天地图只改这里，**但必须补 GCJ-02 ↔ WGS-84 转换**：
         * 那一套是 WGS-84，本应用存的是 GCJ-02，不转会整体偏 300~600 m。
         */
        object TileSource {

            /** 路网样式（`style=8`）。卫星 `style=6` 已不使用 */
            private const val STYLE_ROAD = 8

            /**
             * 拼一张瓦片的地址
             */
            fun url(z: Int, x: Int, y: Int): String {
                // webrd01~04 轮询，把请求摊到 4 个子域
                val host = "webrd0" + (1 + abs((x + y) % 4))
                return "https://$host.is.autonavi.com/appmaptile" +
                        "?lang=zh_cn&size=1&scale=1&style=$STYLE_ROAD&x=$x&y=$y&z=$z"
            }
        }

        private const val TILE_SIZE = 256
        private const val MIN_ZOOM = 4
        private const val MAX_ZOOM = 20

        /** 瓦片源最高只到 18 级，19 / 20 靠放大 18 级实现 */
        private const val TILE_MAX_ZOOM = 18

        private const val DEFAULT_ZOOM = 16
        private const val DEFAULT_LAT = 39.908722
        private const val DEFAULT_LNG = 116.397499

        /** 双击 / 按钮的平滑缩放时长（ms） */
        private const val ZOOM_ANIM_MS = 180.0

        private const val EMPTY_TILE_COLOR = 0xFFE9E9E9.toInt()
        private const val NIGHT_MASK_COLOR = 0xA6141A18.toInt()

        /**
         * 中心图钉的绘制宽度（dp）。
         *
         * `ic_map_pin` 是 40×40 画布，地图页上按 40dp 渲染；
         * 这里缩到 32dp 是因为弹框的地图区比整屏小，40dp 的图钉占比过重、盖住两条街。
         * 高度按正方形画布等比，针尖在底边。
         */
        private const val MARKER_WIDTH_DP = 32f

        private const val FAILED_COOLDOWN_MS = 30_000L

        /** 下载线程池：4 个够用，再多只是互相抢带宽 */
        private val tilePool: ExecutorService = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "tile-loader").apply { isDaemon = true }
        }

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * 正在下载的瓦片 key。
         *
         * 用 [Collections.newSetFromMap] 包 [ConcurrentHashMap]：`onDraw` 每帧对每张缺失瓦片判重，
         * 全局锁会卡主线程。
         */
        private val loading: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())

        /** 下载失败的瓦片冷却，免得拖动时疯狂重试 */
        private val failedAt = ConcurrentHashMap<String, Long>()

        /**
         * 瓦片缓存：按**字节**计，上限为堆的 1/8、封顶 32 MB。
         *
         * 按张数算会装不下可见区域，导致「刚画完就被挤出去 → 下一帧重新下载」的死循环（地图一直闪）。
         */
        private val tileCache: LruCache<String, Bitmap> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            val budget = min(Runtime.getRuntime().maxMemory() / 8L, 32L * 1024L * 1024L).toInt()
            object : LruCache<String, Bitmap>(budget) {
                override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
            }
        }

        private fun tileKey(z: Int, x: Int, y: Int): String = "$z/$x/$y"

        /** `log2` 的等价式（`scaleFactor` 是比值，转成「级差」要取 2 的对数） */
        private fun log2(v: Float): Double = ln(v.toDouble()) / ln(2.0)

        /**
         * 判定「中点位移里有多少来自两指的张开/靠拢」的阈值。
         *
         * 两指同向推：间距不变、中点走 → 比值 ≈ 0，执行平移；
         * 两指捏合：间距大幅变化、中点也会漂 → 比值大，不平移。
         * 取 0.5（一半以上来自缩放就不平移）足够把两者分开。
         */
        private const val PINCH_SPAN_RATIO = 0.5

        /**
         * 双指缩放增益。
         *
         * `log2(scaleFactor)` 是物理正确的换算：两指距离翻倍 = 放大一级。
         * 但在 260dp 高的地图上，两指距离翻倍需要张开约 5cm —— 操作幅度太大，
         * 手感就是"得使劲捏才动一点"。
         *
         * 乘 1.35 后：手指走同样的距离，缩放快约三分之一。这是主流地图 App 的做法
         * （它们的"灵敏度"本质上就是给物理换算加了增益）。
         * 调大 = 更灵敏但更易过度；1.2~1.6 是实测手感可接受的范围。
         */
        private const val ZOOM_GAIN = 1.35

        /**
         * 低于这个两指间距不缩放（dp）。
         *
         * 两指贴得很近时，指尖宽度带来的测量误差会盖过真实间距变化：
         * 手指抖一下就"变化 5px"，算出的倍率没有意义，会看到地图来回抽。
         * 12dp 约一根手指宽，低于它就冻结缩放，等手指分开再继续。
         */
        private const val MIN_ZOOM_SPAN_DP = 12f

        /**
         * 下载一张瓦片；失败返回 null
         */
        private fun downloadTile(z: Int, x: Int, y: Int): Bitmap? {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(TileSource.url(z, x, y)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 " +
                                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
                    )
                    setRequestProperty("Referer", "https://www.amap.com/")
                }
                val options = BitmapFactory.Options().apply {
                    // 瓦片不透明，RGB_565 内存减半，同预算能多装一倍
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                conn.inputStream.use { BitmapFactory.decodeStream(it, null, options) }
            } catch (_: Throwable) {
                null
            } finally {
                conn?.disconnect()
            }
        }

        // ---------- Web 墨卡托 ↔ 经纬度（输入输出都是 GCJ-02） ----------
        // 这几个函数接受小数 zoom：连续缩放时每帧都要用非整数级别换算世界坐标。

        /** 经度 → 世界像素 X */
        internal fun lngToX(lng: Double, z: Double): Double =
            (lng + 180.0) / 360.0 * (TILE_SIZE * 2.0.pow(z))

        /** 纬度 → 世界像素 Y（Web 墨卡托，先夹到 ±85） */
        internal fun latToY(lat: Double, z: Double): Double {
            val s = sin(Math.toRadians(clampLat(lat)))
            val y = 0.5 - ln((1 + s) / (1 - s)) / (4 * PI)
            return y * TILE_SIZE * 2.0.pow(z)
        }

        /** 世界像素 X → 经度 */
        internal fun xToLng(x: Double, z: Double): Double =
            x / (TILE_SIZE * 2.0.pow(z)) * 360.0 - 180.0

        /** 世界像素 Y → 纬度 */
        internal fun yToLat(y: Double, z: Double): Double {
            val n = PI - 2 * PI * y / (TILE_SIZE * 2.0.pow(z))
            return Math.toDegrees(atan(sinh(n)))
        }

        /**
         * 当前级别下 1 像素等于多少米（比例尺展示与调试用）
         */
        internal fun metersPerPixel(lat: Double, z: Double): Double =
            156543.03392 * cos(Math.toRadians(lat)) / 2.0.pow(z)

        /** 纬度夹到 ±85（Web 墨卡托的世界地图只到这么大） */
        internal fun clampLat(lat: Double): Double = max(-85.0, min(85.0, lat))

        /** 经度归一到 (-180, 180] */
        internal fun normalizeLng(lng: Double): Double {
            var l = lng
            while (l > 180.0) {
                l -= 360.0
            }
            while (l < -180.0) {
                l += 360.0
            }
            return l
        }

        /**
         * 坐标是否可用。
         *
         * 挡住 (0,0) 与越界值；但**不能**用「纬度或经度为 0 就算无效」——
         * 赤道与本初子午线上的点都是合法坐标。
         */
        internal fun isValid(lat: Double, lng: Double): Boolean =
            !(lat == 0.0 && lng == 0.0) && lat in -90.0..90.0 && lng in -180.0..180.0
    }
}
