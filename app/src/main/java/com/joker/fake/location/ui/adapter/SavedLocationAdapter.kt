package com.joker.fake.location.ui.adapter

import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.fuck.e.R
import com.joker.fake.location.ui.model.LocationModel
import java.util.Locale

/**
 * 已保存位置列表适配器：普通模式单选查看，长按进入多选删除
 *
 * @author Joker
 * @since 2026-08-05
 */
class SavedLocationAdapter : RecyclerView.Adapter<SavedLocationAdapter.ViewHolder>() {

    /** 单击回调（普通模式选中该位置） */
    fun interface OnItemClickListener {
        fun onItemClick(model: LocationModel)
    }

    /** 长按回调（进入多选模式） */
    fun interface OnItemLongClickListener {
        fun onItemLongClick(model: LocationModel)
    }

    /** 多选模式切换回调（用于切换按钮栏） */
    fun interface OnSelectionModeChangedListener {
        fun onSelectionModeChanged(isInSelectionMode: Boolean)
    }

    /** 勾选数量变化回调（用于刷新标题与删除按钮可用性） */
    fun interface OnSelectedCountChangedListener {
        fun onSelectedCountChanged(count: Int)
    }

    private val items = ArrayList<LocationModel>()
    private var selectedIdInternal = -1L
    private var selectionMode = false
    private val selectedIdsInternal = HashSet<Long>()

    private var onItemClickListener: OnItemClickListener? = null
    private var onItemLongClickListener: OnItemLongClickListener? = null
    private var onSelectionModeChangedListener: OnSelectionModeChangedListener? = null
    private var onSelectedCountChangedListener: OnSelectedCountChangedListener? = null

    /** 当前选中项 id（-1 表示无选中） */
    val selectedId: Long
        get() = selectedIdInternal

    /** 是否处于多选模式 */
    val isSelectionMode: Boolean
        get() = selectionMode

    /** 当前多选的所有 id（返回副本，外部改动不影响内部状态） */
    val selectedIds: Set<Long>
        get() = HashSet(selectedIdsInternal)

    /** 当前多选的数量 */
    val selectedCount: Int
        get() = selectedIdsInternal.size

    /**
     * 单击回调（普通模式选中该位置）
     */
    fun setOnItemClickListener(listener: OnItemClickListener?) {
        onItemClickListener = listener
    }

    /**
     * 长按回调（进入多选模式）
     */
    fun setOnItemLongClickListener(listener: OnItemLongClickListener?) {
        onItemLongClickListener = listener
    }

    /**
     * 多选模式切换回调（用于切按钮栏）
     */
    fun setOnSelectionModeChangedListener(listener: OnSelectionModeChangedListener?) {
        onSelectionModeChangedListener = listener
    }

    /**
     * 勾选数量变化回调（用于刷新标题与删除按钮可用性）
     */
    fun setOnSelectedCountChangedListener(listener: OnSelectedCountChangedListener?) {
        onSelectedCountChangedListener = listener
    }

