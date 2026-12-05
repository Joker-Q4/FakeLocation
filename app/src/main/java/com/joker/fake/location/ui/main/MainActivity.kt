package com.joker.fake.location.ui.main

import android.content.Intent
import android.graphics.Typeface
import android.location.LocationManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.fuck.e.R
import com.fuck.e.databinding.ActivityMainBinding
import com.fuck.e.databinding.ItemToggleRowBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.gyf.immersionbar.ImmersionBar
import com.joker.fake.base.BaseActivity
import com.joker.fake.location.service.MockLocationService
import com.joker.fake.location.settings.AppSettings
import com.joker.fake.location.settings.Appearance
import com.joker.fake.location.settings.HookGroup
import com.joker.fake.location.settings.HookToggle
import com.joker.fake.location.settings.MapPickerPrefs
import com.joker.fake.location.settings.RemotePrefs
import com.joker.fake.location.settings.ThemeMode
import com.joker.fake.location.settings.ThemeTransition
import com.joker.fake.location.ui.PermissionUtil
import com.joker.fake.location.ui.dialog.LauncherIconDialog
import com.joker.fake.location.ui.dialog.MapPickerModeDialog
import com.joker.fake.location.ui.dialog.ModuleStateDialog
import com.joker.fake.location.ui.dialog.SavedLocationDialog
import com.joker.fake.location.ui.dialog.ThemeDialog
import com.joker.fake.location.ui.map.MapActivity
import com.joker.fake.location.ui.map.MapPickerMode
import com.joker.fake.location.ui.map.TileMapDialog
import com.joker.fake.location.ui.model.LocationModel
import com.joker.fake.location.utils.ToastUtil
import java.util.Locale

/**
 * 首页：选点、开关、模拟状态同步
 *
 * @author Joker
 * @since 2021-03-03
 */
class MainActivity : BaseActivity<ActivityMainBinding>(), View.OnClickListener {

    private lateinit var mainActivityViewModel: MainActivityViewModel

    /**
     * 供同包的 [HomeStatus] 访问绑定（基类的 binding 是 protected，出不了子类）。
     */
    val viewBinding: ActivityMainBinding
        get() = binding

    private companion object {
        /** 弹框是否显示中（转屏 / 分屏重建时恢复） */
        const val KEY_DIALOG_SHOWING = "saved_location_dialog_showing"

        /** 「模块状态」弹框是否显示中（同上，两个弹框各自独立恢复） */
        const val KEY_MODULE_DIALOG_SHOWING = "module_state_dialog_showing"

        /** 「桌面图标」弹框是否显示中（同上） */
        const val KEY_ICON_DIALOG_SHOWING = "launcher_icon_dialog_showing"

        /** 「主题」弹框是否显示中（同上） */
        const val KEY_THEME_DIALOG_SHOWING = "theme_dialog_showing"

        /**
         * 桌面图标切换后，把这段窗口内的 finish 视为「系统替我们关的」。
         * 实测系统在同一帧内就 finish，5 秒是给慢 ROM 留的余量。
         */
        const val SWITCH_FINISH_WINDOW_MS = 5_000L

        /**
         * 「Go Go Go」的防连点窗口。
         *
         * 连点会反复走 `startForegroundService` + 电池弹框，800ms 足够挡住手抖，
         * 又不至于影响「失败了立刻重试」的正常操作。
         */
        const val START_TAP_DEBOUNCE_MS = 800L

        /** 启动相关提示（未设模拟应用 / 没选位置 / 没权限 / 失败）的去抖窗口 */
        const val START_TOAST_DEBOUNCE_MS = 1_500L

        /**
         * 启动画面淡出时长（ms）。
         * 比首页入场动画的第一段稍长一点：让「启动画面先退、内容后浮上来」，
         * 两者同时结束会显得挤在一起。
         */
        const val SPLASH_EXIT_DURATION_MS = 260L

        /**
         * 启动画面淡出时的放大比例。
         * 不做缩小：缩小会像"缩回去"，放大 + 淡出更接近「画面被推开」。
         */
        const val SPLASH_EXIT_SCALE = 1.06f
    }

    private val locationList = ArrayList<LocationModel>()
    private var selectedId = -1L
    private lateinit var locationStore: LocationStore
    private var savedLocationDialog: SavedLocationDialog? = null

    /** 模块状态弹框：懒创建并复用，避免连点叠出多个窗口 */
    private var moduleStateDialog: ModuleStateDialog? = null

    /** 桌面图标弹框：同上 */
    private var launcherIconDialog: LauncherIconDialog? = null

    /** 主题弹框：同上 */
    private var themeDialog: ThemeDialog? = null

    /** 选点方式弹框：同上 */
    private var mapPickerModeDialog: MapPickerModeDialog? = null

    /**
     * 内嵌选点弹框。
     *
     * 不放进 onSaveInstanceState 的恢复列表：它内部握着自绘地图的实例状态（中心、缩放、
     * 已下载的瓦片引用），重建后恢复出来也只是个空地图停在默认点，反而比消失更让人困惑。
     * 用户在转屏后重新点一次「选择位置」，初始中心会从 [LocationStore] 的缓存里拿回来。
     */
    private var tileMapDialog: TileMapDialog? = null

