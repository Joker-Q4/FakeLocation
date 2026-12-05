package com.joker.fake.location.ui.dialog

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isEmpty
import com.fuck.e.R
import com.fuck.e.databinding.DialogModuleStateBinding
import com.fuck.e.databinding.ItemModuleTargetBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.joker.fake.location.settings.RemotePrefs
import com.joker.fake.location.ui.widget.AppIconCache
import com.joker.fake.location.utils.DialogUtil
import io.github.libxposed.service.HookedProcess
import io.github.libxposed.service.IXposedService

/**
 * 「模块状态」弹框：列出**你在 LSPosed 里勾选了哪些应用**（模块作用域）。
 *
 * 数据来自 libxposed 的 `IXposedService.getScope()` —— 这是配置，跟应用有没有在运行无关。
 * 同时也会读一次 `getRunningTargets()`，但只在拿不到作用域时作为**回退**（老框架没有 getScope），
 * 正常情况下界面只回答一个问题：「我勾了谁」。
 *
 * 三种异常状态各自说明原因，而不是给一个空列表：
 * 1. 没连上框架（本应用从没被框架推过 binder）；
 * 2. 框架 API < 102（老 LSPosed 没有 service 这一套）；
 * 3. 连上了但作用域是空的（还没在 LSPosed 里勾应用）。
 *
 * 视图**每次 show 都重建**：View 一旦被 `Dialog.setView` 加进某个 Dialog 的 DecorView，
 * 就成了那棵树的子 View；复用它去开第二个 Dialog 会抛
 * `IllegalStateException: The specified child already has a parent`。
 *
 * @author Joker
 * @since 2026-12-02
 */
class ModuleStateDialog(private val context: Context) {

    private val inflater: LayoutInflater = LayoutInflater.from(context)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var dialog: AlertDialog? = null

    /** 当前这次 show 用的视图；每次 show 都换新的（见类注释） */
    private var binding: DialogModuleStateBinding? = null

    /** 是否有一次查询正在执行：避免连点「刷新」时同时有多个 binder 往返 */
    private var querying = false

    /**
     * 查询代次。每次 [refresh] 自增，回调里对不上就丢弃 ——
     * 否则「关掉弹框再打开」时，上一轮的旧结果会盖掉新一轮的「查询中」。
     */
    private var queryToken = 0

    /** 本轮作用域查询结果（勾了哪些应用）；null 表示框架不支持 */
    private var pendingScope: List<String>? = null

    /** 本轮运行中进程的查询结果（只在拿不到作用域时用作回退） */
    private var pendingTargets: List<HookedProcess>? = null

    /** 两个查询各有一个完成标记，都到齐了才渲染 */
    private var scopeLoaded = false
    private var targetsLoaded = false

    /**
     * 首次显示前是否还在等数据。
     *
     * 关键：**先把数据查回来再 show**。binder 往返只有几毫秒，用户感知不到这段延迟，
     * 但能避免「弹框先按『正在查询』排版、下一帧再撑成列表」的高度跳变 —— 那正是抖动的来源。
     */
    private var awaitingReveal = false

    /** 兜底：框架卡住时不能一直不弹 */
    private val revealTimeout = Runnable { revealIfReady() }

    private companion object {
        /** 列表超过这个高度就变成可滚动区域（dp） */
        const val LIST_MAX_HEIGHT_DP = 300

        /** 首次显示的兜底延时：超过这么久还没查到结果，就先弹出来显示「正在查询」 */
        const val REVEAL_TIMEOUT_MS = 350L
    }

    /**
     * 显示弹框：首次会先把作用域查回来，再一次性显示（没有中间态，也就不会抖）
     */
    fun show() {
        // 已开着：不重建，直接再刷一次数据
        if (dialog?.isShowing == true) {
            refresh()
            return
        }
        val content = buildContent()
        val created = MaterialAlertDialogBuilder(context)
            .setView(content.root)
            .create()
        dialog = created
        // 窗口背景透明 + 清掉默认内边距，让卡片圆角与阴影生效
        DialogUtil.applyCardWindow(created)
        created.setOnShowListener { DialogUtil.applyCardWindow(created) }
        created.setOnDismissListener {
            dialog = null
            awaitingReveal = false
            mainHandler.removeCallbacks(revealTimeout)
        }

        awaitingReveal = true
        refresh()
        mainHandler.postDelayed(revealTimeout, REVEAL_TIMEOUT_MS)
    }

