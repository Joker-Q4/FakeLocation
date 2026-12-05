package com.joker.fake.location.settings

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.joker.fake.location.settings.RemotePrefs.PUSHER
import io.github.libxposed.service.HookedProcess
import io.github.libxposed.service.IXposedService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 把开关写进 **LSPosed 框架**（root 进程），而不是只写本应用自己的 SharedPreferences。
 *
 * 这是「本应用被杀掉之后，被 hook 的应用照样能读到开关」的关键。
 *
 * 通信走 libxposed 的 `interface` 模块里的 AIDL 契约 [IXposedService]：
 * 框架把 binder 推到本应用的 `content://<applicationId>.XposedService`（见
 * `XposedServiceProvider`），这里用 [IXposedService.Stub.asInterface] 转成接口，
 * 之后就是**普通方法调用** —— 没有事务码、没有手写 Parcel：
 *
 * - 写：`updateRemotePreferences(name, Bundle{clear,delete,put})`；
 * - 读：`requestRemotePreferences(name) → Bundle{"map": Map}`。
 *
 * 目标进程里的模块用 `XposedInterface.getRemotePreferences(name)` 读同一份，
 * **与本应用进程是否存活无关**。只写布尔开关（10 个 hook 项 + 位置漂移），不传任何用户数据。
 *
 * @author Joker
 * @since 2026-12-01
 */
object RemotePrefs {

    private const val TAG = "RemotePrefs"

    /** Bundle 里的三个约定字段（与框架侧编辑器一致） */
    private const val KEY_CLEAR = "clear"
    private const val KEY_DELETE = "delete"
    private const val KEY_PUT = "put"

    /** 框架服务代理；未连接时为 null */
    @Volatile
    private var sService: IXposedService? = null

    /** 连接时框架报的 API 版本；未连接为 0。查「已 Hook 进程」要先确认它 ≥ 102 */
    @Volatile
    private var sApiVersion: Int = 0

    /** 框架名 + 版本（如 `LSPosed 2.0.0`），仅用于状态展示；未连接为 null */
    @Volatile
    private var sFrameworkLabel: String? = null

