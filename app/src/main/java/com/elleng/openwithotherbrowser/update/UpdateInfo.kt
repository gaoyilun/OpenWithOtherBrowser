package com.elleng.openwithotherbrowser.update

/** 一次更新检查的结果来源。 */
enum class UpdateSource { GITHUB, PGYER, NONE }

/**
 * 一次检查的结果。GitHub 与蒲公英两个通道的结果会按版本合并：
 * 更新说明、SHA-256 等元数据互补，两条 APK 直链一起放进 [apkUrls] 供下载器测速择优。
 */
data class UpdateInfo(
    /** 是否真的有新版（false 表示已确认是最新，不是检查失败）。 */
    val hasUpdate: Boolean,
    /** 远端 versionCode；GitHub 通道里这是唯一的版本判定依据。 */
    val versionCode: Int,
    /** 远端版本名，仅用于展示，不参与比较。 */
    val versionName: String = "",
    /** 更新说明，可能为空。 */
    val notes: String = "",
    /** 强制更新：为 true 时不允许点外部/返回关闭弹窗。 */
    val mandatory: Boolean = false,
    /** 可用 APK 直链列表（0~2 条），顺序不代表优先级，下载器会先测速再选。 */
    val apkUrls: List<String> = emptyList(),
    /** 备用下载入口（页面），直链全部失败时使用。 */
    val fallbackUrl: String? = null,
    /** APK 的 SHA-256（小写十六进制）；为空时不做应用内直链下载。 */
    val sha256: String? = null,
    val source: UpdateSource = UpdateSource.NONE
)
