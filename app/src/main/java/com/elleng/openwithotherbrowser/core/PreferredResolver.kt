package com.elleng.openwithotherbrowser.core

import android.content.Context
import android.net.Uri
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.data.PreferredApp
import com.elleng.openwithotherbrowser.data.RuleStore

/**
 * 首选 App 解析（对位 chenmc 的 c1.c.c(Context, String)）。
 *
 * 算法与 chenmc 一致：域名最长匹配 > 默认浏览器；命中隐藏名单时 type=1。
 * 唯一的改动：取 host 用 Uri.parse().host，并对 chenmc 的 split("/")[2] 做了等价兜底，
 * 避免 chenmc 在无路径 URL 上会取错或越界的老问题。
 */
object PreferredResolver {

    fun resolve(context: Context, url: String): PreferredApp {
        val host = extractHost(url).lowercase()
        val store = RuleStore(context)

        // IDN 归一（审查 #23）：规则按 Unicode 存、访问却是 punycode（或反之）时，
        // 字面比较永不命中。匹配前把 host 与规则域名统一转成 ASCII（punycode）。
        val hostAscii = idnToAscii(host)

        // 1) 用户自定义规则（优先级最高，见下方「用户规则优先」说明）
        val matched = if (hostAscii.isEmpty()) {
            null
        } else {
            // 精确匹配（host == domain）或父域匹配（host 以 ".domain" 结尾，即子域名）；
            // 不再用 host.contains(domain)，否则 notexample.com 会被规则 example.com 误命中。
            // 多条命中时取「最具体（域名最长）」的一条。
            var bestDomain: String? = null
            var bestPackage: String? = null
            for (rule in store.all()) {
                // trim('.') 兼容历史数据里可能存在的前导 / 尾点（新写入已归一，审查 P2）
                val domain = idnToAscii(rule.domain.lowercase().trim('.'))
                if (domain.isEmpty()) continue
                val isMatch = hostAscii == domain || hostAscii.endsWith(".$domain")
                if (isMatch && (bestDomain == null || domain.length > bestDomain.length)) {
                    bestDomain = domain
                    bestPackage = rule.packageName
                }
            }
            bestPackage
        }

        // 2) 系统已验证域名（用户自定义规则未命中时兜底）。
        //    受「自动采用已验证的应用」主开关控制；仅在 API 34+ 有数据。
        //    用户规则优先：命中用户规则就不再理会已验证规则（满足「用户规则优先」的约定）。
        val verifiedMatch = if (matched == null && Prefs.isVerifiedEnabled(context) &&
            VerifiedHandlers.isSupported()
        ) {
            var bestDomain: String? = null
            var bestPackage: String? = null
            val self = context.packageName
            for (rule in store.allVerified()) {
                if (!rule.enabled) continue
                // 目标是本应用 / 空包名时跳过，避免自我递归
                if (rule.packageName.isEmpty() || rule.packageName == self) continue
                val domain = idnToAscii(rule.domain.lowercase())
                if (domain.isEmpty()) continue
                val isMatch = hostAscii == domain || hostAscii.endsWith(".$domain")
                if (isMatch && (bestDomain == null || domain.length > bestDomain.length)) {
                    bestDomain = domain
                    bestPackage = rule.packageName
                }
            }
            bestPackage
        } else {
            null
        }

        // 3) 兜底：全局默认浏览器
        val candidate = when {
            matched != null -> {
                val type = if (matched in Prefs.getHiddenSet(context)) {
                    PreferredApp.TYPE_HIDDEN
                } else {
                    PreferredApp.TYPE_CUSTOM
                }
                PreferredApp(matched, type)
            }

            verifiedMatch != null -> PreferredApp(verifiedMatch, PreferredApp.TYPE_VERIFIED)
            else -> PreferredApp(Prefs.getDefaultBrowser(context), PreferredApp.TYPE_DEFAULT)
        }

        // 最后一道校验（chenmc 语义）：首选 App 必须真的能处理这个 URL。
        // ⚠️ 仅对「全局默认浏览器」保留该校验；**用户配置的域名规则 / 系统已验证规则豁免**：
        // App Links 应用（如 Wise）常只声明特定深链路径（https://wise.com 仅 LITERAL
        // /app-link 等），按 URL 精确探测会误判"不能处理"，导致规则完全不生效。
        // 规则命中即视为首选；若该链接确不在目标应用声明范围内，
        // startActivity 会抛 ActivityNotFoundException，由 openWith 的兜底提示处理。
        val skipValidation = candidate.type != PreferredApp.TYPE_DEFAULT
        return if (candidate.isValid() &&
            (skipValidation || AppResolver.canHandle(context, candidate.packageName, url))
        ) {
            candidate
        } else {
            PreferredApp("", PreferredApp.TYPE_DEFAULT)
        }
    }

    private fun extractHost(url: String): String {
        val uri = Uri.parse(url)
        uri.host?.let { return it }
        // 无 scheme 的裸域名（审查 #24）：Uri.parse("example.com/path") 的 host 为 null，
        // 直接走 split 兜底会把整段（含路径 / query）当域名，规则永不命中 ——
        // 先补 https:// 再解析。
        if (!url.contains("://")) {
            runCatching { return Uri.parse("https://$url").host.orEmpty() }
        }
        // chenmc 用的是 url.split("/")[2]，这里对畸形 URL 做等价兜底
        val parts = url.split("/")
        return if (parts.size > 2) parts[2] else ""
    }

    /**
     * IDN 归一：Unicode 域名 → ASCII（punycode）。已是纯 ASCII 时原样返回；
     * 非法域名（IDN.toASCII 抛异常）时退回原串，保证不因单条脏规则崩掉解析。
     */
    private fun idnToAscii(domain: String): String {
        if (domain.none { it.code > 0x7F }) return domain
        return runCatching { java.net.IDN.toASCII(domain, java.net.IDN.ALLOW_UNASSIGNED) }
            .getOrDefault(domain)
    }
}