    /**
     * 弹框当前是否可见（供 Activity 在 onSaveInstanceState 里决定要不要恢复）
     */
    val isShowing: Boolean
        get() = dialog?.isShowing == true

    /**
     * 安全关闭（未显示时不做任何事）
     */
    fun dismiss() {
        val current = dialog
        if (current != null && current.isShowing) {
            current.dismiss()
        }
    }

    /**
     * 重建整块内容并把按钮接上。
     */
    private fun buildContent(): DialogModuleStateBinding {
        val content = DialogModuleStateBinding.inflate(inflater)
        content.btnModuleRefresh.setOnClickListener { refresh() }
        content.btnModuleClose.setOnClickListener { dismiss() }
        content.svTargets.maxHeightPx =
            (LIST_MAX_HEIGHT_DP * context.resources.displayMetrics.density).toInt()
        binding = content
        return content
    }

    /**
     * 数据到齐、或者兜底超时：把弹框显示出来。
     *
     * 只显示一次；重复调用是无害的空操作。
     */
    private fun revealIfReady() {
        if (!awaitingReveal) {
            return
        }
        awaitingReveal = false
        mainHandler.removeCallbacks(revealTimeout)
        val current = dialog ?: return
        if (current.isShowing) {
            return
        }
        DialogUtil.applyCardWindow(current)
        current.show()
    }

    /**
     * 重新查询：同时拉「作用域（勾了谁）」和「运行中的已 Hook 进程」。
     *
     * 刷新时**不清空已有内容**：留在屏幕上的旧列表比一瞬间的「正在查询」更稳，
     * 新数据回来后原地替换即可。
     */
    private fun refresh() {
        if (querying) {
            return
        }
        val content = binding ?: return
        querying = true
        val token = ++queryToken
        scopeLoaded = false
        targetsLoaded = false
        pendingScope = null
        pendingTargets = null

        if (!RemotePrefs.isConnected()) {
            querying = false
            renderHeader(content, null)
            showMessage(content, R.string.module_state_disconnected)
            revealIfReady()
            return
        }
        if (RemotePrefs.apiVersion() < IXposedService.API_102) {
            querying = false
            renderHeader(content, null)
            showMessage(content, R.string.module_state_unsupported)
            revealIfReady()
            return
        }

        // 首次显示时还没渲染过任何数据，先放一段「正在查询」；后续刷新保持原内容
        if (content.containerTargets.isEmpty() && content.tvDialogEmpty.visibility != View.VISIBLE) {
            showMessage(content, R.string.module_state_hint_loading)
        }

        RemotePrefs.queryScope { scope ->
            mainHandler.post {
                if (token != queryToken) {
                    return@post
                }
                pendingScope = scope
                scopeLoaded = true
                if (targetsLoaded) {
                    finishQuery(token)
                }
            }
        }
        RemotePrefs.queryRunningTargets { targets ->
            mainHandler.post {
                if (token != queryToken) {
                    return@post
                }
                pendingTargets = targets
                targetsLoaded = true
                if (scopeLoaded) {
                    finishQuery(token)
                }
            }
        }
    }

    /**
     * 两个查询都回来了：按「作用域」渲染。
     */
    private fun finishQuery(token: Int) {
        if (token != queryToken) {
            return
        }
        querying = false
        val content = binding ?: return
        val scope = pendingScope
        val targets = pendingTargets
        renderHeader(content, scope?.size)
        when {
            // 框架不支持 getScope（或方法签名变了）：退回「只列运行中的进程」
            scope == null -> bindRunningOnly(content, targets)
            scope.isEmpty() -> showMessage(content, R.string.module_state_scope_empty)
            else -> bindScope(content, scope)
        }
        revealIfReady()
    }

