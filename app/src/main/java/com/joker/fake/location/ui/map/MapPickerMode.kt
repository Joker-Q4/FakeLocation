package com.joker.fake.location.ui.map

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.fuck.e.R

/**
 * 选点方式：从哪儿进「选位置」。
 *
 * 这个开关存在的唯一理由：**高德地图页要 Key，内嵌弹框不要**。
 * 换 keystore / 换机器之后 Key 可能就失效了（`errorCode=7`），但选点本身不该跟着一起废，
 * 所以「用哪种选点」交给用户定，而不是写死。读写见 [com.joker.fake.location.settings.MapPickerPrefs]。
 *
 * 弹框里**不显示说明文字**：只有两个选项，名字本身就够清楚（「打开地图页」/「内嵌弹框」），
 * 再加一行小字只是噪音。差异（要不要 Key、有没有 POI 搜索）写在 README 里给维护者看，
 * 不给使用者看。
 *
 * @param prefValue 偏好里存的值，**对外契约**，不要改
 * @param titleRes 设置弹框里的名字
 * @param iconRes 设置弹框里的预览图
 *
 * @author Joker
 * @since 2026-12-05
 */
enum class MapPickerMode(
    val prefValue: String,
    @param:StringRes val titleRes: Int,
    @param:DrawableRes val iconRes: Int
) {

    /**
     * 内嵌弹框：自绘瓦片地图，不依赖高德 SDK、不加载 so、**不要 Key**。
     *
     * 能拖、能缩、能回当前位置；没有 POI 搜索。
     *
     * **声明在最前 = 弹框里显示在最上面**（`entries` 的顺序就是渲染顺序），
     * 同时它也是默认值 —— 两个"第一"对齐：用户打开设置，第一眼看到的就是
     * 当前生效的那一项。
     */
    TILE_DIALOG(
        "tile_dialog",
        R.string.map_picker_mode_dialog,
        R.drawable.ic_map_mode_dialog_24
    ),

    /**
     * 打开地图页：高德 3D 地图 + POI 搜索 + 逆地理编码。
     *
     * 功能最全，但**必须有可用的高德 Key**（没 Key 时地图白图、定位与搜索全挂）。
     */
    FULL_PAGE(
        "full_page",
        R.string.map_picker_mode_page,
        R.drawable.ic_map_mode_page_24
    );

    companion object {

        /**
         * 默认值：内嵌弹框。
         *
         * 曾经是 `FULL_PAGE`（为了"老用户升级行为不变"）。改成弹框的理由：
         * 地图页依赖高德 Key，而 Key 绑定包名 + 签名，换 keystore 就失效 ——
         * 默认值不该建立在一个随时可能失效的外部条件上。内嵌弹框只要网络通就能用。
         *
         * 注意：这里写的是枚举常量而不是 `entries.first()` —— 顺序以后可能因 UI 调整
         * 再变，默认值不该跟着漂。
         */
        val DEFAULT = TILE_DIALOG
    }
}