    /** 推送用的单线程：binder 回调里不能阻塞，也不能在框架的同步调用栈上回调框架 */
    private val PUSHER: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "remote-prefs").apply { isDaemon = true }
    }

    /**
     * 查询用的单线程：`getRunningTargets()` 是同步 binder 调用，不能落到主线程。
     * 与 [PUSHER] 分开，避免查询把开关推送堵在队列后面。
     */
    private val QUERY: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "remote-query").apply { isDaemon = true }
    }

    /**
     * 框架服务是否已连接（仅用于日志与自检）
     */
    @JvmStatic
    fun isConnected(): Boolean = sService != null

    /**
     * 框架 API 版本（未连接为 0）
     */
    @JvmStatic
    fun apiVersion(): Int = sApiVersion

    /**
     * 框架名 + 版本，形如 `LSPosed 2.0.0`（未连接为 null）
     */
    @JvmStatic
    fun frameworkLabel(): String? = sFrameworkLabel

    /**
     * 框架把 `IXposedService` 的 binder 推过来了（由 `XposedServiceProvider` 调用）。
     *
     * 连上立刻同步一次，保证框架里是最新的值 —— 推送走异步，避免在框架的同步调用栈上回调框架。
     */
    @JvmStatic
    fun setService(binder: IBinder?, context: Context?) {
        if (binder == null) {
            return
        }
        val service = IXposedService.Stub.asInterface(binder)
        sService = service
        try {
            binder.linkToDeath({
                // 只清掉自己注册的那一个代理：中途换过 binder 的话，旧代理死亡不应影响新代理
                if (sService === service) {
                    sService = null
                    sApiVersion = 0
                    sFrameworkLabel = null
                }
                Log.i(TAG, "framework service died")
            }, 0)
            sApiVersion = service.apiVersion
            sFrameworkLabel = "${service.frameworkName} ${service.frameworkVersion}"
            Log.i(
                TAG,
                "framework connected: $sFrameworkLabel api=$sApiVersion"
            )
        } catch (e: RemoteException) {
            Log.w(TAG, "framework connected, 但读取框架信息失败: ${e.message}")
        }
        pushAllAsync(context)
    }

    /**
     * 查询「当前被本模块 Hook 的进程」（API 102 的 `getRunningTargets()`）。
     *
     * @param callback 结果回投在**后台线程**（调用方自己切主线程）；
     *                 `null` 表示未连接框架 / 框架 API 低于 102 / 查询失败
     */
    @JvmStatic
    fun queryRunningTargets(callback: (List<HookedProcess>?) -> Unit) {
        QUERY.execute {
            val targets = try {
                val service = sService
                if (service == null || sApiVersion < IXposedService.API_102) {
                    null
                } else {
                    service.runningTargets
                }
            } catch (e: Throwable) {
                Log.w(TAG, "queryRunningTargets failed: ${e.message}", e)
                null
            }
            // 诊断日志：连上了但列表为空时，光看 UI 分不清是「框架没数据」还是「我们解析错了」。
            // 这里把原始返回摊开 —— 条数 + 每条进程的状态，排查时一眼就能对上 LSPosed 自己的日志。
            Log.i(
                TAG,
                "queryRunningTargets: connected=${sService != null} api=$sApiVersion " +
                        "count=${targets?.size ?: "null"} detail=" +
                        (targets?.joinToString { "${it.processName}(pid=${it.pid},state=${it.state})" }
                            ?: "n/a")
            )
            callback(targets)
        }
    }

    /**
     * 模块的「激活」状态。
     *
     * 这里的「激活」是用户视角的：**框架连上了、而且至少勾了一个应用**，才算真的在工作。
     * 分开是因为两种未激活的处置方式完全不同：没连框架要去 LSPosed 里启用模块，
     * 作用域为空要去勾应用。
     */
    enum class Activation {
        /** 已连接框架且作用域非空 */
        ACTIVE,

        /** 没连上框架（模块没启用 / 框架没推 binder） */
        DISCONNECTED,

        /** 连上了，但一个应用都没勾 */
        NO_SCOPE
    }

    /**
     * 上一次查到的激活状态。
     *
     * 只为一件事服务：冷启动时首页那颗按钮**第一帧就显示对**。
     * 查询本身是异步的，如果等结果回来再改文案，按钮会先从「模块状态（…）」变成「模块未激活」，
     * 看上去像闪了一下。
     */
    @Volatile
    private var sLastActivation: Activation? = null

    /**
     * 上一次查到的激活状态（还没查过时为 null）
     */
    @JvmStatic
    fun lastActivation(): Activation? = sLastActivation

    /**
     * 判断模块是否已激活。结果回投在**后台线程**，调用方自己切主线程。
     *
     * 拿不到 `getScope`（老框架）时按 [Activation.ACTIVE] 处理 ——
     * 那种框架下无法判断作用域，不能反过来拦住用户。
     */
    @JvmStatic
    fun queryActivation(callback: (Activation) -> Unit) {
        QUERY.execute {
            val service = sService
            val state = if (service == null) {
                Activation.DISCONNECTED
            } else {
                val scope = try {
                    service.scope
                } catch (e: Throwable) {
                    Log.w(TAG, "queryActivation: getScope failed, assume active: ${e.message}")
                    null
                }
                when {
                    scope == null -> Activation.ACTIVE
                    scope.isEmpty() -> Activation.NO_SCOPE
                    else -> Activation.ACTIVE
                }
            }
            sLastActivation = state
            callback(state)
        }
    }

    /**
     * 查询模块的**应用作用域**（用户在 LSPosed 里勾选了哪些应用）。
     *
     * 和 [queryRunningTargets] 是两件事：
     * - scope 是配置，勾了就有，跟应用是否在运行无关；
     * - runningTargets 是运行时快照，只有「此刻活着且已注入」的进程才有。
     *
     * 界面上把两者交叉起来，才能回答「我勾了谁 / 谁真的在生效」。
     *
     * @param callback 结果回投在**后台线程**；`null` 表示未连接或框架不支持该方法
     */
    @JvmStatic
    fun queryScope(callback: (List<String>?) -> Unit) {
        QUERY.execute {
            val scope = try {
                val service = sService
                service?.scope
            } catch (e: Throwable) {
                // 老框架 / 框架方法签名变化都会走到这里，界面回退成「只显示运行中的进程」
                Log.w(TAG, "queryScope failed: ${e.message}")
                null
            }
            Log.i(
                TAG,
                "queryScope: connected=${sService != null} count=${scope?.size ?: "null"} " +
                        "scope=${scope?.joinToString() ?: "n/a"}"
            )
            callback(scope)
        }
    }

    /**
     * 异步把全部开关（10 个 hook 项 + 位置漂移）整体写进框架
     */
    @JvmStatic
    fun pushAllAsync(context: Context?) {
        if (context == null) {
            return
        }
        val appContext = context.applicationContext
        PUSHER.execute { pushAll(appContext) }
    }

    /**
     * 把全部开关整体写进框架（同步，只在后台线程调用）
     */
    @JvmStatic
    fun pushAll(context: Context?) {
        if (context == null) {
            return
        }
        val service = sService
        if (service == null) {
            Log.i(TAG, "push skipped: framework service not connected")
            return
        }
        val values = HashMap<String, Boolean>()
        for (toggle in HookToggle.entries) {
            values[toggle.key] = AppSettings.isToggleEnabled(context, toggle)
        }
        values[AppSettings.KEY_DRIFT] = AppSettings.isDriftEnabled(context)
        put(service, AppSettings.FILE, values)
    }

    /**
     * 写一整组布尔值：不清空、只覆盖这几个 key
     */
    @Suppress("SameParameterValue")
    private fun put(service: IXposedService, name: String, values: Map<String, Boolean>) {
        val payload = Bundle()
        payload.putBoolean(KEY_CLEAR, false)
        payload.putSerializable(KEY_DELETE, HashSet<String>())
        payload.putSerializable(KEY_PUT, HashMap(values))
        try {
            service.updateRemotePreferences(name, payload)
            Log.i(TAG, "push ok: $values")
        } catch (e: Throwable) {
            // 框架不支持 remote preferences、服务已死等，都只记录，不影响应用本身
            Log.w(TAG, "push failed: ${e.message}")
        }
    }
}
