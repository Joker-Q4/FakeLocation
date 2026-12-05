package com.joker.fake.location.ui.dialog

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import com.fuck.e.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.joker.fake.location.ui.adapter.SavedLocationAdapter
import com.joker.fake.location.ui.model.LocationModel
import com.joker.fake.location.ui.widget.MaxHeightRecyclerView
import com.joker.fake.location.utils.DialogUtil

/**
 * 已保存位置列表弹框：单选查看 / 长按多选删除
 *
 * @author Joker
 * @since 2026-08-05
 */
class SavedLocationDialog(
    private val context: Context,
    private val locationList: List<LocationModel>,
    initialSelectedId: Long
) {

    /** 「从地图添加新位置」回调 */
    fun interface OnAddNewListener {
        fun onAddNew()
    }

    /** 多选删除回调，参数是勾选的 id 集合 */
    fun interface OnDeleteSelectedListener {
        fun onDeleteSelected(ids: Set<Long>)
    }

    private var selectedId = initialSelectedId
    private val adapter = SavedLocationAdapter()
    private var dialog: AlertDialog? = null

    // 弹框内的 view 引用
    private var tvTitle: TextView? = null
    private var tvSubtitle: TextView? = null
    private var layoutEmpty: View? = null
    private var rvLocations: View? = null
    private var layoutMultiActions: View? = null
    private var tvAddNew: TextView? = null
    private var tvDeleteSelected: TextView? = null

    /** 「全选 / 取消全选」按钮，文案随选中状态切换 */
    private var tvSelectAll: TextView? = null

    // 回调
    private var onAddNewListener: OnAddNewListener? = null
    private var itemClickListener: SavedLocationAdapter.OnItemClickListener? = null
    private var onDeleteSelectedListener: OnDeleteSelectedListener? = null

    /**
     * 「从地图添加新位置」回调
     */
    fun setOnAddNewListener(listener: OnAddNewListener?) {
        onAddNewListener = listener
    }

    /**
     * 单击某条位置的回调（选中）
     */
    fun setOnItemClickListener(listener: SavedLocationAdapter.OnItemClickListener?) {
        itemClickListener = listener
    }

    /**
     * 多选删除回调，参数是勾选的 id 集合
     */
    fun setOnDeleteSelectedListener(listener: OnDeleteSelectedListener?) {
        onDeleteSelectedListener = listener
    }

    /**
     * 挂载卡片视图并显示；窗口背景置透明，让卡片圆角生效
     */
    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_saved_locations, null)
        bindContentView(view)

        val created = MaterialAlertDialogBuilder(context)
            .setView(view)
            .create()
        dialog = created

        // 窗口背景透明 + 清掉 AlertDialog 默认内边距，否则会看到两层圆角/白边
        DialogUtil.applyCardWindow(created)
        // show 之后个别 ROM 会把窗口背景改回去，再设一次
        created.setOnShowListener { DialogUtil.applyCardWindow(created) }

        created.show()
    }

    /**
     * 绑定弹框内控件、列表适配器、多选与点击事件
     */
    private fun bindContentView(view: View) {
        val rv: MaxHeightRecyclerView = view.findViewById(R.id.rv_dialog_locations)
        rvLocations = rv
        // 上限必须在**任何一次测量之前**设好，否则第一帧就是全高
        applyListHeightCap(rv)
        tvTitle = view.findViewById(R.id.tv_dialog_title)
        tvSubtitle = view.findViewById(R.id.tv_dialog_subtitle)
        layoutEmpty = view.findViewById(R.id.layout_empty)
        tvAddNew = view.findViewById(R.id.tv_add_new)
        layoutMultiActions = view.findViewById(R.id.layout_multi_actions)
        val tvCancelMulti: TextView = view.findViewById(R.id.tv_cancel_multi)
        val tvDeleteSelected: TextView = view.findViewById(R.id.tv_delete_selected)
        val tvSelectAll: TextView = view.findViewById(R.id.tv_select_all)
        this.tvDeleteSelected = tvDeleteSelected
        this.tvSelectAll = tvSelectAll

        updateNormalTitle()

        // 不再加 DividerItemDecoration：1dp 实线在浅色卡片上是一道硬边，
        // 和首页「不用描边、靠留白分层」的规则冲突。行与行的间隔改由
        // item_saved_location 的 layout_marginBottom 提供（见该文件注释）。
        rv.layoutManager = LinearLayoutManager(context)

        adapter.setItems(locationList)
        adapter.setSelectedId(selectedId)

        // 普通点击选中
        adapter.setOnItemClickListener { model ->
            itemClickListener?.onItemClick(model)
            selectedId = model.id
            adapter.setSelectedId(selectedId)
        }

        // 长按进入多选模式
        adapter.setOnItemLongClickListener { model -> enterSelectionMode(model.id) }

        // 多选模式切换
        adapter.setOnSelectionModeChangedListener { isInSelectionMode ->
            updateModeUI(
                isInSelectionMode
            )
        }

        // 多选数量变化
        adapter.setOnSelectedCountChangedListener { count ->
            if (adapter.isSelectionMode) {
                tvTitle?.text = context.getString(R.string.saved_title_selected, count)
                // 文字颜色交给 @color/destructive_text（enabled=false 时自动降级为灰）
                tvDeleteSelected.isEnabled = count > 0
                // 全选按钮在「全选 / 取消全选」之间切换：已经全勾上了就反过来提供取消，
                // 否则用户想全部取消还得一条条点。
                updateSelectAllButton()
            }
        }

        rv.adapter = adapter
        updateEmptyState()

        // 添加新位置
        tvAddNew?.setOnClickListener {
            onAddNewListener?.onAddNew()
            dialog?.dismiss()
        }

        // 全选 / 取消全选
        tvSelectAll.setOnClickListener {
            if (adapter.isAllSelected()) {
                // 已全选：再点一次就是全部取消，回到「只勾第一条」的状态不好，
                // 直接退出多选模式更干净（用户想取消就说明他不想批量删了）
                adapter.exitSelectionMode()
            } else {
                adapter.selectAll()
            }
        }

        // 取消多选
        tvCancelMulti.setOnClickListener { adapter.exitSelectionMode() }

        // 删除所选
        tvDeleteSelected.setOnClickListener {
            val ids = adapter.selectedIds
            if (ids.isEmpty()) {
                return@setOnClickListener
            }
            onDeleteSelectedListener?.onDeleteSelected(ids)
            adapter.exitSelectionMode()
        }
    }

    /**
     * 列表高度上限。
     *
     * 在**显示之前**就把上限设好，让第一次测量就带着它 —— 弹框一次成形，
     * 不会出现「先按全高显示、下一帧再缩小」。
     *
     * 早先是 `rv.post { 改 layoutParams; requestLayout() }`：弹框先按全部条目的高度
     * 布局并显示，下一帧才发现超高、改高度、重新布局，肉眼看到弹框缩一下。
     * 而且只在「列表恰好在那一刻跨过阈值」时触发 —— 从地图页选点回来列表刚多一条，
     * 正好越过 45% 就掉帧，没越过就没事，这就是「偶现」的机制。
     *
     * 现在限制交给 [MaxHeightRecyclerView.onMeasure]（`AT_MOST`），测量阶段就定稿。
     */
    private fun applyListHeightCap(rv: MaxHeightRecyclerView) {
        rv.maxHeightPx =
            (context.resources.displayMetrics.heightPixels * LIST_MAX_HEIGHT_RATIO).toInt()
    }

    /**
     * 进入多选模式
     */
    private fun enterSelectionMode(initialId: Long) {
        adapter.enterSelectionMode(initialId)
    }

    /**
     * 切换普通模式 / 多选模式的 UI
     */
    private fun updateModeUI(isInSelectionMode: Boolean) {
        if (isInSelectionMode) {
            tvAddNew?.visibility = View.GONE
            layoutMultiActions?.visibility = View.VISIBLE
            tvTitle?.text = context.getString(R.string.saved_title_selected, 0)
            setSubtitle(context.getString(R.string.saved_dialog_subtitle_selection))
            updateSelectAllButton()
        } else {
            tvAddNew?.visibility = View.VISIBLE
            layoutMultiActions?.visibility = View.GONE
            updateNormalTitle()
        }
        updateEmptyState()
    }

    /**
     * 刷新「全选」按钮的文案。
     *
     * 已全选时显示「取消全选」，否则显示「全选」——
     * 光靠一个「全选」按钮的话，用户想撤销只能一条条点掉。
     */
    private fun updateSelectAllButton() {
        val allSelected = adapter.isAllSelected()
        tvSelectAll?.setText(
            if (allSelected) R.string.saved_action_unselect_all else R.string.saved_action_select_all
        )
    }

    /**
     * 普通模式下的标题与副标题（含位置数量）
     */
    private fun updateNormalTitle() {
        tvTitle?.text = context.getString(R.string.saved_title_count, locationList.size)
        setSubtitle(context.getString(R.string.saved_dialog_subtitle))
    }

    /**
     * 更新副标题文案（多选/普通两种状态）
     */
    private fun setSubtitle(text: String) {
        tvSubtitle?.text = text
    }

    /**
     * 空态：列表为空时只显示图标 + 提示，列表本身要一起隐藏，
     * 否则列表的固定高度上限（屏高 × 0.45）会留出一大块空白。
     * 多选模式下不显示空态。
     */
    private fun updateEmptyState() {
        if (layoutEmpty == null) {
            return
        }
        val empty = locationList.isEmpty() && !adapter.isSelectionMode
        layoutEmpty?.visibility = if (empty) View.VISIBLE else View.GONE
        rvLocations?.visibility = if (empty) View.GONE else View.VISIBLE
    }

    /**
     * 安全关闭（未显示时不做任何事）
     */
    fun dismiss() {
        val d = dialog
        if (d != null && d.isShowing) {
            d.dismiss()
        }
    }

    /**
     * 弹框当前是否可见。
     *
     * Host 侧用它来记录「重建后要不要恢复」：只有真正开着的弹框才值得恢复，
     * 光判断引用是否为 null 会把「开过又关掉」也算进去，转屏/切主题后会凭空弹出来。
     */
    val isShowing: Boolean
        get() = dialog?.isShowing == true

    /**
     * 从外部更新列表后刷新弹框
     */
    fun refreshList(newSelectedId: Long) {
        selectedId = newSelectedId
        val d = dialog
        if (d != null && d.isShowing) {
            adapter.setItems(locationList)
            adapter.setSelectedId(newSelectedId)
            updateNormalTitle()
            updateEmptyState()
        }
    }

    private companion object {

        /**
         * 列表高度上限占屏高的比例。
         *
         * 0.45 是「能滚到 5~6 条、又给标题和按钮留足空间」的量级。
         * 这个值在 `onMeasure` 里生效（见 [MaxHeightRecyclerView]），不是显示后再改。
         */
        const val LIST_MAX_HEIGHT_RATIO = 0.45f
    }
}
