package com.joker.fake.location.utils

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.text.Html
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import com.fuck.e.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.joker.fake.location.utils.DialogUtil.CARD_MAX_WIDTH_DP


/**
 * 各种弹框的统一入口
 *
 * @author Joker
 * @since 2025-07-12
 */
object DialogUtil {

    /** 卡片最大宽度：手机上比全屏窄一圈，平板上也不会被拉成一整条 */
    private const val CARD_MAX_WIDTH_DP = 340

    /** 窗口两侧至少留出的空隙，保证卡片阴影/圆角不被裁 */
    private const val CARD_WINDOW_INSET_DP = 16

    /**
     * 把「整块 CardView 当弹框」的窗口调好。
     * <p>
     * AlertDialog 默认会做三件和卡片圆角打架的事：
     * 1. 窗口自带圆角背景 —— 会和卡片圆角叠成两层，边角出现白边；
     * 2. DecorView 有 24dp 横向内边距 + 最小宽度限制 —— 卡片被挤窄，圆角位置对不上；
     * 3. 窗口大小按内容算 —— 卡片的 elevation 阴影超出窗口部分被裁掉，看着像被切了一块。
     * <p>
     * 这里统一：背景透明、清掉内边距、**把宽度收窄到一个卡片量级**（原来给 MATCH_PARENT，
     * 360dp 的屏上卡片有 320dp，几乎贴边，观感像底部抽屉而不是弹框）。
     *
     * @param maxWidthDp 卡片宽度上限（dp）。默认 [CARD_MAX_WIDTH_DP]；
     *                   地图弹框这类需要横向空间的传更大值。仍是「屏宽减两侧留白」与它的较小者，
     *                   所以窄屏上不会溢出、宽屏/平板上也不会被拉成一整条。
     */
    @JvmStatic
    @JvmOverloads
    fun applyCardWindow(dialog: Dialog?, maxWidthDp: Int = CARD_MAX_WIDTH_DP) {
        val window = dialog?.window ?: return
        window.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        window.decorView.setPadding(0, 0, 0, 0)

        val metrics = window.context.resources.displayMetrics
        val maxWidth = (maxWidthDp * metrics.density).toInt()
        val inset = (CARD_WINDOW_INSET_DP * metrics.density).toInt()
        // 窄屏上按屏宽收，宽屏/平板上固定卡片宽度，两种设备都不会出现"满屏一条"
        val width = minOf(metrics.widthPixels - inset * 2, maxWidth).coerceAtLeast(0)

        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.CENTER)
    }

    /**
     * 一行提示弹框（标题「提示」，只有一个确定按钮）
     */
    fun showMessage(context: Context?, message: String?) {
        val ctx = context ?: return
        showMessage(
            ctx,
            ctx.getString(R.string.dialog_title_tips),
            message,
            ctx.getString(R.string.action_confirm),
            null,
            true
        )
    }

    /**
     * 可自定义标题与按钮文案的提示弹框
     */
    fun showMessage(
        context: Context?,
        title: String?,
        message: String?,
        positiveText: String?,
        listener: DialogInterface.OnClickListener?,
        cancel: Boolean
    ) {
        if (context == null || TextUtils.isEmpty(message)
            || TextUtils.isEmpty(positiveText)
        ) {
            // 不进行处理
            return
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(cancel)
            .setPositiveButton(positiveText, listener)
            .create()

        // 显示提示
        dialog.show()
    }

    /**
     * 通用弹框的另一种重载：自定义按钮文案、颜色与是否可取消
     */
    fun showDialog(
        context: Context?,
        title: String?,
        message: String?,
        positiveLister: DialogInterface.OnClickListener?
    ) {
        val ctx = context ?: return
        showDialog(
            ctx,
            title,
            message,
            ctx.getString(R.string.action_confirm),
            positiveLister,
            ctx.getString(R.string.action_cancel),
            null,
            true
        )
    }

    /**
     * 通用弹框：自定义按钮文案、颜色与是否可取消
     */
    fun showDialog(
        context: Context?, title: String?, message: String?,
        positive: String?, positiveLister: DialogInterface.OnClickListener?,
        negative: String?, negativeLister: DialogInterface.OnClickListener?, cancel: Boolean
    ) {
        if (context == null || TextUtils.isEmpty(message)
            || TextUtils.isEmpty(positive)
        ) {
            // 不进行处理
            return
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(cancel)
            .setPositiveButton(positive, positiveLister)
            .setNegativeButton(negative, negativeLister)
            .create()

        // 显示提示
        dialog.show()
    }

    /**
     * 搜索弹框：Material 3 卡片 + 圆角描边输入框，不再是"光秃秃的 EditText + 系统按钮"
     */
    fun showSearchDialog(context: Context?, keyWord: String?, listener: OnSearchListener) {
        val ctx = context ?: return
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setView(view)
            .create()
        // 窗口背景透明 / 去掉默认内边距，圆角与阴影全部交给卡片自己
        applyCardWindow(dialog)

        val input = view.findViewById<TextInputEditText>(R.id.et_search)
        input.setText(keyWord)
        input.setSelection(input.text?.length ?: 0)

        /**
         * 提交：关闭弹框并把输入回传给调用方
         */
        fun confirm() {
            val keyWordText = input.text?.toString()
            dialog.dismiss()
            listener.onSearch(keyWordText)
        }

        view.findViewById<View>(R.id.btn_search_cancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.btn_search_confirm).setOnClickListener { confirm() }
        input.setOnEditorActionListener { _: TextView?, actionId: Int, _: KeyEvent? ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                confirm()
                true
            } else {
                false
            }
        }

        dialog.setOnShowListener {
            // show 之后部分 ROM 会把窗口背景改回去，这里再设一次
            applyCardWindow(dialog)
            input.requestFocus()
            // 内联原 SoftKeyboardUtil.showSoftInput：只有这一处用到，不值得单独一个文件
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, 0)
        }
        dialog.show()
    }

    /**
     * 关于弹框（微信公众号信息 + 一键复制）
     */
    fun showAboutDialog(context: Context?) {
        val ctx = context ?: return
        try {
            val left = DisplayUtil.dip2px(ctx, 25f)
            val top = DisplayUtil.dip2px(ctx, 10f)
            val content = LinearLayout(ctx)
            content.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            content.orientation = LinearLayout.VERTICAL
            // 不要再给内容铺一块白底：方块背景会把外层弹框的圆角盖掉
            content.setPadding(left, top, left, 0)
            val tvTail = TextView(ctx)
            // 用语义色而不是写死黑色：深色模式下弹框底色是深灰，黑字等于看不见
            tvTail.setTextColor(ContextCompat.getColor(ctx, R.color.md_on_surface))
            tvTail.textSize = 14f
            tvTail.text = Html.fromHtml(
                "<br/>别让懒成为上班迟到的借口<br/>还年轻的我们应当更加努力 " +
                        "<br/><br/>获取更多信息,请关注微信公众号:",
                Html.FROM_HTML_MODE_LEGACY
            )
            content.addView(tvTail)

            // 显示关于
            val builder = MaterialAlertDialogBuilder(ctx)
            builder.setTitle(R.string.dialog_about_title)
            builder.setView(content)
            builder.setPositiveButton(
                R.string.action_confirm
            ) { dialog: DialogInterface, _: Int -> dialog.dismiss() }
            builder.show()
        } catch (_: Throwable) {
        }
    }


    /**
     * 搜索关键字回调
     */
    interface OnSearchListener {
        /**
         * 搜索关键字回调
         */
        fun onSearch(keyWord: String?)
    }
}
