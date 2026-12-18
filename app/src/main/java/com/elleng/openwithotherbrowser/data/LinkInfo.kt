package com.elleng.openwithotherbrowser.data

import android.net.Uri
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * 一条链接（对应 chenmc 的 v0.d）。
 *
 * @param raw  原始文本，用于展示
 * @param url  规范化后的 URL，用于构造 Intent
 */
@Parcelize
data class LinkInfo(
    val raw: String,
    val url: String
) : Parcelable {
    companion object {
        /**
         * 已知合法 scheme 白名单（审查 P2：仅凭 contains("://") 判定会漏补
         * "mailto:x@y.com"、"content://…" 之外的畸形输入，也会把
         * "example.com:8080/path" 的端口误当 scheme）。
         */
        private val KNOWN_SCHEME = Regex(
            "^(?i)(https?|ftp|ftps|content|file|market|mailto|intent|geo|tel|sms|smsto|magnet|ws|wss|about|data|javascript)[:/]"
        )

        /**
         * URL 规范化（对应 chenmc v0.d.l()）：
         * - 已带已知 scheme（http/https/ftp/mailto/… 含大写 HTTP://）的不重复加前缀，避免
         *   `ftp://example.com/a` → `http://ftp://example.com/a`、
         *   或 `HTTP://x` → `http://HTTP://x` 这类双前缀；裸域名补 https://。
         * - B 站特例只作用于 host：m.bilibili.com → www.bilibili.com，
         *   不再用 replace 全串替换（否则路径 / 查询参数里的同名串会被误改）。
         */
        fun normalize(raw: String): String {
            val trimmed = raw.trim()
            val withScheme = if (KNOWN_SCHEME.containsMatchIn(trimmed)) trimmed else "https://$trimmed"
            val fixedHost = fixBilibiliHost(withScheme)
            return normalizeScheme(fixedHost)
        }

        private fun fixBilibiliHost(url: String): String {
            val uri = Uri.parse(url)
            if (uri.host != "m.bilibili.com") return url
            return uri.buildUpon().authority("www.bilibili.com").build().toString()
        }

        /** 把 http(s) 的协议头统一小写，避免 HTTP:// 这类大小写问题 */
        private fun normalizeScheme(url: String): String {
            val uri = Uri.parse(url)
            val s = uri.scheme ?: return url
            if (!s.equals(s.lowercase()) &&
                (s.equals("http", true) || s.equals("https", true))
            ) {
                return uri.buildUpon().scheme(s.lowercase()).build().toString()
            }
            return url
        }

        fun isHttpUrl(raw: String): Boolean = raw.matches(Regex("http(s)?://.*"))
    }
}
