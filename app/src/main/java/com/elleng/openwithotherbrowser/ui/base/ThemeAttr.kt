package com.elleng.openwithotherbrowser.ui.base

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.View
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt

/**
 * 主题属性解析工具。
 *
 * 所有颜色 / 背景都不再写死色值，统一从当前主题的 MD3 语义属性里取，
 * 这样才能跟随：深色模式（DayNight）＋ Material You 动态取色（DynamicColors）。
 */
/**
 * MD3 语义色属性集中在这里，避免各处猜「这个属性到底由哪个库声明」。
 *
 * 坑点记录：Material 库**没有**声明 colorPrimary——MD3 主题是把值写进 AppCompat
 * 的 colorPrimary（见 material 的 Base.V14.Theme.Material3.Light：
 * <item name="colorPrimary">@color/m3_sys_color_light_primary</item>）。
 * 而 onSurface / secondaryContainer / tertiary 这些是 Material 库自己声明的。
 * 写错库会直接「Unresolved reference」。
 */
object Md3 {
    @AttrRes val PRIMARY = androidx.appcompat.R.attr.colorPrimary
    @AttrRes val ON_SURFACE = com.google.android.material.R.attr.colorOnSurface
    @AttrRes val ON_SURFACE_VARIANT = com.google.android.material.R.attr.colorOnSurfaceVariant
    @AttrRes val SECONDARY_CONTAINER = com.google.android.material.R.attr.colorSecondaryContainer
    @AttrRes val TERTIARY = com.google.android.material.R.attr.colorTertiary
    @AttrRes val PRIMARY_CONTAINER = com.google.android.material.R.attr.colorPrimaryContainer
    @AttrRes val SURFACE_CONTAINER_LOW = com.google.android.material.R.attr.colorSurfaceContainerLow
    @AttrRes val OUTLINE_VARIANT = com.google.android.material.R.attr.colorOutlineVariant
}

object ThemeAttr {

    @ColorInt
    fun color(view: View, @AttrRes attr: Int): Int = color(view.context, attr)

    @ColorInt
    fun color(context: Context, @AttrRes attr: Int): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(attr, value, true)
        return value.data
    }

    /** 取主题属性指向的 Drawable，例如 ?attr/selectableItemBackground 的水波纹 */
    fun drawable(view: View, @AttrRes attr: Int): Drawable? {
        val typed = view.context.theme.obtainStyledAttributes(intArrayOf(attr))
        return try {
            typed.getDrawable(0)
        } finally {
            typed.recycle()
        }
    }
}
