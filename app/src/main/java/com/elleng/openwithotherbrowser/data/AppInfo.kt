package com.elleng.openwithotherbrowser.data

import android.graphics.drawable.Drawable

/**
 * 一个可处理链接的目标 App（对应 chenmc 的 v0.b）。
 */
data class AppInfo(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    /**
     * 该 App 是通过带哪个 MIME 类型的查询命中的（null = 纯 URI 查询命中）。
     * 部分浏览器（如 Via、Quetta）的 http(s) filter 声明了 text/html 等 MIME 约束，
     * 纯 URI 的 Intent 匹配不到它们，必须带 type 查询；启动它们时也要带上同样的 type。
     */
    val mimeType: String? = null
) {
    /**
     * 应用身份以包名为准（审查 P2#2）。Drawable 默认按引用比较，每次 PM 解析出的
     * 图标实例都不同，若沿用 data class 自动生成的 equals/hashCode，同一应用会被判为
     * 不相等，破坏集合去重与 DiffUtil。这里显式实现，仅按包名判等。
     */
    override fun equals(other: Any?): Boolean =
        other is AppInfo && packageName == other.packageName

    override fun hashCode(): Int = packageName.hashCode()
}