    /** 上一次「Go Go Go」被接受的时间戳（`SystemClock.uptimeMillis()`），用于防连点 */
    private var lastStartTapAt = 0L

    /** 上一次弹出启动相关提示的时间戳，用于 Toast 去抖 */
    private var lastStartToastAt = 0L

    /**
     * 最近一次桌面图标切换成功的时刻（`SystemClock.elapsedRealtime()`），0 表示没切过。
     *
     * 切换会把「当前这个 alias」设为 DISABLED。正常机型上正在运行的 Activity 不受影响
     * （它的组件是 MainActivity，alias 只是入口），但个别 ROM 会顺手把它 finish 掉；
     * 那种 finish 的 `isFinishing()` 也是 true，会被 onDestroy 当成「用户主动退出」
     * 而去停掉模拟服务。
     *
     * 这里记时间而不是记布尔：有的 ROM 不 finish（只是重建），布尔会一直挂着 true，
     * 之后用户正常退出也停不掉服务；时间窗只覆盖「系统替我们 finish」那一下。
     */
    private var launcherIconSwitchedAt = 0L

    /**
     * 地图页正在启动中（挡住连点）。状态放 ViewModel：转屏 / 分屏重建后不丢，
     * 否则重建瞬间标记归 false，用户再点一次会拉起第二个地图页。
     */
    private var mapActivityLaunching: Boolean
        get() = mainActivityViewModel.mapActivityLaunching
        set(value) {
            mainActivityViewModel.mapActivityLaunching = value
        }

