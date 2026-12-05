package com.joker.fake.location

import android.app.Application
import com.amap.api.location.AMapLocationClient
import com.fuck.e.BuildConfig
import com.joker.fake.location.service.MockStateStore
import com.joker.fake.location.settings.AppSettings
import com.joker.fake.location.settings.Appearance
import com.joker.fake.location.utils.Alog
import com.joker.fake.location.utils.BackgroundExecutors
import com.joker.fake.location.utils.ToastUtil

/**
 * 全局 Application：初始化日志、屏幕尺寸缓存、Toast 工具，并做残留 provider 兜底清理
 *
 * @author Joker
 * @since 2021-03-03
 */
class FakeApplication : Application() {

    /**
     * 进程初始化：日志开关、屏幕尺寸缓存、Toast 工具、残留 provider 兜底清理
     */
    override fun onCreate() {
        super.onCreate()

        // 主题要在**任何 Activity 创建之前**套用：晚于 setContentView 的话，
        // 会先按系统默认明暗把界面建好、再按设置重建一次，用户能看到闪一下。
        // setDefaultNightMode 本身很轻（只是给 AppCompat 记一个默认值），放这里没有启动开销。
        Appearance.applyStored(this)

        // 高德定位 SDK 5.6.0 起是「合规版」：必须先声明隐私政策已展示、用户已同意，
        // 否则 startLocation() 不会返回任何结果（表现就是「定位失败」）。
        // app/libs 当前是 Location 6.2.0，这两行是必需项。
        AMapLocationClient.updatePrivacyShow(this, true, true)
        AMapLocationClient.updatePrivacyAgree(this, true)

        Alog.setDebug(BuildConfig.DEBUG)
        // 屏幕尺寸不再在启动时缓存（DisplayUtil 的 DIP_* 常量表已删除，布局一律用 @dimen）
        ToastUtil.init(this)
        // 进程被强杀时拿不到任何回调，provider 会残留在系统里顶替真实 GPS，
        // 导致别的应用（导航）里位置一直不动。这里在每次进程启动的最早时机兜底清理。
        // 但要注意：如果上次是「正在模拟中被杀」，刚重启的进程可能是 START_STICKY 拉起来的，
        // 那种情况必须保留运行标记与落盘坐标，等服务自己恢复；它的 initProviders() 会先清残留，
        // 这里抢先清理反而会把刚恢复的 provider 删掉。
        if (MockStateStore.hasUncleanShutdown(this) && MockStateStore.readMockTarget(this) == null) {
            MockStateStore.cleanStaleTestProviders(this)
            MockStateStore.clearUncleanShutdown(this)
            Alog.i("检测到上次未正常退出，已请求清理残留 provider")
        }

        // 首次启动补齐所有开关的默认值并推给框架：
        // 否则模块读到的 remote preferences 是空 map，永远回落到默认值。
        // 走共享执行器（不再每次冷启动裸起一个 Thread）
        val appContext = applicationContext
        BackgroundExecutors.execute { AppSettings.ensureDefaults(appContext) }
    }
}