    /**
     * 替换数据源，并清掉已被删除的勾选项。
     *
     * 用 [DiffUtil] 算出真正的增 / 删 / 改，只通知变化的条目：
     * 比 `notifyDataSetChanged()` 少一次整表重绑，列表滚动位置和条目动画也能保住。
     */
    fun setItems(newItems: List<LocationModel>?) {
        val oldItems = ArrayList(items)
        val newList = ArrayList<LocationModel>()
        if (newItems != null) {
            newList.addAll(newItems)
        }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size

            override fun getNewListSize(): Int = newList.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldItems[oldItemPosition].id == newList[newItemPosition].id

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val oldItem = oldItems[oldItemPosition]
                val newItem = newList[newItemPosition]
                return oldItem.id == newItem.id &&
                        TextUtils.equals(oldItem.address, newItem.address) &&
                        oldItem.latitude.compareTo(newItem.latitude) == 0 &&
                        oldItem.longitude.compareTo(newItem.longitude) == 0
            }
        })

        items.clear()
        items.addAll(newList)
        // 清理已被删除的勾选项
        selectedIdsInternal.removeAll { findModelById(it) == null }
        diff.dispatchUpdatesTo(this)
    }

    /**
     * 设置当前选中项（-1 表示无选中）。只刷新前后两个条目，不动整个列表。
     */
    fun setSelectedId(id: Long) {
        val previousId = selectedIdInternal
        if (previousId == id) {
            return
        }
        selectedIdInternal = id
        val previousIndex = indexOfId(previousId)
        val currentIndex = indexOfId(id)
        if (previousIndex != -1) {
            notifyItemChanged(previousIndex)
        }
        if (currentIndex != -1) {
            notifyItemChanged(currentIndex)
        }
    }

    /**
     * 进入多选模式：所有条目都要从「单选样式」切到「多选样式」，用范围刷新代替整表刷新
     */
    fun enterSelectionMode(initialSelectedId: Long) {
        selectionMode = true
        selectedIdsInternal.clear()
        selectedIdsInternal.add(initialSelectedId)
        notifyItemRangeChanged(0, itemCount)
        notifySelectionModeChanged()
        notifySelectedCountChanged()
    }

    /**
     * 退出多选模式：同样只刷条目范围
     */
    fun exitSelectionMode() {
        selectionMode = false
        selectedIdsInternal.clear()
        notifyItemRangeChanged(0, itemCount)
        notifySelectionModeChanged()
        notifySelectedCountChanged()
    }

    /**
     * 切换某项的多选状态：只刷新被点的那一条
     */
    fun toggleSelection(id: Long) {
        if (!selectedIdsInternal.remove(id)) {
            selectedIdsInternal.add(id)
        }
        val index = indexOfId(id)
        if (index != -1) {
            notifyItemChanged(index)
        }
        notifySelectedCountChanged()

        // 如果没有选中项，自动退出多选模式
        if (selectedIdsInternal.isEmpty()) {
            exitSelectionMode()
        }
    }

    /**
     * 全选：把所有已保存位置都勾上。
     *
     * 整表范围刷新而不是逐条 `notifyItemChanged`：条目几十条时逐条通知会让
     * RecyclerView 排几十次动画任务，而这里所有行的视觉变化是同一件事（勾选图标出现）。
     */
    fun selectAll() {
        if (items.isEmpty()) {
            return
        }
        selectionMode = true
        selectedIdsInternal.clear()
        for (item in items) {
            selectedIdsInternal.add(item.id)
        }
        notifyItemRangeChanged(0, itemCount)
        notifySelectedCountChanged()
    }

    /**
     * 当前是否已经全选（用于按钮在「全选 / 取消全选」之间切换文案）
     */
    fun isAllSelected(): Boolean =
        items.isNotEmpty() && selectedIdsInternal.size == items.size

    /**
     * 通知多选模式变化
     */
    private fun notifySelectionModeChanged() {
        onSelectionModeChangedListener?.onSelectionModeChanged(selectionMode)
    }

    /**
     * 通知勾选数量变化
     */
    private fun notifySelectedCountChanged() {
        onSelectedCountChangedListener?.onSelectedCountChanged(selectedIdsInternal.size)
    }

    /**
     * 按 id 查数据，找不到返回 null
     */
    private fun findModelById(id: Long): LocationModel? {
        for (model in items) {
            if (model.id == id) {
                return model
            }
        }
        return null
    }

    /**
     * 按 id 查下标，找不到返回 -1（用于精确通知某一条刷新）
     */
    private fun indexOfId(id: Long): Int {
        if (id == -1L) {
            return -1
        }
        for (i in items.indices) {
            if (items[i].id == id) {
                return i
            }
        }
        return -1
    }

    /**
     * 复用 item_saved_location 布局
     */
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_saved_location, parent, false)
        return ViewHolder(view)
    }

    /**
     * 绑定序号/地址/坐标，并按普通模式或多选模式切换交互与配色
     */
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val model = items[position]

        // 序号
        holder.tvIndex.text = String.format(Locale.US, "%d", position + 1)

        // 地址和坐标
        holder.tvAddress.text = model.address
            ?: holder.itemView.context.getString(R.string.saved_unknown_address)
        holder.tvCoords.text = String.format(
            Locale.US, "%.6f, %.6f", model.latitude, model.longitude
        )

        if (selectionMode) {
            // 多选模式
            holder.cbSelect.visibility = View.VISIBLE
            holder.ivCheck.visibility = View.GONE
            holder.cbSelect.isChecked = selectedIdsInternal.contains(model.id)
            holder.tvAddress.setTextColor(getColor(holder, R.color.md_on_surface))
            holder.itemView.setBackgroundResource(android.R.color.transparent)

            holder.itemView.setOnClickListener { toggleSelection(model.id) }

            holder.itemView.setOnLongClickListener(null)
        } else {
            // 普通模式
            holder.cbSelect.visibility = View.GONE
            val isSelected = model.id == selectedIdInternal && selectedIdInternal != -1L
            holder.ivCheck.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
            // 选中行底色是 primaryContainer，所以文字要用 onPrimaryContainer 才够对比度
            holder.tvAddress.setTextColor(
                getColor(
                    holder,
                    if (isSelected) R.color.md_on_primary_container else R.color.md_on_surface
                )
            )
            // 选中态用圆角底色 + 对勾图标，按下反馈由条目的 foreground ripple 提供
            holder.itemView.setBackgroundResource(
                if (isSelected) R.drawable.bg_item_selected else android.R.color.transparent
            )

            holder.itemView.setOnClickListener {
                onItemClickListener?.onItemClick(model)
            }

            holder.itemView.setOnLongClickListener {
                onItemLongClickListener?.onItemLongClick(model)
                true
            }
        }
    }

    /**
     * 取兼容色值（内部持有 Context 而不是 Activity）
     */
    private fun getColor(holder: ViewHolder, colorRes: Int): Int =
        ContextCompat.getColor(holder.itemView.context, colorRes)

    /**
     * 数据条数
     */
    override fun getItemCount(): Int = items.size

    /**
     * 条目视图：序号 / 多选框 / 地址 / 坐标 / 选中勾
     */
    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val tvIndex: TextView = itemView.findViewById(R.id.tv_index)
        val cbSelect: CheckBox = itemView.findViewById(R.id.cb_select)
        val tvAddress: TextView = itemView.findViewById(R.id.tv_address)
        val tvCoords: TextView = itemView.findViewById(R.id.tv_coords)
        val ivCheck: ImageView = itemView.findViewById(R.id.iv_check)
    }
}
