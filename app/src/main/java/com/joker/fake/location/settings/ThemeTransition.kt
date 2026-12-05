package com.joker.fake.location.settings

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.PathInterpolator
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.withSave
import kotlin.math.hypot

/**
 * 主题切换的**圆形扩散**过渡（新界面从左上角向外铺开）。
 *
 * 为什么不用 alpha 淡出：淡出是整屏一起变透明度，卡片、文字、背景的对比度衰减速度不同，
 * 观感是「中间先变、再整体变」，没有统一的运动方向。圆形扩散只有一个几何边界，
 * 边界之外完全不动、边界之内直接是新界面。
 *
 * 实现约束：`setDefaultNightMode` 会重建 Activity，`ViewAnimationUtils.createCircularReveal`
 * 只能作用于**同一个** View，跨不了重建。所以用「旧界面快照 + 圆形挖洞」来模拟：
 *
 *   1. 切换前把 decorView 画成半分辨率快照（[capture]）；
 *   2. 重建后把快照铺满整个 decorView（[play]），用 `DST_OUT` 的圆把快照挖掉一块；
 *   3. 圆的半径从 0 增长到屏幕对角线长度 —— 新界面就从左上角扩散出来。
 *
 * **状态栏 / 导航栏是系统窗口，不在这张快照里**，重建后它们会瞬间变成新主题的颜色。
 * 所以扩散开始时先把它们铺回旧色、扩散结束时再换成新色，避免「上下两条背景一瞬间变」。
 * （API 35+ 强制 edge-to-edge、系统栏底色恒为透明，这一步直接跳过 —— 见 [SystemBarColors]。）
 *
 * @author Joker
 * @since 2026-12-04
 */
object ThemeTransition {

    /** 扩散时长：圆形边缘移动需要时间被眼睛跟上 */
    private const val REVEAL_MS = 460L

    /** 快照缩放比：0.5 足够，再大只是浪费内存 */
    private const val SNAPSHOT_SCALE = 0.5f

    /** 待揭开的旧界面快照；由 [capture] 写入、[play] 消费 */
    private var snapshot: Bitmap? = null

    /**
     * 扩散动画是否正在播放。
     *
     * 调用方（`MainActivity`）用它决定「重活要不要延后」：动画这 460ms 里主线程
     * 每一帧都要做绘制 + 动画回调，如果同时还跑「读位置列表 / inflate 11 个开关 /
     * 查服务状态」，帧就会被挤掉，表现就是卡顿。这段时间新界面被快照盖着，
     * 用户看不到内容，延后填充没有任何视觉代价。
     */
    var isPlaying: Boolean = false
        private set

    /** 动画播放结束（或根本没播）后要执行的一次性回调 */
    private var onFinished: (() -> Unit)? = null

    /** 新 Activity 原本的 window 背景，扩散结束后要还回去 */
    private var originalWindowBackground: android.graphics.drawable.Drawable? = null

    /** 旧主题的系统栏底色；API 35+ 读不到（见 [SystemBarColors]），保持 null */
    private var oldBarColors: IntArray? = null

