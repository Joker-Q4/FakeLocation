package com.joker.fake.location.ui

import android.app.Activity
import android.content.Context
import com.hjq.permissions.XXPermissions
import com.hjq.permissions.permission.PermissionLists
import com.hjq.permissions.permission.base.IPermission


/**
 * 权限工具：统一走 XXPermissions 28.x（IPermission 对象，不再拼字符串）
 *
 * @author Joker
 * @since 2025-07-12
 */
object PermissionUtil {

    /**
     * 定位权限组：精确 + 粗略。
     * 同一组权限 XXPermissions 只会弹一次，两个都列出来才能覆盖「仅大致位置」的选择
     */
    @JvmStatic
    fun locationPermissions(): List<IPermission> = listOf(
        PermissionLists.getAccessFineLocationPermission(),
        PermissionLists.getAccessCoarseLocationPermission()
    )

    /**
     * 地图页需要的一组权限：定位 + 运营商信息（高德网络定位要用）
     */
    @JvmStatic
    fun mapPermissions(): List<IPermission> = locationPermissions()

    /**
     * 单个权限是否已授予
     */
    @JvmStatic
    fun isGranted(context: Context, permission: IPermission): Boolean =
        XXPermissions.isGrantedPermission(context, permission)

    /**
     * 一组权限是否全部已授予
     */
    @JvmStatic
    fun isGranted(context: Context, permissions: List<IPermission>): Boolean =
        XXPermissions.isGrantedPermissions(context, permissions)

    /**
     * 定位权限是否可用（精确或粗略，任一授予即可）
     */
    @JvmStatic
    fun isLocationGranted(context: Context): Boolean =
        XXPermissions.isGrantedPermission(
            context,
            PermissionLists.getAccessFineLocationPermission()
        ) ||
                XXPermissions.isGrantedPermission(
                    context,
                    PermissionLists.getAccessCoarseLocationPermission()
                )

    /**
     * 发起权限申请。
     *
     * 回调里给的是「已授予」和「已拒绝」两份清单：
     * 部分授予时两份都不为空，全部授予时 denied 为空。
     */
    @JvmStatic
    fun request(
        activity: Activity,
        permissions: List<IPermission>,
        callback: (granted: List<IPermission>, denied: List<IPermission>) -> Unit
    ) {
        XXPermissions.with(activity)
            .permissions(permissions)
            .request { grantedList, deniedList -> callback(grantedList, deniedList) }
    }
}
