package com.elleng.openwithotherbrowser.update

import com.elleng.openwithotherbrowser.BuildConfig

/**
 * 在线更新的全部可配置项（移植自 adbSwitch，按本工程 Kotlin 化）。
 *
 * 双通道策略：GitHub（主，自维护 update.json）+ 蒲公英（备，官方 check API）。
 * 通道编排与结果合并见 [UpdateChecker]；下载与安装见 [UpdateDownloader]。
 *
 * 【当前状态：GitHub 主通道已开启；蒲公英备通道待 API Key】
 * - [ENABLED] 为 true，GitHub 地址已填；蒲公英页面的 appKey 已配置，但 _api_key 尚未提供，
 *   [UpdateChecker.pgyerEnabled] 返回 false，备通道自动降级，不影响主通道。
 * - 入口已接好：关于弹窗「检查更新」常驻，设置页已接 checkOnStart()、关于行摘要刷新与
 *   UpdateDialog.onHostResumed()/restorePending()。
 * - 启用蒲公英：在仓库外 pgyer.properties（模板见根目录 pgyer.properties.example）
 *   填入 PGYER_API_KEY 即可，无需改代码、无需重新发版。
 *
 * 密钥说明：蒲公英 _api_key / appKey 在构建期由 pgyer.properties 注入 BuildConfig，
 * 不进源码、不进公开仓库；但它们仍会进入安装包，故只用于「查询有没有新版」。
 */
object UpdateConfig {
    /** 总开关。为 false 时任何检查入口都不会发请求。 */
    const val ENABLED = true

    // —— GitHub 通道：拉自维护的 update.json（versionCode 为唯一判定依据）——
    const val GITHUB_UPDATE_JSON_URL =
        "https://raw.githubusercontent.com/gaoyilun/OpenWithOtherBrowser/main/update/update.json"
    // GitHub Releases 落地页，作为备用下载入口
    const val GITHUB_RELEASES_URL = "https://github.com/gaoyilun/OpenWithOtherBrowser/releases"

    // —— 蒲公英通道 ——
    /** 官方检测接口（固定公开地址，本身不含密钥）。 */
    const val PGYER_CHECK_URL = "https://www.pgyer.com/apiv2/app/check"
    /** 构建期由仓库外 pgyer.properties 注入；缺文件时为空串，通道自动降级。 */
    val PGYER_API_KEY: String = BuildConfig.PGYER_API_KEY
    val PGYER_APP_KEY: String = BuildConfig.PGYER_APP_KEY
    // 蒲公英安装页短链
    const val PGYER_PAGE_URL = "https://www.pgyer.com/OpenWithOtherBrowser"

    /** 自动检查节流：3 天内最多一次；仅在成功拿到结果后写时间戳。 */
    const val CHECK_INTERVAL_MS = 3L * 24 * 60 * 60 * 1000
}
