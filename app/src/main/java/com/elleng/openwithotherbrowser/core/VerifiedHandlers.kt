package com.elleng.openwithotherbrowser.core

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.graphics.drawable.Drawable
import android.os.Build

/**
 * 系统「已验证链接处理程序」（Android App Links 验证）的读取。
 *
 * 对位 LinkSheet 的 Verified Link Handlers：列出系统中通过数字资产校验（DOMAIN_STATE_VERIFIED）
 * 或用户已手动批准（DOMAIN_STATE_SELECTED）的域名，以及负责它们的 App。
 *
 * 平台说明（重要）：
 * - API 34+ 使用 [android.content.pm.verify.domain.DomainVerificationManager]
 *   .getDomainVerificationUserState(packageName) + [android.content.pm.verify.domain.DomainVerificationUserState]
 *   （API 31–33 为已被重命名的 DomainVerificationInfo，运行时不可混用）。
 * - 该 API 只提供「按包名查询」，没有「列出全部已验证包」的方法，故需先拿到候选包集合。
 * - 候选包集合 = 全部已安装包（本 App 已声明 QUERY_ALL_PACKAGES，getInstalledPackages
 *   不受包可见性限制），再逐包查 getDomainVerificationUserState 取 VERIFIED / SELECTED 域名。
 *   这样既能拿到浏览器，也能拿到酷安这类把 host 钉死成 `coolapk.com`、空 host 查询捞不到的
 *   非浏览器深链 App。
 * - 注意：不能用 `queryIntentActivities(http://)` 空 host 枚举当候选——它只命中 catch-all
 *   的 http filter，会把酷安漏掉；直接枚举包 + 查域名验证状态才完整。
 * - 本类仅读取、不修改用户选择（第三方 App 无法代为设置系统默认，那是系统设置里的操作）。
 */
object VerifiedHandlers {

    data class Entry(
        val host: String,
        val packageName: String,
        val label: String?,
        val icon: Drawable?
    )

    /** 运行所需最低系统版本：Android 14（API 34），该 API 形态在此才稳定 */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    fun getVerified(context: Context, withGraphics: Boolean = true): List<Entry> {
        if (!isSupported()) return emptyList()

        val dvm = context.getSystemService(
            android.content.pm.verify.domain.DomainVerificationManager::class.java
        ) ?: return emptyList()

        val pm = context.packageManager
        val result = mutableListOf<Entry>()

        runCatching {
            // 1) 候选包集合：全部已安装包（本 App 声明了 QUERY_ALL_PACKAGES，不受可见性限制）。
            //    注意：不能用 queryIntentActivities(http://) 空 host 枚举当候选——
            //    它只命中 catch-all 的 http filter，会把酷安这类 host 被钉死的 App 漏掉。
            val packages = installedPackageNames(pm)

            // 2) 逐包查域名验证状态，取 VERIFIED / SELECTED 的 host
            for (pkg in packages) {
                val userState = runCatching {
                    dvm.getDomainVerificationUserState(pkg)
                }.getOrNull() ?: continue

                val hostMap = userState.hostToStateMap ?: continue
                if (hostMap.isEmpty()) continue

                val verifiedOrSelected = hostMap.filter { (_, st) ->
                    st == DomainVerificationUserState.DOMAIN_STATE_VERIFIED
                        || st == DomainVerificationUserState.DOMAIN_STATE_SELECTED
                }
                if (verifiedOrSelected.isEmpty()) continue

                // 只需「域名→包名」（getVerifiedEntries）时跳过 label / icon 加载：
                // loadIcon 会触发资源解码，是整段系统枚举里最重的一步。
                var label: String? = null
                var icon: Drawable? = null
                if (withGraphics) {
                    val appInfo = runCatching {
                        if (Build.VERSION.SDK_INT >= 33) {
                            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(pkg, 0)
                        }
                    }.getOrNull()?.applicationInfo
                    label = appInfo?.loadLabel(pm)?.toString()
                    icon = appInfo?.loadIcon(pm)
                }

                for ((host) in verifiedOrSelected) {
                    result.add(Entry(host.lowercase(), pkg, label, icon))
                }
            }
        }

        return result.sortedBy { it.host }
    }

    /** 全部已安装包名（依赖 QUERY_ALL_PACKAGES，故不受 Android 11+ 包可见性限制） */
    private fun installedPackageNames(pm: PackageManager): List<String> {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0)).map { it.packageName }
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0).map { it.packageName }
        }
    }

    /** 轻量版：只取「域名 → 包名」二元组，供偏好写库/同步使用（不加载图标与名称） */
    fun getVerifiedEntries(context: Context): List<Pair<String, String>> =
        getVerified(context, withGraphics = false).map { it.host to it.packageName }

    /**
     * 所有「拥有已验证 / 已选中域名」的包名（含酷安这类 host 钉死型深链 App）。
     * API < 34 返回空集。供 [AppResolver.linkHandlers] 复用，把这类 App 也纳入候选池。
     */
    fun verifiedHandlerPackages(context: Context): Set<String> {
        if (!isSupported()) return emptySet()
        val dvm = context.getSystemService(DomainVerificationManager::class.java) ?: return emptySet()
        val pm = context.packageManager
        val out = mutableSetOf<String>()
        for (pkg in installedPackageNames(pm)) {
            val state = runCatching { dvm.getDomainVerificationUserState(pkg) }.getOrNull() ?: continue
            val hosts = state.hostToStateMap ?: continue
            if (hosts.any { (_, st) ->
                    st == DomainVerificationUserState.DOMAIN_STATE_VERIFIED ||
                        st == DomainVerificationUserState.DOMAIN_STATE_SELECTED
                }) {
                out.add(pkg)
            }
        }
        return out
    }
}
