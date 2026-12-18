package com.elleng.openwithotherbrowser.ui.base

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 系统栏（状态栏 / 导航栏）避让工具。
 *
 * 背景：Android 15（API 35）起对 targetSdk ≥ 35 **强制** edge-to-edge——
 * 系统栏变透明，Activity 内容会一直绘制到系统栏之下。本项目 targetSdk 36，
 * 所以每个页面都必须自己处理 insets，否则内容会被系统栏压住。
 *
 * ⚠️ 关键坑（踩过）：**不要把 inset padding 加到高度写死的 View 上**。
 * 例：`MaterialToolbar` 高度是 `?attr/actionBarSize`（56dp），给它加 paddingTop
 * 不会让控件变高，只会把标题挤出可视区裁掉——实测表现为「标题只剩底部一丝，
 * 其余全被状态栏吃掉」。
 * 正确做法：对**根布局**（match_parent，可自由增长）整体内缩，让里面
 * 固定高度的控件整体下移。
 */
object SystemBars {

    /** 让内容绘制到系统栏之下（后续由下面的 pad* 系列做避让） */
    fun enableEdgeToEdge(activity: Activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
    }

    /**
     * 把系统栏图标改成浅色。
     *
     * 用于「整屏盖着深色遮罩」的页面（链接选择页）：遮罩会一直画到系统栏之下，
     * 此时 `windowLightStatusBar=true`（深色图标）在深底上根本看不见。
     * 注意语义：isAppearanceLightStatusBars=true 表示「系统栏是浅色的」→ 图标画成深色。
     */
    fun useLightIcons(activity: Activity) {
        val window = activity.window
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    /**
     * 四边统一避让：状态栏 + 导航栏（含横屏时位于侧边的导航栏）。
     * 作用对象必须是页面根布局。
     */
    fun applySystemBarInsets(view: View) {
        val l = view.paddingLeft
        val t = view.paddingTop
        val r = view.paddingRight
        val b = view.paddingBottom
        pad(view) { insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(l + bars.left, t + bars.top, r + bars.right, b + bars.bottom)
        }
    }

    /** 只补状态栏高度（顶部）。用于底部已被面板覆盖、无需避让导航栏的页面。 */
    fun padTop(view: View) {
        val base = view.paddingTop
        pad(view) { insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(view.paddingLeft, base + top, view.paddingRight, view.paddingBottom)
        }
    }

    /** 只补导航栏高度（底部）。用于底部面板（高度 wrap_content，可自由增长）。 */
    fun padBottom(view: View) {
        val base = view.paddingBottom
        pad(view) { insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, base + bottom)
        }
    }

    private inline fun pad(view: View, crossinline apply: (WindowInsetsCompat) -> Unit) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            apply(insets)
            insets
        }
        // 监听器必须在 View attach 之后才能收到首次分发；
        // 若注册时还没 attach，就等 attach 后再主动请求一次。
        if (view.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(view)
            return
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                ViewCompat.requestApplyInsets(v)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }
}
