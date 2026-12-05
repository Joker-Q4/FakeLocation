package com.joker.fake.base

import android.os.Bundle
import android.view.LayoutInflater
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.viewbinding.ViewBinding

/**
 * ViewBinding Activity 基类：创建绑定、注入 ViewModel 能力。
 *
 * 替代原来的 `DataBindingActivity`：项目里只有 2 个布局用到 DataBinding 的 12 个表达式，
 * 却让整个模块背着 DataBinding 的编译开销（以及注解处理器相关的坑）。
 * 现在统一走 ViewBinding，布局文件不再包 `<layout>` 外壳。
 *
 * @param VB 该页面生成的 ViewBinding 类型
 * @author Joker
 * @since 2021-03-03
 */
abstract class ViewBindingActivity<VB : ViewBinding> : AppCompatActivity() {

    private var mActivityProvider: ViewModelProvider? = null
    private lateinit var mBinding: VB

    /**
     * 子类在这里创建自己的 ViewModel
     */
    protected abstract fun initViewModel()

    /**
     * 子类在这里 inflate 自己的 ViewBinding（`XxxBinding.inflate(inflater)`）
     */
    protected abstract fun onCreateBinding(inflater: LayoutInflater): VB

    /**
     * 取当前页面的 ViewBinding
     */
    protected val binding: VB
        get() = mBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        initViewModel()
        mBinding = onCreateBinding(layoutInflater)
        setContentView(mBinding.root)
    }

    /**
     * 取与 Activity 同生命周期的 ViewModel
     */
    protected fun <T : ViewModel> getActivityViewModel(modelClass: Class<T>): T {
        val provider = mActivityProvider ?: ViewModelProvider(this).also { mActivityProvider = it }
        return provider[modelClass]
    }
}