    /**
     * 地图选点结果。
     *
     * 用 [ActivityResultLauncher] 取代已废弃的
     * `startActivityForResult(int, int)` / `onActivityResult(...)`：
     * 老 API 在配置变更、多窗口或进程被回收后重建时可能收不到结果，
     * 而且 requestCode 是全局魔法数字，容易被别的页面撞上。
     *
     * 必须在字段初始化阶段注册（早于 `onCreate`），
     * 否则 Activity 已经 STARTED，注册会直接抛异常。
     */
    private val pickLocationLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            handlePickLocationResult(result)
        }

    /**
     * 模拟状态回调：由 MockLocationService 在任意线程触发，统一切回主线程刷新 UI
     */
    private val stateCallback = MockLocationService.StateCallback { running, message ->
        runOnUiThread {
            updateMockStatus(running)
            if (message != null && !running) {
                ToastUtil.show(message)
            }
        }
    }

    /**
     * 创建 ViewModel（首页状态都在里面）
     */
    override fun initViewModel() {
        mainActivityViewModel = getActivityViewModel(MainActivityViewModel::class.java)
    }

    /**
     * ViewBinding 入口
     */
    override fun onCreateBinding(inflater: LayoutInflater): ActivityMainBinding =
        ActivityMainBinding.inflate(inflater)

    /**
     * 判断手机是否把当前应用选成了「模拟位置信息应用」
     */
    fun isMockSwitchOn(): Boolean = MockCapability.isMockAppSelected(this)

    /**
     * 初始化 ViewModel 绑定的控件、开关、状态回调，并与服务的真实状态对齐
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在 super.onCreate() 之前：重建时新窗口的第一帧画的是 windowBackground，
        // 换成旧界面快照才不会有「闪一下纯色」的观感（见 ThemeTransition）
        ThemeTransition.applyWindowBackground(this)
        super.onCreate(savedInstanceState)

        // 原 DataBinding 表达式（toolBar.title / onClick / 3 个 TextView）改为代码绑定。
        // 必须排在 play() 之前：首次启动（没有快照）时 play() 会**立刻**回调
        // initAfterThemeTransition，那里要用 locationStore，晚一步就是
        // "lateinit property locationStore has not been initialized"。
        locationStore = LocationStore(this)
        setupViews()

        // 这两个是**快路径**：loadLocationList 命中 LocationStore 的内存缓存（不读盘、不解析 JSON），
        // updateSelectedInfo 只更新卡片上的两行字。放回 onCreate 同步执行，
        // 保证动画一开始"当前选中"就已经有内容 —— 之前把它们一起延后，
        // 动画结束时列表才填进来，看起来就是「列表又初始化了一遍」。
        loadLocationList()
        updateSelectedInfo()

        // 先把覆盖层挂上（旧界面快照），再立刻把新界面的内容全部补齐。
        //
        // 顺序是这样想的：play() 一挂上，屏幕就被旧界面盖住了，所以后面这段初始化
        // 用户看不见 —— 但这不等于可以延后。只要把初始化推到动画**结束之后**，
        // 圆弧擦开的那一瞬新界面还是空壳，接着内容才「补」进来，看起来就是
        // 「中间的内容重新加载了一次」。
        // 现在改成：初始化紧跟 play() 同步跑完，动画第一帧就已经是完整的新界面，
        // 代价只是动画开头几帧和初始化抢一下主线程（被快照盖着，看不出来）。
        ThemeTransition.play(this)
        initAfterThemeTransition()

        // 必须尽早注册：splash 一旦退出，监听器就再也收不到回调
        setupSplashExit()

        // 转屏 / 分屏重建：把之前开着的弹框恢复出来
        if (savedInstanceState?.getBoolean(KEY_DIALOG_SHOWING) == true) {
            showSavedLocationDialog()
        }
        if (savedInstanceState?.getBoolean(KEY_MODULE_DIALOG_SHOWING) == true) {
            showModuleStateDialog()
        }
        if (savedInstanceState?.getBoolean(KEY_ICON_DIALOG_SHOWING) == true) {
            showLauncherIconDialog()
        }
        if (savedInstanceState?.getBoolean(KEY_THEME_DIALOG_SHOWING) == true) {
            showThemeDialog()
        }
    }

    /**
     * 主题切换动画结束后再跑的那部分初始化。
     *
     * 从 `onCreate` 里拆出来是为了给圆弧动画腾出主线程：`loadLocationList`（读 SharedPreferences +
     * 重建列表）、`setupSwitches`（按 HookToggle 表 inflate 10 行 hook 开关，加漂移共 11 行）
     * 这些都是同步的重活，跑在动画的 460ms 里就会把帧挤掉 —— 表现是动画末尾明显一顿。
     *
     * 这段时间里新界面整块被旧界面快照盖着，用户看不到任何中间状态，延后填充没有视觉代价。
     * 不是主题切换引起的重建（首次启动 / 转屏）时 `ThemeTransition.isPlaying` 为 false，
     * 这条路径会在 `onCreate` 里被同步调用，行为和原来一致。
     */
    private fun initAfterThemeTransition() {
        applyBottomInset()
        updateBatteryHint()
        setupSwitches()

        // 注册模拟状态回调，并与服务的真实状态对齐（例如转屏重建后）
        MockLocationService.addStateCallback(stateCallback)
        updateMockStatus(MockLocationService.isRunning())
    }

    /**
     * 定制启动画面（Android 12+ SplashScreen）的退出动画。
     *
     * 启动画面本身是系统画的：底色取主题的 `windowSplashScreenBackground`，
     * 图标取**启动组件自己**的 icon（也就是当前那个 activity-alias —— 伪装成日历/计算器时，
     * 启动画面跟着变，不会露出默认定位针），并且会一直显示到首页第一帧绘制完成，
     * 所以不需要自己维护「加载中」的中间页。
     *
     * 系统默认的退出是「瞬间消失」，和首页的错开入场接在一起很生硬；
     * 这里换成「淡出 + 轻微放大」，结束时再摘掉 splash 的窗口。
     *
     * 只有冷启动拿得到 `splashScreen`；转屏、从后台回到前台都是 null，直接跳过。
     */
    private fun setupSplashExit() {
        val splash = splashScreen
        // 回调拿到的是 SplashScreenView（FrameLayout 子类，自带 remove()）。
        // API 31 上是 SplashScreenViewProvider#getView()，SDK 37 直接给 View —— 这里按实际类型用。
        splash.setOnExitAnimationListener { splashView ->
            splashView.animate()
                .alpha(0f)
                .scaleX(SPLASH_EXIT_SCALE)
                .scaleY(SPLASH_EXIT_SCALE)
                .setDuration(SPLASH_EXIT_DURATION_MS)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { splashView.remove() }
                .start()
        }
    }

    /**
     * 绑定顶栏、沉浸式状态栏与三个 TextView。
     *
     * 全部走 ViewBinding（`binding.toolBar` 是 include 进来的 `ItemToolbarBinding`）：
     * 布局里删了 id 会直接编译不过，而不是运行时拿到 null。
     */
    private fun setupViews() {
        binding.toolBar.tbTitle.setText(R.string.app_name)

        // 按钮文案先用上次查到的状态铺好，避免冷启动时「正常文案 → 模块未激活」闪一下；
        // 随后 onResume 的异步校准会把它修正到最新值。
        RemotePrefs.lastActivation()?.let { updateModuleStateButton(it) }

        // 顶栏右侧的三点菜单：主题 / 桌面图标。
        // 用 Toolbar.inflateMenu 而不是 Activity 的 onCreateOptionsMenu：
        // 主题是 Theme.Material3.DayNight.NoActionBar，Activity 级菜单没有 ActionBar 承载。
        binding.toolBar.root.inflateMenu(R.menu.menu_main)
        binding.toolBar.root.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_map_picker -> {
                    showMapPickerModeDialog()
                    true
                }

                R.id.action_appearance -> {
                    showThemeDialog()
                    true
                }

                R.id.action_launcher_icon -> {
                    showLauncherIconDialog()
                    true
                }

                else -> false
            }
        }

        ImmersionBar.with(this)
            .keyboardEnable(false)
            .titleBar(binding.toolBar.root)
            // 顶栏融进页面：状态栏图标要和页面底色反着来。
            // 浅色页面要深色图标（true），深色页面要浅色图标（false），
            // 跟随系统模式下这两种都会出现，所以必须按当前生效配置判断，
            // 不能写死 true（那样深色下会变成白底白字，看不出来）。
            .statusBarDarkFont(!Appearance.isNight(this))
            .init()

        mainActivityViewModel.selectedAddress.observe(this) { text ->
            if (text != null) {
                binding.tvAddress.text = text
            }
        }
        mainActivityViewModel.selectedCoords.observe(this) { text ->
            if (text != null) {
                binding.tvCoords.text = text
            }
        }
        // 未选位置时把地址降级成「16sp / 常规 / 次要色」：
        // 否则一张空卡片里最抢眼的是一句「未选择位置」，而真正的地址反而要靠边站
        mainActivityViewModel.hasSelection.observe(this) { has ->
            binding.tvAddress.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (has) R.color.md_on_surface else R.color.md_on_surface_variant
                )
            )
            binding.tvAddress.textSize = if (has) 22f else 16f
            binding.tvAddress.typeface =
                if (has) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            // 没坐标就别留一行空行：既省高度，也不会让人以为那里该有数字
            binding.tvCoords.isVisible = has
        }
        mainActivityViewModel.mockStatus.observe(this) { text ->
            if (text != null) {
                binding.tvStatus.text = text
            }
        }
    }

    /**
     * 页面上的开关：绑定初始值 + 变更即保存（不弹框）。
     *
     * 漂移由服务每 tick 读取配置，改完立刻生效；
     * hook 开关改动后走 3 秒一轮的后台刷新，不需要重启目标应用（hook 体只读内存里的开关）。
     */
    private fun setupSwitches() {
        // 位置漂移：纯功能性开关，不涉及 hook，改完下一帧就生效
        binding.swDrift.isChecked = AppSettings.isDriftEnabled(this)
        binding.swDrift.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setBool(this, AppSettings.KEY_DRIFT, isChecked)
        }

        bindToggleGroup(binding.containerDev, HookGroup.DEVELOPER)
        bindToggleGroup(binding.containerUsb, HookGroup.USB)
        bindToggleGroup(binding.containerMock, HookGroup.MOCK)
    }

    /**
     * 按 [HookToggle] 表生成一组开关行。
     *
     * 开关项集中定义在 `settings/HookToggle.kt`，这里只负责渲染，
     * 以后加一个新 hook 点不需要再动布局和这段代码。
     */
    private fun bindToggleGroup(container: LinearLayout, group: HookGroup) {
        val inflater = LayoutInflater.from(this)
        for (toggle in HookToggle.of(group)) {
            val row = ItemToggleRowBinding.inflate(inflater, container, false)
            row.tvToggleTitle.setText(toggle.titleRes)
            row.swToggle.isChecked = AppSettings.isToggleEnabled(this, toggle)
            row.swToggle.setOnCheckedChangeListener { _, isChecked ->
                // 不弹提示：开关自己就在屏幕上（开/关一目了然），
                // 以前那句「已保存，约 3 秒生效」每拨一次就弹一条，纯噪音。
                AppSettings.setToggle(this, toggle, isChecked)
            }
            // 整行可点：只让开关本身响应的话，用户点左边的文字没有任何反应。
            // 开关自己是 clickable 的，点它不会冒泡到这里，所以不会双触发。
            row.root.setOnClickListener { row.swToggle.toggle() }
            container.addView(row.root)
        }
    }

    /**
     * 回到前台：刷新电池提示与模拟状态（服务可能已被系统杀掉）
     */
    override fun onResume() {
        super.onResume()
        // 从地图页/设置页回来时复位「启动中」标记
        mapActivityLaunching = false
        updateBatteryHint()
        // 每次回到前台都用系统真实状态校准一次（服务被杀、provider 残留都能发现）
        syncMockStateFromSystem()
        // 顺便校准「模块状态」按钮：用户可能刚在 LSPosed 里勾了应用再切回来
        refreshModuleStateButton()
    }

    /**
     * 从偏好里加载位置列表与选中项
     */
    private fun loadLocationList() {
        locationList.clear()
        locationList.addAll(locationStore.load())
        selectedId = locationStore.loadSelectedId(locationList)
    }

    /**
     * 保存位置列表
     */
    private fun saveLocationList() {
        locationStore.save(locationList)
    }

    /**
     * 根据 id 查找位置
     */
    private fun findLocationById(id: Long): LocationModel? =
        LocationStore.findById(locationList, id)

    /**
     * 选中某个位置
     */
    private fun selectLocation(model: LocationModel) {
        selectedId = model.id
        locationStore.saveSelectedId(selectedId)
        updateSelectedInfo()
    }

    /**
     * 更新选中位置的显示信息
     */
    private fun updateSelectedInfo() {
        val selected = if (selectedId != -1L) findLocationById(selectedId) else null
        mainActivityViewModel.hasSelection.value = selected != null
        if (selected != null) {
            mainActivityViewModel.selectedAddress.value = selected.address
            mainActivityViewModel.selectedCoords.value = String.format(
                Locale.US, "%.6f, %.6f", selected.latitude, selected.longitude
            )
        } else {
            mainActivityViewModel.selectedAddress.value = getString(R.string.home_selected_none)
            // 不再往坐标行塞「请从列表中选择或添加位置」：
            // 那句话和下面「选择位置」按钮说的是同一件事，而坐标行本身是等宽的数值样式，
            // 空态下显示一句中文提示既重复又格格不入 —— 空态直接把这行藏掉（见 hasSelection 观察者）。
            mainActivityViewModel.selectedCoords.value = ""
        }
    }

    /**
     * 更新模拟状态显示
     */
    private fun updateMockStatus(isRunning: Boolean) {
        HomeStatus.update(this, mainActivityViewModel, isRunning)
    }

    /**
     * 用系统里的真实情况校准 UI 状态
     */
    private fun syncMockStateFromSystem() {
        HomeStatus.syncFromSystem(this, mainActivityViewModel)
    }

    /**
     * 停止模拟：服务在不在都要做，顺手强制清掉残留 provider
     */
    private fun stopMockAndCleanup() {
        HomeStatus.stopAndCleanup(this, mainActivityViewModel)
    }

    /**
     * 给底部操作栏加导航栏安全区内边距。
     * targetSdk 37 在 Android 15+ 是强制 edge-to-edge，不加的话按钮会被手势条盖住。
     */
    private fun applyBottomInset() {
        val bottomBar = binding.bottomBar
        val basePaddingBottom = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { v, insets ->
            val navigationBars: Insets =
                insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(
                v.paddingLeft,
                v.paddingTop,
                v.paddingRight,
                basePaddingBottom + navigationBars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(bottomBar)
    }

    /**
     * 显示已保存位置列表弹框
     */
    private fun showSavedLocationDialog() {
        savedLocationDialog?.dismiss()

        val dialog = SavedLocationDialog(this, locationList, selectedId)
        savedLocationDialog = dialog
        dialog.setOnItemClickListener { model ->
            selectLocation(model)
            savedLocationDialog?.refreshList(selectedId)
        }
        dialog.setOnDeleteSelectedListener { ids ->
            // 批量删除
            for (id in ids) {
                val model = findLocationById(id)
                if (model != null) {
                    locationList.remove(model)
                }
            }
            saveLocationList()

            // 如果当前选中项被删了，清除选中
            if (ids.contains(selectedId)) {
                selectedId = -1
                locationStore.saveSelectedId(-1)
            }
            updateSelectedInfo()

            savedLocationDialog?.refreshList(selectedId)
        }
        dialog.setOnAddNewListener { openLocationPicker() }
        dialog.show()
    }

    /**
     * 打开「模块状态」弹框：列出你在 LSPosed 里勾选的应用（模块作用域）。
     *
     * **未激活什么都不做**：按钮上已经写着「模块未激活」，点它既不弹框也不弹提示 ——
     * 状态本身已经表达清楚了，再解释一遍只是噪音。
     *
     * 复用同一个实例，连点只会「再刷一次」，不会叠出多个窗口。
     */
    private fun showModuleStateDialog() {
        RemotePrefs.queryActivation { state ->
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    return@runOnUiThread
                }
                // 顺手把按钮文案对齐到最新状态（用户可能刚在 LSPosed 里改过作用域）
                updateModuleStateButton(state)
                if (state != RemotePrefs.Activation.ACTIVE) {
                    return@runOnUiThread
                }
                val dialog = moduleStateDialog ?: ModuleStateDialog(this)
                    .also { moduleStateDialog = it }
                dialog.show()
            }
        }
    }

    /**
     * 按激活状态刷新首页那颗「模块状态」按钮的文案。
     *
     * 未激活时按钮直接写「模块未激活」，不需要点开才知道，也没有任何点击反馈。
     */
    private fun updateModuleStateButton(state: RemotePrefs.Activation) {
        binding.btnModuleState.setText(
            if (state == RemotePrefs.Activation.ACTIVE) {
                R.string.home_action_module_state
            } else {
                R.string.home_action_module_state_inactive
            }
        )
    }

    /**
     * 回到前台时校准按钮上的激活状态（用户可能刚在 LSPosed 里勾了应用）
     */
    private fun refreshModuleStateButton() {
        RemotePrefs.queryActivation { state ->
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    updateModuleStateButton(state)
                }
            }
        }
    }

    /**
     * 打开「选点方式」弹框（打开地图页 / 内嵌弹框）。
     *
     * 换完立刻生效：下一次点「选择位置」就走新的那条路。
     * 不弹 Toast 说「已保存」—— 勾已经落在新的一行上了，再补一条只是噪音
     * （和开关那批保持同一条规则：控件状态自己会说话）。
     */
    private fun showMapPickerModeDialog() {
        val dialog = mapPickerModeDialog ?: MapPickerModeDialog(this) { mode ->
            applyMapPickerMode(mode)
        }.also { mapPickerModeDialog = it }
        dialog.show()
    }

    /**
     * 写入选点方式并关弹框
     */
    private fun applyMapPickerMode(mode: MapPickerMode) {
        MapPickerPrefs.setMode(this, mode)
        mapPickerModeDialog?.dismiss()
    }

    /**
     * 打开「主题」弹框（浅色 / 深色 / 跟随系统）。
     */
    private fun showThemeDialog() {
        val dialog = themeDialog ?: ThemeDialog(this) { mode ->
            applyTheme(mode)
        }.also { themeDialog = it }
        dialog.show()
    }

    /**
     * 应用主题模式。
     *
     * 只做两件事：写盘 + 关弹框。真正的换肤由
     * `AppCompatDelegate.setDefaultNightMode` 触发 —— 它会重建当前 Activity，
     * 这里再手动 `recreate()` 就会连重建两次（用户会看到闪两下）。
     *
     * 重建走的是正常生命周期：`isChangingConfigurations` 为 true，
     * 所以 onDestroy 里「用户主动退出才停模拟」的判断不会误伤正在跑的服务。
     */
    private fun applyTheme(mode: ThemeMode) {
        // 顺序很关键：**先抓快照、再收弹框**。
        // 抓快照时弹框还开着（界面被它的 scrim 压暗），快照拿到的就是用户此刻眼前的这一帧；
        // 如果先 dismiss 再抓，快照是「变亮之后的界面」，而用户从「暗」直接跳到「亮」，
        // 那一下亮度突变就会读成「闪」。
        // 现在整条链路的每一帧都是同一个画面：点击前的样子 → 重建 → 圆弧擦开 → 露出新界面。
        ThemeTransition.capture(this)
        // 收弹框：否则重建时 onSaveInstanceState 会把"弹框正开着"带过去，
        // 新界面一打开又弹出来，用户会以为没生效
        themeDialog?.dismiss()
        Appearance.setMode(this, mode)
    }

    /**
     * 打开「桌面图标」弹框。
     *
     * 与模块状态弹框一样懒创建复用：连点只会刷新勾选，不会叠窗口。
     */
    private fun showLauncherIconDialog() {
        val dialog = launcherIconDialog ?: LauncherIconDialog(this) { icon ->
            applyLauncherIcon(icon)
        }.also { launcherIconDialog = it }
        dialog.show()
    }

    /**
     * 执行图标切换并把结果反馈给用户。
     *
     * 切换成功就关掉弹框（勾选已经没意义了，桌面上立刻能看到新图标）；
     * 失败则保留弹框，让用户还能选回原来的样式 —— 失败通常是 ROM 拦截了组件启停，
     * 此时应用内部的设置状态没有变化，不会出现「以为切了其实没切」的半截状态。
     */
    private fun applyLauncherIcon(icon: LauncherIcon) {
        if (LauncherIconSwitcher.current(this) == icon) {
            launcherIconDialog?.dismiss()
            return
        }
        val ok = LauncherIconSwitcher.apply(this, icon)
        if (ok) {
            // 先记时刻再弹提示：禁用 alias 之后系统会立刻 finish 掉本 Activity，
            // onDestroy 可能就在下一帧
            launcherIconSwitchedAt = SystemClock.elapsedRealtime()
            ToastUtil.show(
                getString(
                    R.string.launcher_icon_toast_switched,
                    getString(icon.titleRes)
                )
            )
            launcherIconDialog?.dismiss()
        } else {
            ToastUtil.show(getString(R.string.launcher_icon_toast_failed, getString(icon.titleRes)))
        }
    }

    /**
     * 按「选点方式」分流：打开地图页，还是就地弹内嵌瓦片地图。
     *
     * 两个入口都在这里（首页「选择位置」→ 已保存列表弹框 → 「从地图添加新位置」），
     * 所以分流只写一次，别再往调用链上游各写一遍。
     */
    private fun openLocationPicker() {
        when (MapPickerPrefs.mode(this)) {
            MapPickerMode.FULL_PAGE -> openMapForResult()
            MapPickerMode.TILE_DIALOG -> showTileMapPicker()
        }
    }

    /**
     * 内嵌选点弹框：**不需要高德 Key**。
     *
     * 复用同一个实例：连点「从地图添加新位置」不会叠出两层弹框
     * （它只在关闭时同步回调，所以这里不会出现「回调早于 dismiss」的问题）。
     */
    private fun showTileMapPicker() {
        val current = if (selectedId != -1L) findLocationById(selectedId) else null
        val dialog = tileMapDialog ?: TileMapDialog(
            this,
            current?.latitude,
            current?.longitude,
            current?.address
        ).also {
            it.setOnPickedListener { address, latitude, longitude ->
                addPickedLocation(address, latitude, longitude)
            }
            tileMapDialog = it
        }
        dialog.show()
    }

    /**
     * 内嵌弹框选完点：落库、刷新、回填，然后重开列表弹框
     */
    private fun addPickedLocation(address: String, latitude: Double, longitude: Double) {
        val model = LocationModel(address, latitude, longitude)
        locationList.add(model)
        saveLocationList()
        selectLocation(model)
        showSavedLocationDialog()
    }

    /**
     * 打开地图选点页。
     * MapActivity 在清单里是 launchMode=singleTop，任务栈里只会有一个实例；
     * 这里再挡一次连点：Activity 启动的一瞬间 launchMode 的复用可能还没生效。
     */
    private fun openMapForResult() {
        if (mapActivityLaunching) {
            Log.d(tag, "地图页正在打开，忽略重复点击")
            return
        }
        mapActivityLaunching = true

        val intent = Intent(this, MapActivity::class.java)
        // 把当前选中位置带进地图页，让它一打开就落在熟悉的位置，不用等 GPS
        val current = if (selectedId != -1L) findLocationById(selectedId) else null
        if (current != null) {
            intent.putExtra(MapActivity.EXTRA_LATITUDE, current.latitude)
            intent.putExtra(MapActivity.EXTRA_LONGITUDE, current.longitude)
        }
        try {
            pickLocationLauncher.launch(intent)
        } catch (e: Exception) {
            mapActivityLaunching = false
            Log.e(tag, "打开地图页失败", e)
            ToastUtil.show(getString(R.string.home_toast_map_open_failed, e.javaClass.simpleName))
        }
    }

    /**
     * 刷新「电池策略」按钮上的状态文案
     */
    private fun updateBatteryHint() {
        binding.whiteBattery.text = if (HomeStatus.isIgnoringOptimizations(this)) {
            getString(R.string.home_battery_granted)
        } else {
            getString(R.string.home_action_battery)
        }
    }

    /**
     * 电池策略只做「提示一次 + 一键去设置」，不再强制拦截。
     *
     * 之前一直弹的原因有两个：
     * 1. 只要 AOSP 白名单没命中就直接 return，用户改了 ROM 自带的「无限制」也过不去；
     * 2. 每次点开始都重新检查并再拉一次设置页，没有「不再提示」的出口。
     * 现在任何一次用户选择都会记住，最多只弹一次；之后想改随时点首页那个按钮。
     */
    private fun ensureBatteryPolicyThenStart() {
        if (HomeStatus.isIgnoringOptimizations(this) ||
            HomeStatus.isPromptDisabled(this)
        ) {
            startMockWithSelected()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.battery_dialog_title)
            .setMessage(R.string.battery_dialog_message)
            .setPositiveButton(R.string.battery_dialog_go_settings) { _, _ ->
                HomeStatus.markPromptHandled(this)
                HomeStatus.openBatterySettings(this)
            }
            .setNegativeButton(R.string.battery_dialog_start_anyway) { _, _ ->
                HomeStatus.markPromptHandled(this)
                startMockWithSelected()
            }
            .show()
    }

    /**
     * 正式启动模拟：依次校验选中位置 / 定位权限 / 模拟位置应用，再拉起前台服务
     */
    private fun startMockWithSelected() {
        val locationManager =
            getSystemService(LOCATION_SERVICE) as? LocationManager
        if (locationManager == null || !isMockSwitchOn()) {
            showStartToast(getString(R.string.home_toast_mock_app))
            return
        }

        val selected = if (selectedId != -1L) findLocationById(selectedId) else null
        if (selected == null) {
            showStartToast(getString(R.string.home_toast_pick_first))
            return
        }

        // 前台服务类型是 specialUse（不是 location），这里要定位权限的原因在于业务本身：
        // 没有定位权限时 addTestProvider / setTestProviderLocation 会抛 SecurityException，
        // 服务起来也只会立刻失败退出，不如在入口就拦住并说明原因
        if (!hasLocationPermission()) {
            showStartToast(getString(R.string.home_toast_need_location_permission))
            return
        }

        // 启动成功给一条提示。
        //
        // 之前这里删过这条 Toast，理由是「状态卡会变成『模拟中…』、前台服务还有常驻通知」。
        // 实际用下来不行：状态卡在页面底部，点完按钮后如果视线还在按钮上，很难注意到那里
        // 变了；而「点了没反应」是最容易让人以为应用坏了的体验。
        // 现在走 showStartToast，和失败提示共用 1.5s 去抖窗口，连点不会堆一串。
        val startMockServiceIntent = Intent(this, MockLocationService::class.java)
        val bundle = Bundle()
        bundle.putDouble("LATITUDE", selected.latitude)
        bundle.putDouble("LONGITUDE", selected.longitude)
        bundle.putBoolean("MOCK", true)
        startMockServiceIntent.putExtra(MockLocationService.INPUT_KEY, bundle)
        try {
            startForegroundService(startMockServiceIntent)
            showStartToast(getString(R.string.home_toast_starting))
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException 等
            Log.e(tag, "startForegroundService error", e)
            showStartToast(getString(R.string.home_toast_start_failed, e.javaClass.simpleName))
            updateMockStatus(false)
        }
    }

    /**
     * 是否已授予定位权限（addTestProvider / setTestProviderLocation 的前置条件）。
     * 精确或粗略任一授予即可，判断统一走 XXPermissions，避免和申请路径不一致
     */
    private fun hasLocationPermission(): Boolean = PermissionUtil.isLocationGranted(this)

    /**
     * 页面点击分发：电池白名单 / 选择位置 / 开始 / 停止
     */
    override fun onClick(v: View) {
        when (v.id) {
            R.id.white_battery -> HomeStatus.openBatterySettings(this)
            R.id.btn_module_state -> showModuleStateDialog()
            R.id.btn_select -> showSavedLocationDialog()
            R.id.start -> {
                // 连点「Go Go Go」的防护分两层：
                // 1. 这里挡住 800ms 内的重复点击 —— 否则会反复 startForegroundService
                //    （服务重复启动 + 电池弹框重复弹）；
                // 2. 真正要提示的时候再走 showStartToast，同类文案 1.5s 内只弹一条。
                val now = SystemClock.uptimeMillis()
                if (now - lastStartTapAt < START_TAP_DEBOUNCE_MS) {
                    return
                }
                lastStartTapAt = now
                ensureBatteryPolicyThenStart()
            }
            // 停止永远可用：即使服务已经不在了，也要把残留 provider 清掉
            R.id.stop -> stopMockAndCleanup()
        }
    }

    /**
     * 启动流程里的提示（未设模拟应用 / 没选位置 / 没定位权限 / 启动失败）。
     *
     * 去抖：这几个分支都是「点一次弹一条」，连点时同样的文案会排队播好几秒。
     * 和 [HomeStatus] 里停止提示的窗口保持一致（1.5s）。
     */
    private fun showStartToast(text: CharSequence) {
        val now = SystemClock.uptimeMillis()
        if (now - lastStartToastAt < START_TOAST_DEBOUNCE_MS) {
            return
        }
        lastStartToastAt = now
        ToastUtil.show(text)
    }

    /**
     * 注销状态回调，避免服务持有已销毁的 Activity。
     *
     * 只有**用户主动退出**（按返回键 finish）才停止模拟服务：
     * 之前这里是「只要不是配置变更就 stopService」，于是开发者选项里的「不保留活动」、
     * 系统低内存回收、分屏/多窗口切换这些被动销毁也会把模拟掐断 ——
     * 而 START_STICKY 恢复、落盘坐标、看门狗这一整套逻辑正是为「进程被杀还能继续」准备的，
     * 两者直接矛盾，用户感知就是「莫名其妙自己停了」。
     *
     * `isFinishing()` 能把这两种情况分开：finish() 之后为 true，
     * 被系统回收 / 不保留活动时为 false。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 弹框是「瞬时 UI 状态」：不记录的话转屏 / 分屏 / 切主题重建后会直接消失。
        // 用 isShowing 而不是「引用非空」：开过又关掉的弹框不该在重建后突然冒出来。
        outState.putBoolean(KEY_DIALOG_SHOWING, savedLocationDialog?.isShowing == true)
        outState.putBoolean(KEY_MODULE_DIALOG_SHOWING, moduleStateDialog?.isShowing == true)
        outState.putBoolean(KEY_ICON_DIALOG_SHOWING, launcherIconDialog?.isShowing == true)
        outState.putBoolean(KEY_THEME_DIALOG_SHOWING, themeDialog?.isShowing == true)
    }

    override fun onDestroy() {
        // 转屏/分屏/字体变化等配置变更会重建 Activity，此时绝不能停止模拟
        val changingConfigurations = isChangingConfigurations
        // 「用户主动退出」才需要停止模拟。切换桌面图标时个别 ROM 会顺手 finish 这个 Activity，
        // 那种 finish 不是用户意图：只把它落地后的 5 秒内排除掉
        val switchedRecently = launcherIconSwitchedAt != 0L &&
                SystemClock.elapsedRealtime() - launcherIconSwitchedAt < SWITCH_FINISH_WINDOW_MS
        val userLeaving = isFinishing && !switchedRecently

        MockLocationService.removeStateCallback(stateCallback)
        savedLocationDialog?.dismiss()
        savedLocationDialog = null
        moduleStateDialog?.dismiss()
        moduleStateDialog = null
        launcherIconDialog?.dismiss()
        launcherIconDialog = null
        themeDialog?.dismiss()
        themeDialog = null
        mapPickerModeDialog?.dismiss()
        mapPickerModeDialog = null
        tileMapDialog?.dismiss()
        tileMapDialog = null

        super.onDestroy()

        if (changingConfigurations || !userLeaving) {
            if (!changingConfigurations && !switchedRecently) {
                Log.i(tag, "onDestroy: 非用户主动退出，保留模拟服务（等系统回收/恢复流程处理）")
            } else if (switchedRecently) {
                Log.i(tag, "onDestroy: 桌面图标切换导致的退出，保留模拟服务")
            }
            return
        }

        // 用户主动退出应用：停止 mock 服务，防止残留影响真实定位
        try {
            stopService(Intent(this, MockLocationService::class.java))
        } catch (e: Exception) {
            Log.e(tag, "stopService error", e)
        }
        // 兜底清理 provider，防止 service 被杀后来不及清理
        HomeStatus.cleanupStaleProviders(this)
    }

    /**
     * 接地图页选点结果：落库、刷新列表、回填选中信息。
     *
     * 由 [pickLocationLauncher] 回调，替代原来的 `onActivityResult(requestCode, resultCode, data)`。
     * 只有在 `RESULT_OK` 且三个 extra 齐全时才当作有效选点，
     * 用户直接返回（`RESULT_CANCELED`）时只重开列表弹框。
     */
    private fun handlePickLocationResult(result: ActivityResult) {
        // 不管是选中还是取消，启动标记都要复位，否则下次点「添加」会被自己挡住
        mapActivityLaunching = false

        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val address = data.getStringExtra("address")
            val latitude = data.getDoubleExtra(MapActivity.EXTRA_LATITUDE, 0.0)
            val longitude = data.getDoubleExtra(MapActivity.EXTRA_LONGITUDE, 0.0)

            if (address != null &&
                data.hasExtra(MapActivity.EXTRA_LATITUDE) &&
                data.hasExtra(MapActivity.EXTRA_LONGITUDE)
            ) {
                val model = LocationModel(address, latitude, longitude)
                locationList.add(model)
                saveLocationList()
                selectLocation(model)
            }
        }
        // 无论是否添加了新位置，都重新打开弹框
        showSavedLocationDialog()
    }
}
