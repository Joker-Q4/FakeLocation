package com.joker.fake.location.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.joker.fake.location.settings.RemotePrefs
import io.github.libxposed.service.IXposedService

/**
 * 接收 LSPosed 框架推来的 `IXposedService` binder。
 *
 * 框架会通过 `content://<applicationId>.XposedService` 的 `call("SendBinder")`
 * 把 binder 放进 `Bundle` 的 `"binder"` 键里；拿到之后交给 [RemotePrefs]，
 * 之后本应用就能用普通方法调用把开关写进框架。
 *
 * 这个 provider 必须 `exported=true`（调用方是框架进程），因此内部自己校验调用方 uid：
 * 只接受 root（0）/system（1000）与本应用自身，避免任意应用把自己的 binder 塞进来
 * 顶替 [RemotePrefs.setService] 的连接。
 *
 * @author Joker
 * @since 2026-12-01
 */
class XposedServiceProvider : ContentProvider() {

    companion object {
        private const val TAG = "XposedServiceProvider"

        /** Bundle 里 binder 的键名（AIDL 契约里没有导出常量，两边约定为 "binder"） */
        private const val EXTRA_BINDER = "binder"
    }

    /**
     * 没有数据表，返回 null
     */
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    /**
     * 没有数据类型，返回 null
     */
    override fun getType(uri: Uri): String? = null

    /**
     * 不支持插入
     */
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    /**
     * 不支持删除
     */
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    /**
     * 不支持更新
     */
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    /**
     * 什么都不做，只把 authority 记进日志便于排查
     */
    override fun onCreate(): Boolean {
        // authority 必须等于 包名 + IXposedService.AUTHORITY_SUFFIX（清单里写的是 ${applicationId}.XposedService）
        val pkg = context?.packageName ?: "?"
        Log.i(TAG, "provider authority: $pkg${IXposedService.AUTHORITY_SUFFIX}")
        return true
    }

    /**
     * 框架调 `call("SendBinder")` 时把 binder 取出来交给 [RemotePrefs]
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (IXposedService.SEND_BINDER != method) {
            return Bundle()
        }
        if (!isTrustedCaller()) {
            Log.w(TAG, "拒绝不可信调用方: uid=${Binder.getCallingUid()}")
            return Bundle()
        }
        if (extras == null) {
            Log.w(TAG, "SendBinder 缺少 extras")
            return Bundle()
        }
        val binder: IBinder? = extras.getBinder(EXTRA_BINDER)
        if (binder == null) {
            Log.w(TAG, "SendBinder 里没有 binder")
            return Bundle()
        }
        Log.i(TAG, "收到框架推来的 IXposedService binder")
        // 保存代理并立刻同步一次（内部异步，不在框架的同步调用栈上回调框架）
        RemotePrefs.setService(binder, context)
        return Bundle()
    }

    /**
     * 只允许 root / system / 本应用调用（provider 是 exported 的，必须自己校验）
     */
    private fun isTrustedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        return uid == 0 || uid == Process.SYSTEM_UID || uid == Process.myUid()
    }
}
