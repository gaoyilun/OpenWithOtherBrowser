package com.elleng.openwithotherbrowser.core

import android.net.Uri
import com.elleng.openwithotherbrowser.data.LinkInfo

/**
 * 链接抽取（对应 chenmc 的 x0.a）。
 *
 * 正则与 chenmc 基本一致，但修正了两个抽取缺陷（审查 #20）：
 * - `[A-Za-z0-9-_]` 中 `9-_` 会被解析为 0x39–0x5F 区间，把 `: ; < = > ? @` 全吞进来
 *   （`-` 在字符类中间是区间操作符）；两处 `-` 一律移到类尾。
 * - 尾部未配对的 `)` / `.` 会被捕获进链接（如「(详见 example.com)」抽成
 *   example.com)），匹配后做剥离。
 *
 * 纯数字串（如 "1.5"）不算链接，与 chenmc 行为一致。
 */
object LinkParser {

    private val URL_PATTERN =
        Regex("((http(s)?|ftp)://)?[A-Za-z0-9_-]+\\.[A-Za-z0-9_%&#?:/.=()+~\\-]+")

    private val PURE_NUMBER = Regex("^\\d+\\.\\d+$")

    /** 带协议头的 URL：http/https/ftp 及自定义 scheme（审查 P0-4） */
    private val STRICT_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*://.+$")

    /** 无协议头的裸域名形态：标签.标签[/路径|?查询|#片段]（审查 P0-4） */
    private val STRICT_DOMAIN = Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+([/?#].*)?$")

    class Result {
        val all = mutableListOf<LinkInfo>()
        val httpLinks = mutableListOf<LinkInfo>()
        val nonHttpLinks = mutableListOf<LinkInfo>()

        fun hasLink(): Boolean = all.isNotEmpty()
    }

    /** 一次链接匹配及其在原文中的区间（审查 P2-10：多链接页可点 span 需要精确偏移） */
    data class LinkMatch(val range: IntRange, val link: LinkInfo)

    /**
     * @param text      待解析文本
     * @param wholeText 为 true 时把整段文本当成一条链接（ACTION_VIEW 场景，对应 chenmc 的 z2=true）
     */
    fun parse(text: String, wholeText: Boolean): Result {
        val result = Result()
        val source = text.ifEmpty { "" }

        if (wholeText) {
            if (source.isNotBlank()) result.add(LinkInfo(raw = source, url = LinkInfo.normalize(source)))
            return result
        }

        findLinks(source).forEach { result.add(it.link) }
        return result
    }

    /**
     * 从正文抽取链接，并保留原文区间（审查 P2-10）。多链接页的可点 span 直接复用本入口，
     * 不再维护第二套正则与尾部标点规则；结果覆盖全文，没有 MAX_LOOP 静默截断。
     */
    fun findLinks(text: String): List<LinkMatch> = URL_PATTERN.findAll(text).mapNotNull { match ->
        val value = trimTrailingPunctuation(match.value)
        if (!PURE_NUMBER.matches(value) && value.isNotEmpty()) {
            // 尾部标点只缩短尾部，起点不变；span 覆盖净化后的链接，标点留在正文
            val start = match.range.first
            LinkMatch(start until start + value.length, LinkInfo(value, LinkInfo.normalize(value)))
        } else null
    }.toList()

    /**
     * 剥离尾部不属于链接本身的标点（审查 #20）：
     * - 句尾的 `.`（中文句子以「访问 example.com.」结尾）；
     * - 未配对的 `)`（「(见 example.com)」中正则吞掉了闭括号）。
     * 已配对的 `)`（维基百科 `/wiki/X_(disambiguation)`）保留不动。
     */
    private fun trimTrailingPunctuation(value: String): String {
        var v = value
        // 半角句点：仅「裸域名（无路径/查询/片段）」视作句尾标点剥离；
        // 带路径的 URL 尾点可能是路径段本体（example.com/path/name.），保留。
        // 与 LinkTokenizer.canStripSuffix 同口径（残留项 3）。
        if (!hasUrlBody(v)) v = v.trimEnd('.')
        while (v.endsWith(')')) {
            val opens = v.count { it == '(' }
            val closes = v.count { it == ')' }
            if (opens >= closes) break // 括号已配对（或只有开括号），属于链接的一部分
            v = v.dropLast(1)
            if (!hasUrlBody(v)) v = v.trimEnd('.')
        }
        return v
    }

    /** URL 是否带路径 / 查询 / 片段（scheme 之后出现 / ? # 任一），与 LinkTokenizer 同口径 */
    private fun hasUrlBody(s: String): Boolean {
        val body = s.substringAfter("://", s)
        return body.any { it == '/' || it == '?' || it == '#' }
    }

    private fun Result.add(info: LinkInfo) {
        all.add(info)
        if (LinkInfo.isHttpUrl(info.url)) httpLinks.add(info) else nonHttpLinks.add(info)
    }

    /**
     * 严格 URL 判定（二维码内容专用，审查 P0-4）。
     *
     * parse(wholeText=true) 的宽松口径是给 ACTION_VIEW 用的——系统既然以 VIEW 拉起，
     * data 必然是链接；但拿它判二维码会把任意非空文本都当成链接，普通文本 /
     * Wi-Fi（WIFI:S:...;;）/ 联系人（BEGIN:VCARD...）二维码全部误判，「不含链接则
     * 复制内容」分支不可达。这里要求：无空白、带协议头或裸域名形态、排除纯数字。
     */
    fun isStrictUrl(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return false
        if (PURE_NUMBER.matches(s)) return false
        return STRICT_SCHEME.matches(s) || STRICT_DOMAIN.matches(s)
    }

    /**
     * 从用户输入里提取纯 host（域名规则页与域名管理页共用 — 审查 P2#5）。
     * 容忍粘贴完整 URL：没协议头时补 https://；取 host 后小写返回，空返回 ""。
     */
    fun extractHost(input: String): String {
        val raw = input.trim()
        if (raw.isEmpty()) return ""
        val withScheme = if (!raw.contains("://")) "https://$raw" else raw
        val host = runCatching { Uri.parse(withScheme).host }.getOrNull()
        return host?.lowercase()?.takeIf { it.isNotEmpty() } ?: ""
    }
}
