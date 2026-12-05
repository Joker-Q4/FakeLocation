package com.joker.fake.location

/**
 * 应用内常量。
 * <p>
 * 偏好文件名与 key 属于**对外契约**（升级、卸载重装后要能读回旧数据），不要改名。
 * 只保留仍在使用的那几个：`Service`/`Rimet`/`Event` 与 wifi/基站/反检测那批 key
 * 是早期「钉钉打卡」分支的遗留，全都无人引用，已删除。
 *
 * @author Joker
 * @since 2025-07-12
 */
object XConstant {

    /**
     * 位置相关的偏好 key（偏好文件名 {@code location_joker} 是历史命名，不要改）
     */
    object Key {
        const val LOCATION = "location_joker"
        const val LOCATION_LIST = "location_list"
        const val LOCATION_SELECTED_ID = "location_selected_id"

        /** 用户已选择「不再提示」电池策略弹框 */
        const val BATTERY_PROMPT_DISABLED = "battery_prompt_disabled"
    }
}