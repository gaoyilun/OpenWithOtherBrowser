package com.elleng.openwithotherbrowser.ui.base

import android.content.Context
import android.content.ContextWrapper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/**
 * 弹窗生命周期守护（审查 #8 的兜底修复）。
 *
 * 宿主 Activity/Fragment 因转屏 / finish 被销毁时，仍挂在屏幕上的对话框
 * 会触发「has leaked window」并可能抛 BadTokenException。这里把弹窗登记到
 * 宿主的 Lifecycle：ON_DESTROY 时统一 dismiss。
 *
 * 取舍：转屏时弹窗内未确认的输入会随之丢失。关键交互（还原确认）另有
 * Toast 落地结果，因此不做 DialogFragment 全量改造。
 */
object SafeDialogs {

    /** 从 context 包装链上找出宿主 Activity（LifecycleOwner） */
    private fun ownerOf(context: Context): LifecycleOwner? {
        var c: Context = context
        while (c is ContextWrapper) {
            if (c is LifecycleOwner) return c
            c = c.baseContext
        }
        return null
    }

    /**
     * 展示 [dialog] 并挂生命周期守护：宿主销毁时自动 dismiss。
     * 弹窗一旦不再显示，守护在宿主下一次生命周期事件时自摘。
     */
    fun show(context: Context, dialog: AlertDialog) {
        val owner = ownerOf(context)
        if (owner != null) {
            // 先声明再赋值：观察者内部要在「弹窗已关闭」时摘除自己
            var observer: LifecycleEventObserver? = null
            observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_DESTROY ->
                        runCatching { if (dialog.isShowing) dialog.dismiss() }
                    else -> if (!dialog.isShowing) {
                        owner.lifecycle.removeObserver(observer!!)
                    }
                }
            }
            owner.lifecycle.addObserver(observer)
        }
        dialog.show()
    }

    /** 便捷重载：先构建再展示（保持与 MaterialAlertDialogBuilder.show() 相同的调用形） */
    fun show(context: Context, build: () -> AlertDialog): AlertDialog {
        val dialog = build()
        show(context, dialog)
        return dialog
    }
}
