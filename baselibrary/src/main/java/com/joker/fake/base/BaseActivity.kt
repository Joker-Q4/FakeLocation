package com.joker.fake.base

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Toast
import androidx.viewbinding.ViewBinding
import com.fuck.base.R
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.XXPermissions
import com.hjq.permissions.permission.PermissionLists
import com.hjq.permissions.permission.base.IPermission

/**
 * Activity 基类：ViewBinding 绑定 + 权限申请 + 软键盘收起 + 页面跳转。
 *
 * 原来是 `ViewBindingActivity → PermissionActivity → BaseActivity` 三层，
 * 每层都只有几十行、且没有第二个子类复用中间层，所以合并成两层：
 * `ViewBindingActivity`（只管绑定与 ViewModel）← `BaseActivity`（业务侧基类）。
 *
 * 执行顺序保持与原来一致：先建绑定（super.onCreate），再申请权限，最后收键盘。
 *
 * @author Joker
 * @since 2021-03-03
 */
abstract class BaseActivity<VB : ViewBinding> : ViewBindingActivity<VB>() {

    protected val tag: String = javaClass.simpleName

    /**
     * 进入应用必须申请的一组权限。
     *
     * XXPermissions 28.x 起不再用字符串描述权限，统一改成 [IPermission] 对象
     * （从 [PermissionLists] 取），框架自己处理版本差异与「同组权限只弹一次」。
     */
    protected var permissions: MutableList<IPermission> = ArrayList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermission()
        hideSoftInput()
    }

    /**
     * 通过 XXPermissions 申请定位 / 通知权限。
     *
     * 28.x 的回调只有一个 `onPermissionResult(grantedList, deniedList)`，
     * 不再像 23.0 那样先 onDenied 再 onGranted：是否「不再询问」要自己调
     * [XXPermissions.isDoNotAskAgainPermissions] 判断。
     */
    protected open fun requestPermission() {
        permissions = buildDefaultPermissions()
        XXPermissions.with(this)
            .permissions(permissions)
            .request(object : OnPermissionCallback {
                override fun onPermissionResult(
                    grantedList: List<IPermission>,
                    deniedList: List<IPermission>
                ) {
                    if (deniedList.isEmpty()) {
                        // 全部授予
                        return
                    }
                    if (grantedList.isNotEmpty()) {
                        // 只授予了一部分：提醒哪些功能会受影响
                        Toast.makeText(
                            applicationContext,
                            R.string.permission_partial_granted,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    if (XXPermissions.isDoNotAskAgainPermissions(this@BaseActivity, deniedList)) {
                        // 勾了「不再询问」：只能引导用户去设置页手动开
                        Toast.makeText(
                            applicationContext,
                            R.string.permission_denied_manual,
                            Toast.LENGTH_LONG
                        ).show()
                        XXPermissions.startPermissionActivity(this@BaseActivity, deniedList)
                    } else {
                        // 不直接关闭应用：权限缺失只影响对应功能，
                        // 具体功能（如启动模拟定位）会自己做前置校验并提示
                        Toast.makeText(
                            applicationContext,
                            R.string.permission_not_granted,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            })
    }

    /**
     * 默认要申请的权限。子类要加权限覆盖这个方法即可（记得调用 super 再 add）。
     */
    protected open fun buildDefaultPermissions(): MutableList<IPermission> {
        val list = ArrayList<IPermission>(4)
        // 定位：粗 + 精，模拟定位和地图都要
        list.add(PermissionLists.getAccessCoarseLocationPermission())
        list.add(PermissionLists.getAccessFineLocationPermission())
        // 不再申请 READ_PHONE_STATE：本应用不读 TelephonyManager，高德列为可选
        // Android 13+ 前台服务的常驻通知需要该权限，否则通知栏看不到
        list.add(PermissionLists.getPostNotificationsPermission())
        return list
    }

    /**
     * 收起软键盘
     */
    fun hideSoftInput() {
        var view = window.currentFocus
        if (view == null) {
            val decorView = window.decorView
            val focusView = decorView.findViewWithTag<View>("keyboardTagView")
            view = focusView
                ?: EditText(window.context).apply {
                    tag = "keyboardTagView"
                    (decorView as ViewGroup).addView(this, 0, 0)
                }
            view.requestFocus()
        }
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    /**
     * 简化的页面跳转
     */
    protected fun startActivity(clazz: Class<*>) {
        startActivity(Intent(this, clazz))
    }
}
