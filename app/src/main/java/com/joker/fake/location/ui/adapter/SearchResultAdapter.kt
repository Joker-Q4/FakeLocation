package com.joker.fake.location.ui.adapter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.PathParser
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toColorInt
import com.amap.api.services.core.PoiItem
import com.fuck.e.R
import com.joker.fake.location.utils.DisplayUtil
import com.joker.fake.location.utils.ViewUtil


/**
 * POI 搜索结果适配器
 *
 * @author Joker
 * @since 2025-07-12
 */
class SearchResultAdapter(context: Context) :
    BaseListAdapter<PoiItem?>(context) {
    var selectedPosition = 0

    /**
     * 「标题 + 地址」拼串的结果。
     *
     * `poiItemToString` 里有 StringBuilder + 4 次字符串比较，滚动时每秒会绑几十次，
     * 同一个 POI 反复拼同一段文字纯属浪费 —— 按对象缓存一份。
     * 缓存用 `HashMap`（PoiItem 没重写 equals/hashCode，等价于按引用查）。
     */
    private val subtitleCache = HashMap<PoiItem, String>()

    /** 前缀地址变了，之前拼出来的副标题就全失效了 */
    var beginAddress: String? = null
        set(value) {
            if (field != value) {
                field = value
                subtitleCache.clear()
            }
        }

    /**
     * 勾选图标只绘制一次并复用。
     * 旧实现是每创建一行就 new 一张 1024x1024 的 Bitmap（约 4MB，且从不 recycle），
     * 一页 20 条 POI 时峰值接近 80MB，很容易 OOM。
     */
    private val checkBitmap: Bitmap by lazy {
        createCheckBitmap(DisplayUtil.dip2px(context, 20f).coerceAtLeast(1))
    }

    /**
     * 生成勾选图标位图（只建一次，避免每行新建大图导致 OOM）
     */
    private fun createCheckBitmap(size: Int): Bitmap {
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        // 路径坐标系是 1024x1024，按目标尺寸缩放后再画
        canvas.scale(size / CHECK_PATH_SIZE, size / CHECK_PATH_SIZE)
        val paint = Paint()
        paint.isAntiAlias = true
        paint.color = "#08C261".toColorInt()
        paint.style = Paint.Style.FILL
        paint.strokeWidth = 8f
        canvas.drawPath(PathParser.createPathFromPathData(CHECK_PATH), paint)
        return bitmap
    }

    /**
     * 创建 POI 条目视图
     */
    override fun onCreateView(
        layoutInflater: LayoutInflater?,
        parent: ViewGroup?,
        viewType: Int
    ): View {
        val root = LinearLayout(context)
        root.orientation = LinearLayout.HORIZONTAL
        // 注意：ListView 的子 View 必须是 AbsListView.LayoutParams，
        // 用 LinearLayout.LayoutParams 会在 ListView.setupChild 强转时崩溃(ClassCastException)
        root.layoutParams = AbsListView.LayoutParams(
            AbsListView.LayoutParams.MATCH_PARENT,
            DisplayUtil.dip2px(context, 56f)
        )
        val horizontalPadding = DisplayUtil.dip2px(context, 16f)
        root.setPadding(horizontalPadding, 0, horizontalPadding, 0)
        root.gravity = Gravity.CENTER_VERTICAL

        val contentTop = LinearLayout(context)
        val contentTopParam =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        contentTop.layoutParams = contentTopParam
        contentTop.orientation = LinearLayout.VERTICAL

        val title = TextView(context)
        title.id = TITLE_ID
        val titleParam = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        title.layoutParams = titleParam
        title.gravity = Gravity.CENTER_VERTICAL
        title.isSingleLine = true
        title.ellipsize = TextUtils.TruncateAt.END
        title.textSize = 14f
        // 颜色必须走主题 token：写死 #000000 的话，深色模式下面板是深灰底，
        // 标题会变成黑底黑字（用户反馈「夜间模式列表的字太黑」就是这个）
        title.setTextColor(ContextCompat.getColor(context, R.color.md_on_surface))
        contentTop.addView(title)

        val titleSub = TextView(context)
        titleSub.id = TITLE_SUB_ID
        val titleSubParam = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        titleSubParam.topMargin = DisplayUtil.dip2px(context, 1f)
        titleSub.layoutParams = titleSubParam
        titleSub.gravity = Gravity.CENTER_VERTICAL
        titleSub.isSingleLine = true
        titleSub.ellipsize = TextUtils.TruncateAt.END
        titleSub.textSize = 12f
        titleSub.setTextColor(ContextCompat.getColor(context, R.color.md_on_surface_variant))
        contentTop.addView(titleSub)

        root.addView(contentTop)

        val check = ImageView(context)
        check.id = CHECK_ID
        val checkSize = DisplayUtil.dip2px(context, 20f)
        val checkParam = LinearLayout.LayoutParams(checkSize, checkSize)
        checkParam.marginStart = DisplayUtil.dip2px(context, 8f)
        check.layoutParams = checkParam
        check.visibility = View.INVISIBLE
        check.setImageBitmap(checkBitmap)

        root.addView(check)

        return root
    }

    companion object {
        const val TITLE_ID = 0x001
        const val TITLE_SUB_ID = 0x002
        const val CHECK_ID = 0x003

        private const val CHECK_PATH_SIZE = 1024f
        private const val CHECK_PATH =
            "M47.353718 566.311816l191.347679-160.809362 188.25519 246.625896S635.699509 207.583239 976.646282 0v326.257456S740.07097 442.612307 421.544734 927.746319c0 0-224.591921-308.862212-374.191016-361.434503z"
    }

    /**
     * 创建 ViewHolder，记录选中态
     */
    override fun onCreateViewHolder(view: View?, viewType: Int): ViewHolder<PoiItem?> {
        return SearchResultHolder(view, this)
    }

    /**
     * POI 条目的 ViewHolder
     */
    private inner class SearchResultHolder(
        view: View?,
        itemView: BaseListAdapter<PoiItem?>
    ) :
        ViewHolder<PoiItem?>(view, itemView) {
        var tvTitle: TextView? = null
        var tvSubTitle: TextView? = null
        var ivCheck: ImageView? = null

        /**
         * 初始化
         */
        override fun onInitialize() {
            super.onInitialize()
            tvTitle = getItemView()?.findViewById(TITLE_ID)
            tvSubTitle = getItemView()?.findViewById(TITLE_SUB_ID)
            ivCheck = getItemView()?.findViewById(CHECK_ID)
        }

        /**
         * 绑定 POI 标题/地址，并按选中态切换勾选图标
         */
        override fun onBind(position: Int, viewType: Int) {
            val poiItem: PoiItem = getItem(position) ?: return
            tvTitle?.text = poiItem.title
            // 拼串结果按 POI 缓存，滚动时不再重复 StringBuilder
            tvSubTitle?.text = subtitleCache.getOrPut(poiItem) { poiItemToString(poiItem) }
            ViewUtil.setVisibility(
                ivCheck,
                if (position == selectedPosition) View.VISIBLE else View.INVISIBLE
            )
            ViewUtil.setVisibility(
                tvSubTitle,
                if (position == 0 && poiItem.poiId == "regeo") View.GONE else View.VISIBLE
            )
        }
    }

    /**
     * 把 POI 拼成「标题 地址」用于回填搜索框
     */
    fun poiItemToString(poiItem: PoiItem): String {
        if ("regeo" == poiItem.poiId) {
            return poiItem.snippet
        }
        if (beginAddress != null) {
            return beginAddress + poiItem.snippet
        }
        val builder = StringBuilder(poiItem.provinceName)
        if (!TextUtils.equals(poiItem.provinceName, poiItem.cityName)) {
            builder.append(poiItem.cityName)
        }
        builder.append(poiItem.adName)
        if (!TextUtils.equals(poiItem.adName, poiItem.snippet)) {
            builder.append(poiItem.snippet)
        }
        return builder.toString()
    }
}
