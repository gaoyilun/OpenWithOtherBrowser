package com.elleng.openwithotherbrowser.core

import android.os.Handler
import android.os.Looper

/**
 * 倒计时（对位 chenmc 的 a1.o / chenmc.app.ui.browserselect.CountdownTimer）。
 *
 * 行为与 chenmc 逐条对齐：
 * - 间隔固定 100ms
 * - 启动瞬间先回调一次「满值」，让用户看到 5.0 → 4.9 → … 的递减
 * - 归零时先回调 0，再回调完成
 * - 请求停止只置标记位，由下一轮循环自然收尾（与 chenmc 协程 delay 语义一致）
 */
class Countdown(
    private val totalMillis: Long,
    private val intervalMillis: Long = 100L
) {
    fun interface TickListener {
        fun onTick(remainingMillis: Long)
    }

    fun interface StopListener {
        fun onStop(remainingMillis: Long)
    }

    fun interface FinishListener {
        fun onFinish()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var remaining = totalMillis
    private var stopped = false
    private var destroyed = false
    /** 上一次 tick 通知的值：totalMillis==0 时避免重复回调 0 值（审查 P2） */
    private var lastTicked = -1L

    var tickListener: TickListener? = null
    var stopListener: StopListener? = null
    var finishListener: FinishListener? = null

    private val step: Runnable = Runnable {
        if (destroyed || stopped) {
            stopListener?.onStop(remaining)
            return@Runnable
        }
        remaining -= intervalMillis
        if (remaining < 0) remaining = 0

        if (remaining != lastTicked) {
            tickListener?.onTick(remaining)
            lastTicked = remaining
        }

        if (destroyed || stopped) {
            stopListener?.onStop(remaining)
        } else if (remaining == 0L) {
            finishListener?.onFinish()
        } else {
            handler.postDelayed(step, intervalMillis)
        }
    }

    fun start() {
        if (destroyed) return
        remaining = totalMillis
        stopped = false
        lastTicked = totalMillis
        tickListener?.onTick(remaining)
        handler.postDelayed(step, intervalMillis)
    }

    /** 请求停止（对应 chenmc 的 a1.o.q()）。真正的收尾发生在下一轮循环。 */
    fun stop() {
        stopped = true
    }

    /** Activity 销毁时调用，彻底摘掉回调，避免泄漏。 */
    fun destroy() {
        destroyed = true
        handler.removeCallbacks(step)
    }

    fun isStopped(): Boolean = stopped
}
