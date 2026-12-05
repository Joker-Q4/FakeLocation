package com.joker.fake.location.ui.main

import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel

/**
 * 首页状态：选中位置、坐标、模拟状态
 *
 * @author Joker
 * @since 2021-03-03
 */
class MainActivityViewModel : ViewModel() {

    val selectedAddress = MutableLiveData("未选择位置")

    val selectedCoords = MutableLiveData("请从列表中选择或添加位置")

    val mockStatus = MutableLiveData("未开始")

    /**
     * 当前是否有选中位置。
     *
     * 只用来控制地址那行的字号 / 字重 / 颜色：没选位置时不该用 22sp 加粗
     * 占着卡片的视觉重心 —— 一句「未选择位置」比真正的地址还显眼是反的。
     */
    val hasSelection = MutableLiveData(false)

    /**
     * 地图页正在启动中（挡住连点）。
     *
     * 放 ViewModel 而不是 Activity 字段：转屏 / 分屏 / 字体变化会重建 Activity，
     * 字段会回到 false，而这时地图页可能真的还在启动途中，
     * 用户再点一次「添加」就会拉起第二个实例（`singleTop` 在启动瞬间来不及复用）。
     */
    var mapActivityLaunching = false
}
