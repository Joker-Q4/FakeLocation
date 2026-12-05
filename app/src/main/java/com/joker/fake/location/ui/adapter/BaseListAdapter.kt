package com.joker.fake.location.ui.adapter

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter


@Suppress("unused")
/**
 * ListView 适配器基类（复用 convertView + ViewHolder）
 *
 * @author Joker
 * @since 2025-07-12
 */
abstract class BaseListAdapter<T>(val context: Context) :
    BaseAdapter() {
    var items: List<T>? = null
    private val mLayoutInflater: LayoutInflater = LayoutInflater.from(context)

    /**
     * 数据条数
     */
    override fun getCount(): Int {
        return items?.size ?: 0
    }

    /**
     * 按位置取数据
     */
    override fun getItem(position: Int): T? {
        return items?.getOrNull(position)
    }

    /**
     * item id 直接用位置
     */
    override fun getItemId(position: Int): Long {
        return position.toLong()
    }

    /**
     * 复用/创建条目视图并回填数据（内部做 convertView 缓存）
     */
    override fun getView(position: Int, tConvertView: View?, parent: ViewGroup): View {
        var convertView = tConvertView
        val viewType = getItemViewType(position)
        if (convertView == null) {

            // 创建View
            convertView = onCreateView(mLayoutInflater, parent, viewType)

            // 创建ViewHolder
            val viewHolder: ViewHolder<T>? = onCreateViewHolder(convertView, viewType)

            // 初始化操作
            viewHolder?.onInitialize()

            // 保存
            convertView.tag = viewHolder
        }
        val viewHolder: ViewHolder<*> = convertView.tag as ViewHolder<*>
        // 进行绑定
        viewHolder.mPosition = position
        viewHolder.onBind(position, viewType)
        return convertView
    }

    /**
     * 实例显示的View
     * @param layoutInflater
     * @param parent
     * @param viewType
     * @return
     */
    abstract fun onCreateView(
        layoutInflater: LayoutInflater?,
        parent: ViewGroup?,
        viewType: Int
    ): View

    /**
     * 初始化View
     * @param view
     * @return
     */
    abstract fun onCreateViewHolder(view: View?, viewType: Int): ViewHolder<T>?

    /**
     * ViewHolder 基类：持有条目根视图，供子类查询控件
     */
    abstract class ViewHolder<T>(
        /**
         * 获取当前绑定的View
         * @return 返回View
         */
        var itemView: View?,
        /**
         * 返回List的适配器
         * @return
         */
        var baseListAdapter: BaseListAdapter<T>
    ) {
        /**
         * 获取适配器中数据下标
         * @return
         */
        var mPosition = 0

        /**
         * 初始化钩子，子类可覆盖
         */
        open fun onInitialize() {}

        /**
         * 绑定View，用于处理数据跟View进行关联
         * @param position 数据索引id
         * @param viewType View类型
         */
        abstract fun onBind(position: Int, viewType: Int)

        /**
         * 通过控件id查找相应的View
         * @param id 控件id
         * @return 返回View
         */
        fun findViewById(id: Int): View? {
            return if (itemView == null) null else itemView?.findViewById(id)
        }

        /**
         * 获取适配器的Item的数量
         * @return
         */
        val count: Int
            get() = baseListAdapter.count

        /**
         * 获取指定索引id的内容信息
         * @param position 索引id
         * @return 指定id的内容信息
         */
        fun getItem(position: Int): T? {
            return baseListAdapter.getItem(position)
        }

        /**
         * 当前条目根视图
         */
        @Suppress("INAPPLICABLE_JVM_NAME")
        @JvmName("getItemView1")
        fun getItemView(): View? {
            return itemView
        }
    }
}