    /**
     * 头部：框架名 / 版本 / API（拿到作用域时再加「作用域 N 个应用」）
     */
    private fun renderHeader(content: DialogModuleStateBinding, scopeCount: Int?) {
        val label = RemotePrefs.frameworkLabel()
        val api = RemotePrefs.apiVersion()
        if (RemotePrefs.isConnected() && !label.isNullOrBlank()) {
            content.tvDialogSubtitle.text = if (scopeCount != null) {
                context.getString(R.string.module_state_subtitle_scope, label, api, scopeCount)
            } else {
                context.getString(R.string.module_state_subtitle, label, api)
            }
            content.tvDialogSubtitle.visibility = View.VISIBLE
        } else {
            content.tvDialogSubtitle.visibility = View.GONE
        }
    }

    /**
     * 作用域逐条渲染：**每行只有「应用名 + 包名」两项**。
     *
     * 勾了但没运行的应用同样会出现 —— 这个列表回答的是「我勾了谁」，
     * 运行状态属于另一个维度，混进来只会让列表更难扫。
     */
    private fun bindScope(content: DialogModuleStateBinding, scope: List<String>) {
        content.containerTargets.removeAllViews()
        content.tvDialogEmpty.visibility = View.GONE
        for (pkg in scope) {
            val row = ItemModuleTargetBinding.inflate(inflater, content.containerTargets, false)
            row.tvTargetName.text = appLabel(pkg)
            row.tvTargetPkg.text = pkg
            row.ivTargetIcon.setImageDrawable(AppIconCache.load(context, pkg))
            content.containerTargets.addView(row.root)
        }
    }

    /**
     * 拿不到作用域时的回退：列运行中的进程（同样只显示应用名 + 进程名/包名）。
     */
    private fun bindRunningOnly(
        content: DialogModuleStateBinding,
        targets: List<HookedProcess>?
    ) {
        content.containerTargets.removeAllViews()
        if (targets == null) {
            // 连得上但拿不到：多半是框架不支持（API 版本判定被 ROM 改过）或 binder 异常
            showMessage(content, R.string.module_state_unsupported)
            return
        }
        if (targets.isEmpty()) {
            // 连得上但一个都没有：问题不在本应用，而在「框架里确实没有活着的已加载进程」
            showMessage(
                content,
                context.getString(
                    R.string.module_state_empty_connected,
                    RemotePrefs.frameworkLabel() ?: "LSPosed",
                    RemotePrefs.apiVersion()
                )
            )
            return
        }
        content.tvDialogEmpty.visibility = View.GONE
        for (target in targets) {
            val processName = target.processName ?: ""
            val pkg = processName.substringBefore(':')
            val row = ItemModuleTargetBinding.inflate(inflater, content.containerTargets, false)
            row.tvTargetName.text = if (pkg.isEmpty()) processName else appLabel(pkg)
            row.tvTargetPkg.text = processName
            row.ivTargetIcon.setImageDrawable(
                if (pkg.isEmpty()) null else AppIconCache.load(context, pkg)
            )
            content.containerTargets.addView(row.root)
        }
    }

    /**
     * 包名 → 应用名。
     *
     * 作用域里的包可能已经卸载（用户没清 LSPosed 里的勾选），
     * 或者属于别的用户 —— 这些情况直接退回显示包名，不能让它把整个列表炸掉。
     */
    private fun appLabel(pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString().ifBlank { pkg }
    } catch (e: Throwable) {
        pkg
    }

    /**
     * 用一段说明替换列表（空态 / 未连接 / 不支持 / 查询中）
     */
    private fun showMessage(content: DialogModuleStateBinding, @StringRes messageRes: Int) {
        showMessage(content, context.getString(messageRes))
    }

    /**
     * 同上，直接给已格式化好的文案（空态里带框架名与 API 版本）
     */
    private fun showMessage(content: DialogModuleStateBinding, message: CharSequence) {
        content.containerTargets.removeAllViews()
        content.tvDialogEmpty.text = message
        content.tvDialogEmpty.visibility = View.VISIBLE
    }
}
