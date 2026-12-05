package com.joker.fake.location.ui.main

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.Context
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.joker.fake.location.service.MockStateStore
import com.joker.fake.location.ui.PermissionUtil

/**
 * 「能不能模拟定位」的查询（从 `MainActivity` 拆出）。
 *
 * 两个问题都在这里回答：
 * 1. 当前应用是否被选成了「模拟位置信息应用」（AppOps + 独立探针 provider）；
 * 2. 系统里是否还残留着 mock 定位（服务被杀后 provider 留在 system_server 的情况）。
 *
 * @author Joker
 * @since 2025-07-12
 */
object MockCapability {

    private const val TAG = "MockCapability"

    /** 用于能力探测的临时 provider 名，不能与真实 provider 重名 */
    private const val PROBE_PROVIDER = "fake_location_probe"

    /** 探针结果缓存时长：只在 AppOps 给不出结论的 ROM 上才走到探针，仍然别每次都付两轮 binder */
    private const val PROBE_CACHE_MS = 10_000L

    /** 上次探针时间（elapsedRealtime），0 表示还没探过 */
    @Volatile
    private var sProbeCachedAt = 0L

    /** 上次探针结果 */
    @Volatile
    private var sProbeCachedResult = false

    /**
     * 判断手机是否把当前应用选成了「模拟位置信息应用」。
     *
     * 旧实现是 removeTestProvider(gps) → addTestProvider(gps) → setTestProviderEnabled →
     * removeTestProvider(gps)，既在主线程做 4 次 binder 调用，又会把正在运行的模拟短暂打断，
     * 结束时还留下一个被移除的 gps provider。现在改成：
     * 1. 先用 AppOps 无副作用查询；
     * 2. 只有 AppOps 给不出结论时，才用一个独立名字的探针 provider 做能力探测，
     *    绝不碰 gps / network。
     */
    @JvmStatic
    fun isMockAppSelected(context: Context?): Boolean {
        if (context == null) {
            return false
        }
        // 1. AppOps 检查（纯查询，无副作用）
        try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            if (appOps != null) {
                // 别再用 unsafeCheckOpNoThrow / unsafeCheckOpRawNoThrow：
                // 这两个 String 重载本身就是 API 29 引入的过渡 API，之后又在 API 36 被废弃，
                // 剩下的 int 重载需要 @hide 的 op code（第三方拿不到 OP_MOCK_LOCATION 常量）。
                // checkOpNoThrow(String, int, String) 至今未废弃，而且语义相同：
                // 都是走 AppOpsService.checkOperation + evalMode。
                // 它只在「检查的 uid 不是调用方自己且没有 UPDATE_APP_OPS_STATS」时抛
                // SecurityException —— 我们传的正是 Process.myUid()，不会触发；外层 try/catch 也兜得住。
                val mode = appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_MOCK_LOCATION,
                    Process.myUid(),
                    context.packageName
                )
                if (mode == AppOpsManager.MODE_ALLOWED) {
                    return true
                }
                if (mode == AppOpsManager.MODE_ERRORED || mode == AppOpsManager.MODE_IGNORED) {
                    return false
                }
                // MODE_DEFAULT：部分 ROM 不写 AppOps，继续做能力探测
            }
        } catch (e: Throwable) {
            Log.w(TAG, "isMockAppSelected: AppOps 查询失败，改用能力探测", e)
        }

        // 2. 能力探测。带短缓存：AppOps 恒为 MODE_DEFAULT 的 ROM 上，
        //    每次 onResume 都做一次「加 provider + 删 provider」两轮 binder 太贵。
        val now = SystemClock.elapsedRealtime()
        if (sProbeCachedAt != 0L && now - sProbeCachedAt < PROBE_CACHE_MS) {
            return sProbeCachedResult
        }
        val result = probeByTestProvider(context)
        sProbeCachedResult = result
        sProbeCachedAt = now
        return result
    }

    /**
     * 用一个独立名字的探针 provider 试一次，绝不碰 gps / network
     */
    private fun probeByTestProvider(context: Context): Boolean {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        val properties = ProviderProperties.Builder()
            .setHasNetworkRequirement(false)
            .setHasSatelliteRequirement(false)
            .setHasCellRequirement(false)
            .setHasMonetaryCost(false)
            .setHasAltitudeSupport(false)
            .setHasSpeedSupport(false)
            .setHasBearingSupport(false)
            .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
            .setAccuracy(ProviderProperties.ACCURACY_FINE)
            .build()
        var added = false
        try {
            locationManager.addTestProvider(PROBE_PROVIDER, properties, emptySet())
            added = true
            return true
        } catch (_: SecurityException) {
            Log.w(TAG, "isMockAppSelected: 没有模拟定位权限")
            return false
        } catch (e: Exception) {
            // provider 已存在等异常都说明具备权限
            Log.w(TAG, "isMockAppSelected: 探测异常，视为有权限: ${e.message}")
            return true
        } finally {
            // 只删掉本次真正加成功的那个探针：
            // 走到异常分支多半是「provider 已存在」，说明别的实例/线程正拿它探测，
            // 这里无条件删会把对方的探针一起干掉
            if (added) {
                try {
                    locationManager.removeTestProvider(PROBE_PROVIDER)
                } catch (e: Throwable) {
                    Log.w(TAG, "isMockAppSelected: 移除探针 provider 忽略异常: $e")
                }
            }
        }
    }

    /**
     * 系统当前是否还在返回 mock 定位（说明 provider 残留）。
     * `Location.isMock()` 需要 API 31+，正好是 minSdk。
     */
    @SuppressLint("MissingPermission") // 权限已在方法内用 PermissionUtil.isLocationGranted 校验
    @JvmStatic
    fun hasStaleMockLocation(context: Context?): Boolean {
        if (context == null) {
            return false
        }
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm == null || !PermissionUtil.isLocationGranted(context)) {
                return false
            }
            for (provider in MockStateStore.PROVIDERS) {
                val last = lm.getLastKnownLocation(provider)
                if (last != null && last.isMock) {
                    return true
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "hasStaleMockLocation 检测失败", e)
        }
        return false
    }
}
