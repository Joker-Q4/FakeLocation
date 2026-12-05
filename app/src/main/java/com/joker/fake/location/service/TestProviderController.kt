package com.joker.fake.location.service

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.util.Log
import com.fuck.e.R

private const val TAG = "TestProviderController"

/**
 * GPS / NETWORK 两个 test provider 的增删与写入（从 [MockLocationService] 拆出）。
 *
 * 只负责「怎么把坐标写进系统」，不关心坐标从哪来 —— 由调用方通过 [LocationSource] 提供，
 * 这样模拟服务只需要管状态机，provider 的样板代码不再和它混在一起。
 *
 * @author Joker
 * @since 2025-07-12
 */
class TestProviderController(
    context: Context,
    /**
     * 写入串行化锁。
     *
     * 服务侧复用两个 [Location] 实例（省掉每秒 10 个短命对象），而 `setTestProviderLocation`
     * 是在调用期间才把对象 Parcel 化的：启动/重启时主线程的 `init()` 与"正在被取消的" tick
     * 线程可能同时持有同一个实例，两个线程各写一半字段就会拼出一组错坐标。
     * 把「填充 + 写入」放进同一个锁里即可，代价只有每秒 10 次无竞争的 monitor。
     *
     * 放在 `source` 之前是为了让调用方仍可用尾随 lambda 传 [LocationSource]。
     */
    private val writeLock: Any = Any(),
    private val source: LocationSource
) {

    /**
     * 坐标来源：由服务用当前 tick 算好的位置生成 [Location]
     */
    fun interface LocationSource {
        fun create(provider: String): Location
    }

    private val appContext: Context = context.applicationContext
    private val locationManager: LocationManager? =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    /** 上一次初始化失败的原因（可直接回显给用户） */
    @Volatile
    private var lastErrorOrNull: String? = null

    /**
     * 最近一次 [writeGps] 失败的原因。
     *
     * 原来写入失败直接 `return false`，什么都不留：服务连续失败 25 次停掉之后，
     * 用户和日志里只剩一句「模拟失效」，区分不了是没权限、provider 被移除，
     * 还是坐标参数非法。这里把原因存下来，由调用方在停止时一并上报。
     */
    @Volatile
    private var lastWriteErrorOrNull: String? = null

    /**
     * 最近一次初始化失败原因；成功时为 null
     */
    val lastError: String?
        get() = lastErrorOrNull

    /**
     * 最近一次 GPS 写入失败的原因（成功过也不清空，便于事后排查）
     */
    val lastWriteError: String?
        get() = lastWriteErrorOrNull

    /**
     * 建好两个 test provider，并各写一针初始坐标。
     *
     * @param recreate `true`（默认）：先移除再建，用于「用户点开始」这种从零开始的场景；
     *                 `false`：直接 add（已存在即复用）+ 启用 + 补一针，用于冻结自愈。
     *                 自愈时**不能**先删：删和建之间目标应用会短暂拿到真实定位，
     *                 而且它观察到的 provider 可用性会抖一下。
     * @return GPS provider 是否可用（GPS 是核心，网络 provider 失败不致命）
     */
    fun init(recreate: Boolean = true): Boolean {
        if (recreate) {
            removeAll()
        }

        val gpsAdded = addGps()
        val networkAdded = addNetwork()

        // 先打一针初始位置，避免刚启动时 provider 没数据
        if (gpsAdded) {
            writeGps()
        }
        if (networkAdded) {
            writeNetwork()
        }

        // 复用路径仍然失败：说明 provider 状态本身坏了（被别处删过 / 属性不一致），
        // 退回「先删后建」再试一次。recreate=true 时不会递归第二遍。
        if (!gpsAdded && !recreate) {
            return init(recreate = true)
        }
        return gpsAdded
    }

    /**
     * 写一次 GPS 坐标
     *
     * @return false 表示这次写入失败，调用方据此做自愈 / 停止
     */
    fun writeGps(): Boolean {
        val lm = locationManager
        if (lm == null) {
            lastWriteErrorOrNull = "LocationManager 不可用"
            return false
        }
        return try {
            synchronized(writeLock) {
                lm.setTestProviderLocation(
                    LocationManager.GPS_PROVIDER,
                    source.create(LocationManager.GPS_PROVIDER)
                )
            }
            true
        } catch (e: Exception) {
            val reason = "${e.javaClass.simpleName}: ${e.message}"
            // 200ms 一帧，只有原因变化时才落日志，避免 5 秒刷 25 条一样的
            if (reason != lastWriteErrorOrNull) {
                Log.w(TAG, "writeGps 失败: $reason")
                lastWriteErrorOrNull = reason
            }
            false
        }
    }

    /**
     * 写一次 NETWORK 坐标（失败只记日志：很多应用只读 GPS）
     */
    fun writeNetwork() {
        val lm = locationManager ?: return
        try {
            synchronized(writeLock) {
                lm.setTestProviderLocation(
                    LocationManager.NETWORK_PROVIDER,
                    source.create(LocationManager.NETWORK_PROVIDER)
                )
            }
        } catch (e: Throwable) {
            Log.w(TAG, "writeNetwork 忽略异常: $e")
        }
    }

    /**
     * 移除 GPS / NETWORK 两个 test provider，把定位交还给系统
     */
    fun removeAll() {
        val lm = locationManager ?: return
        for (providerName in MockStateStore.PROVIDERS) {
            try {
                lm.removeTestProvider(providerName)
                Log.i(TAG, "成功移除 provider: $providerName")
            } catch (e: Exception) {
                Log.i(TAG, "provider $providerName 已不存在或移除失败: ${e.message}")
            }
        }
    }

    /**
     * @return true 表示 GPS test provider 已就绪
     */
    private fun addGps(): Boolean {
        val lm = locationManager
        if (lm == null) {
            lastErrorOrNull = appContext.getString(R.string.service_error_no_location_service)
            return false
        }

        try {
            lm.addTestProvider(LocationManager.GPS_PROVIDER, gpsProperties(), emptySet())
            Log.i(TAG, "addGps: 添加 GPS provider 成功")
        } catch (e: SecurityException) {
            // 不是「模拟位置信息应用」时会走到这里
            Log.e(TAG, "addGps: 没有模拟定位权限", e)
            lastErrorOrNull = appContext.getString(R.string.service_error_no_permission)
            return false
        } catch (e: Exception) {
            if (isAlreadyExists(e)) {
                Log.w(TAG, "addGps: GPS provider 已存在，复用")
            } else {
                Log.e(TAG, "addGps: 添加 GPS provider 失败", e)
                lastErrorOrNull =
                    appContext.getString(R.string.service_error_add_provider, e.message)
                return false
            }
        }

        try {
            lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true)
            synchronized(writeLock) {
                lm.setTestProviderLocation(
                    LocationManager.GPS_PROVIDER,
                    source.create(LocationManager.GPS_PROVIDER)
                )
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "addGps: 设置 GPS provider 状态无权限", e)
            lastErrorOrNull = appContext.getString(R.string.service_error_no_permission)
            return false
        } catch (e: Exception) {
            Log.e(TAG, "addGps: 设置 GPS provider 状态失败", e)
            lastErrorOrNull =
                appContext.getString(R.string.service_error_enable_provider, e.message)
            return false
        }
        return true
    }

    /**
     * 网络 provider 失败不致命，只记录日志
     */
    private fun addNetwork(): Boolean {
        val lm = locationManager ?: return false

        try {
            lm.addTestProvider(LocationManager.NETWORK_PROVIDER, networkProperties(), emptySet())
            Log.i(TAG, "addNetwork: 添加 NETWORK provider 成功")
        } catch (e: Exception) {
            if (isAlreadyExists(e)) {
                Log.w(TAG, "addNetwork: NETWORK provider 已存在，复用")
            } else {
                Log.e(TAG, "addNetwork: NETWORK provider 不可用: ${e.message}")
                return false
            }
        }

        try {
            lm.setTestProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
            synchronized(writeLock) {
                lm.setTestProviderLocation(
                    LocationManager.NETWORK_PROVIDER,
                    source.create(LocationManager.NETWORK_PROVIDER)
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "addNetwork: 设置 NETWORK provider 状态失败", e)
        }
        return true
    }

    companion object {

        /**
         * GPS provider 的能力声明：需要卫星、支持海拔/速度/方向
         */
        private fun gpsProperties(): ProviderProperties =
            ProviderProperties.Builder()
                .setHasNetworkRequirement(false)
                .setHasSatelliteRequirement(true)
                .setHasCellRequirement(false)
                .setHasMonetaryCost(false)
                .setHasAltitudeSupport(true)
                .setHasSpeedSupport(true)
                .setHasBearingSupport(true)
                .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                .setAccuracy(ProviderProperties.ACCURACY_FINE)
                .build()

        /**
         * NETWORK provider 的能力声明：需要网络与基站、不支持卫星
         */
        private fun networkProperties(): ProviderProperties =
            ProviderProperties.Builder()
                .setHasNetworkRequirement(true)
                .setHasSatelliteRequirement(false)
                .setHasCellRequirement(true)
                .setHasMonetaryCost(false)
                .setHasAltitudeSupport(true)
                .setHasSpeedSupport(true)
                .setHasBearingSupport(true)
                .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                .setAccuracy(ProviderProperties.ACCURACY_FINE)
                .build()

        /**
         * 判断异常是不是「provider 已经存在」（说明此前已是模拟状态，可以直接复用）
         */
        private fun isAlreadyExists(e: Exception): Boolean {
            val message = e.message ?: return false
            return message.contains("already exists") || message.contains("已存在")
        }
    }
}
