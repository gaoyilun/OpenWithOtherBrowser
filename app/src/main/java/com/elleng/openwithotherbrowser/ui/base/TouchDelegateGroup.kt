package com.elleng.openwithotherbrowser.ui.base

import android.graphics.Rect
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 复合触摸代理：把多个子 View 的点击热区各自扩展到至少 [minSizeDp] 见方，
 * 而**不改变 View 本身的尺寸**（审查 P3#4）。
 *
 * Android 的 View 只能挂一个 TouchDelegate，且一个 TouchDelegate 只代理一个 View；
 * 一排相邻按钮要同时扩热区，就得用这个 Group 把多个 TouchDelegate 串起来：
 * ACTION_DOWN 时命中哪个子代理就记住它，后续 MOVE/UP 继续交给同一个，保证一次完整手势
 * 落在同一个按钮上。坐标换算仍交给每个独立的 TouchDelegate 处理（它负责把扩大的 Rect
 * 边缘坐标换算回 delegatee 自身坐标系），Group 只做路由。
 */
class TouchDelegateGroup private constructor(
    /** 仅作为 TouchDelegate 构造器的占位 delegatee：本类完全重写 onTouchEvent，它不会被真正使用 */
    anchor: View
) : TouchDelegate(Rect(), anchor) {

    private val delegates = mutableListOf<TouchDelegate>()
    private var current: TouchDelegate? = null

    fun add(delegate: TouchDelegate) {
        delegates.add(delegate)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                current = null
                // 命中顺序 = 添加顺序；相邻按钮扩边后会有少量重叠，先添加的优先，行为稳定
                for (delegate in delegates) {
                    if (delegate.onTouchEvent(event)) {
                        current = delegate
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL -> {
                current?.let { return it.onTouchEvent(event) }
            }
        }
        return false
    }

    companion object {
        /**
         * 已安装的全局布局监听（审查 P1-7）：转屏 / 按钮显隐引起布局变化时重算热区。
         * 弱引用键避免 Activity 泄漏；重复 expand 时先移除旧监听，防止叠加注册。
         */
        private val layoutListeners =
            java.util.WeakHashMap<ViewGroup, android.view.ViewTreeObserver.OnGlobalLayoutListener>()

        /**
         * 把 [views] 的点击热区扩展到至少 [minSizeDp] dp 见方，安装到它们的公共父视图 [parent]。
         * 必须等布局完成后调用（内部 post），否则拿不到真实坐标。[GONE] 的 View 不参与。
         * 按钮可见性会变化时（如下载按钮按需显示）重新调用一次即可刷新。
         *
         * 底部弹窗声明了 configChanges，转屏不重建 Activity：只算一次的话旧矩形会一直
         * 沿用竖屏坐标（审查 P1-7）。这里挂 OnGlobalLayoutListener，任何布局变化后都重算。
         */
        fun expand(parent: ViewGroup, minSizeDp: Int, vararg views: View) {
            fun install() {
                parent.post {
                    if (!parent.isAttachedToWindow) return@post
                    val minPx = (minSizeDp * parent.resources.displayMetrics.density).roundToInt()
                    val group = TouchDelegateGroup(parent)
                    val rect = Rect()
                    for (view in views) {
                        if (view.visibility != View.VISIBLE) continue
                        view.getDrawingRect(rect)
                        parent.offsetDescendantRectToMyCoords(view, rect)
                        val cx = (rect.left + rect.right) / 2f
                        val cy = (rect.top + rect.bottom) / 2f
                        val halfW = max(minPx, rect.width()) / 2f
                        val halfH = max(minPx, rect.height()) / 2f
                        val hit = Rect(
                            (cx - halfW).roundToInt(), (cy - halfH).roundToInt(),
                            (cx + halfW).roundToInt(), (cy + halfH).roundToInt()
                        )
                        group.add(TouchDelegate(hit, view))
                    }
                    // 无可见按钮时清掉旧 delegate，避免残留热区误拦截相邻控件
                    parent.touchDelegate = if (group.delegates.isNotEmpty()) group else null
                }
            }

            layoutListeners.remove(parent)?.let {
                parent.viewTreeObserver.removeOnGlobalLayoutListener(it)
            }
            val listener = android.view.ViewTreeObserver.OnGlobalLayoutListener { install() }
            layoutListeners[parent] = listener
            parent.viewTreeObserver.addOnGlobalLayoutListener(listener)
            install()
        }
    }
}