    /**
     * 抓一张当前界面的快照，等下一次 [play] 用它做扩散。
     *
     * 必须在 `setDefaultNightMode` **之前**调用 —— 那之后 Activity 就会开始重建。
     */
    fun capture(activity: Activity) {
        val window = activity.window ?: return
        val decor = window.decorView
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0) {
            return
        }
        val bitmap = try {
            val w = (width * SNAPSHOT_SCALE).toInt().coerceAtLeast(1)
            val h = (height * SNAPSHOT_SCALE).toInt().coerceAtLeast(1)
            createBitmap(w, h, Bitmap.Config.RGB_565).also { bmp ->
                val canvas = Canvas(bmp)
                canvas.scale(SNAPSHOT_SCALE, SNAPSHOT_SCALE)
                decor.draw(canvas)
            }
        } catch (_: Throwable) {
            // 抓不到就退回「直接切」：功能不能因为动画失败而不可用
            return
        }
        snapshot?.recycle()
        snapshot = bitmap
        oldBarColors = SystemBarColors.read(window)
        android.util.Log.d("ThemeTransition", "capture ${bitmap.width}x${bitmap.height}")
    }

    /**
     * 把快照挂到新 Activity 的 **window 背景**上，必须在 `super.onCreate()` / `setContentView()`
     * **之前**调用。
     *
     * 重建时新窗口的第一帧画的是 windowBackground —— 如果它是纯色（新主题的白底/黑底），
     * 那一帧就是用户看到的「先闪一下」。换成旧界面快照之后，窗口一出现就是切换前的样子。
     *
     * **前提**：content 的根布局必须有不透明背景（`activity_main.xml` 的根 LinearLayout 有
     * `?android:attr/colorBackground`）。否则 content 透明，圆洞擦开 overlay 之后会一直透出
     * 这层旧快照 —— 那就是之前「卡片变了、卡片之间的背景没变」的 bug。
     */
    fun applyWindowBackground(activity: Activity) {
        val bitmap = snapshot ?: return
        val window = activity.window ?: return
        originalWindowBackground = window.decorView.background
        window.setBackgroundDrawable(bitmap.toDrawable(activity.resources))
    }

    /**
     * 在新界面上铺一层「挖了圆洞的旧界面快照」，洞口从左上角扩散到覆盖全屏。
     *
     * 在 `setContentView` 之后调用。**不要 post**：post 会把 addView 推到下一个消息循环，
     * 那期间新窗口已经按新主题绘制了一帧，用户会先看到一次「闪」。
     */
    fun play(activity: Activity, onFinished: (() -> Unit)? = null) {
        val pending = snapshot
        android.util.Log.d("ThemeTransition", "play called snapshot=${pending != null}")
        val bitmap = pending ?: run {
            onFinished?.invoke()
            return
        }
        snapshot = null
        val window = activity.window ?: run {
            bitmap.recycle()
            onFinished?.invoke()
            return
        }
        val root = window.decorView as? ViewGroup ?: run {
            bitmap.recycle()
            onFinished?.invoke()
            return
        }
        if (activity.isFinishing || activity.isDestroyed) {
            bitmap.recycle()
            onFinished?.invoke()
            return
        }

        isPlaying = true
        this.onFinished = onFinished

        // 新主题自己的系统栏颜色（重建后 window 上已经是新值），扩散期间先铺回旧色
        val newBarColors = SystemBarColors.read(window)
        SystemBarColors.write(window, oldBarColors)
        // 扩散期间先把系统栏图标的明暗保持为新主题的（否则旧色配新图标会很别扭）
        setLightSystemBars(window, !Appearance.isNight(activity))

        android.util.Log.d("ThemeTransition", "play v=" + bitmap.width)
        val overlay = RevealOverlayView(activity, bitmap)
        root.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 半径用**屏幕尺寸**算，不用 root.width/height：
        // play() 在 onCreate 里调用，decorView 这时还没测量完，宽高经常是 0 ——
        // 那样 hypot(0,0)=0，动画会立刻结束、overlay 被移除，看起来就是「没动画、直接跳过去」。
        val metrics = activity.resources.displayMetrics
        val maxRadius =
            hypot(metrics.widthPixels.toDouble(), metrics.heightPixels.toDouble()).toFloat()
        val animator = ValueAnimator.ofFloat(0f, 1f)
        animator.duration = REVEAL_MS
        // Material 的 **standard easing** cubic-bezier(0.4, 0, 0.2, 1)：慢起 → 中段加速 → 柔和收尾。
        //
        // 之前用的是纯 decelerate (0, 0, 0.2, 1)，速度从第一帧就是最大值然后一路衰减
        // （实测每 25% 时间区间的速度是 2.31 / 1.05 / 0.50 / 0.14，前 25% 就走完 57.8% 的距离），
        // 读起来「一上来就冲出去，剩下时间慢慢蹭」，没有节奏。
        // standard easing 对应的是 0.95 / 2.16 / 0.74 / 0.16，有明显的起—冲—收三段。
        // 更早用过的 DecelerateInterpolator(1.6f) 更糟：曲线会冲出 1.0（最大 1.0896），
        // 表现是中途静止 + 末尾跳一下。
        animator.interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        animator.addUpdateListener { anim ->
            // 每帧只做这一件事：改半径、重绘覆盖层。
            //
            // **不要再每帧改系统栏底色**（`SystemBarColors.write`）：
            // 那每次都走一趟 WindowManager 的系统栏更新，每帧两次的代价比
            // 整个覆盖层的绘制还高，实测就是「动画没问题但帧率不够」的主因。
            // 而且 edge-to-edge 下系统栏本来就被覆盖层盖着，这层插值根本看不见。
            overlay.radius = maxRadius * (anim.animatedValue as Float)
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false

            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                (overlay.parent as? ViewGroup)?.removeView(overlay)
                // 收口：系统栏回到新主题的确切值（API 35+ 是 no-op，[SystemBarColors] 内部已跳过）
                SystemBarColors.write(window, newBarColors)
                // 先断开 window 背景对同一张 bitmap 的引用，再还原成新主题自己的背景，
                // 否则 recycle 会抛 "trying to use a recycled bitmap"
                window.setBackgroundDrawable(originalWindowBackground)
                originalWindowBackground = null
                if (!cancelled) {
                    bitmap.recycle()
                }
                isPlaying = false
                val callback = this@ThemeTransition.onFinished
                this@ThemeTransition.onFinished = null
                callback?.invoke()
            }
        })
        animator.start()
    }

    /**
     * 设置系统栏图标明暗：浅色界面用深色图标。
     *
     * 项目 minSdk 31，`WindowInsetsController` 一定可用，不需要兼容分支。
     * 这条在 API 35+ 同样有效（edge-to-edge 只废弃「底色」，图标明暗仍然是这里控制）。
     */
    private fun setLightSystemBars(window: Window, lightBackground: Boolean) {
        val controller = window.insetsController ?: return
        val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        controller.setSystemBarsAppearance(if (lightBackground) mask else 0, mask)
    }

    /**
     * 系统栏底色的读 / 写（只有 API 31~34 有意义）。
     *
     * `Window#getStatusBarColor` / `#getNavigationBarColor` / `#setStatusBarColor` /
     * `#setNavigationBarColor` 从 **API 35 起全部废弃**：targetSdk 35+ 强制 edge-to-edge，
     * 系统栏由内容透出、底色恒为透明，再读写颜色既没有效果，也只会换来一堆废弃警告。
     * 所以这里按版本分两路：31~34 照旧读写，35+ 读返回 null、写直接跳过。
     *
     * `@Suppress("DEPRECATION")` 只收在这一个对象里，调用点保持干净。
     */
    @Suppress("DEPRECATION")
    private object SystemBarColors {

        /** `[statusBar, navigationBar]`；API 35+ 没有意义，返回 null */
        fun read(window: Window): IntArray? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                null
            } else {
                intArrayOf(window.statusBarColor, window.navigationBarColor)
            }

        /** 写回系统栏底色；[colors] 为 null（API 35+）时什么都不做 */
        fun write(window: Window, colors: IntArray?) {
            if (colors == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                return
            }
            window.statusBarColor = colors[0]
            window.navigationBarColor = colors[1]
        }
    }

    /**
     * 铺满整屏的旧界面快照，用 `DST_OUT` 的圆把快照挖掉一块 —— 挖掉的地方透出下面的新界面。
     */
    private class RevealOverlayView(
        context: Context,
        private val snapshot: Bitmap
    ) : View(context) {

        /**
         * 当前揭示半径。
         *
         * 只改路径、不碰图层：**不要用 saveLayer + DST_OUT 挖洞**。
         * 那样每帧都要申请一张全屏图层、画一遍快照、再合成一次，填充率是四倍屏幕；
         * 越接近结尾圆越大、要清的区域越多，最后几帧就顶不住 —— 表现是「末尾顿一下，
         * 然后直接跳到终点」。改成 clipOutPath 之后每帧只有一次几何裁剪 + 一次快照绘制，
         * 绘制量随圆变大而**减少**（圆外面积越来越小）。
         *
         * 代价是裁剪边缘没有抗锯齿。460ms 里圆边移动很快，肉眼基本看不出阶梯；
         * 如果以后要更柔和的边缘，可以在圆边界补一圈 2~3px 的窄渐变，而不是退回 saveLayer。
         */
        var radius: Float = 0f
            set(value) {
                field = value
                invalidate()
            }

        private val revealPath = Path()
        private val srcRect = Rect(0, 0, snapshot.width, snapshot.height)
        private val dstRect = RectF()
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        override fun onDraw(canvas: Canvas) {
            dstRect.set(0f, 0f, width.toFloat(), height.toFloat())
            if (radius <= 0f) {
                // 动画还没开始：整层都是旧界面，不裁剪
                canvas.drawBitmap(snapshot, srcRect, dstRect, bitmapPaint)
                return
            }
            revealPath.reset()
            revealPath.addCircle(0f, 0f, radius, Path.Direction.CW)
            canvas.withSave {
                // 挖掉圆，只画圆外那部分快照；圆内直接透出下面的新界面
                canvas.clipOutPath(revealPath)
                // 只画一次位图：快照是 `decorView.draw()` 的产物，本身已经是不透明的
                // （背景 + 内容都画进去了），再垫一层纯色矩形纯属多一次全屏填充 ——
                // 460ms 里每帧省一次全屏 fill，对中低端机的帧率很明显。
                canvas.drawBitmap(snapshot, srcRect, dstRect, bitmapPaint)
            }
        }
    }

}
