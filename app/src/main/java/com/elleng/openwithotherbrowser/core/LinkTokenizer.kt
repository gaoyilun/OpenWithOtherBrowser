package com.elleng.openwithotherbrowser.core

import com.elleng.openwithotherbrowser.data.LinkInfo
import java.util.Locale

/**
 * 链接分词：把「被刻意分词 / 插入干扰字符」的链接拆成可勾选的片段，
 * 用户去掉干扰片段后拼回真实链接。
 *
 * 设计要点（见设计稿）：
 * - 按 URL 段区别分词：协议整体、域名按点、路径按 /、查询按 ? &。
 * - 干扰判定分级：确定干扰（提示词 / 全角句号 / 零宽 / 包裹标点）默认不选中；
 *   中文按位置判定（host 段不选，query 值选）；字母替换不处理，留给用户手动编辑。
 * - 本对象是纯逻辑，不依赖 Android UI，便于单元测试。
 */
object LinkTokenizer {

    /** 片段类型 */
    enum class Kind {
        SCHEME,      // 协议 http://
        HOST,        // 域名（含尾随点 / 或注册域+TLD）
        PATH,        // 路径（含前导 /）
        DELIMITER,   // ? 或 & 或 # 等分隔符
        PARAM,       // 参数 名=值
        FRAGMENT,    // 片段
        PREFIX,      // 链接前的包裹字符
        SUFFIX,      // 链接后的包裹字符
        HINT,        // 提示词（删 / 去 / 除 / 掉 等）
        NOISE,       // 其他干扰（零宽 / emoji / 全角句号 / 空白）
        TEXT         // 普通文本片段
    }

    /** 一个可勾选片段 */
    data class Token(
        val text: String,
        val kind: Kind,
        val selected: Boolean,
        val editable: Boolean = true
    ) {
        /** 是否要触发字体删除线（未选中的干扰片段） */
        val struck: Boolean get() = !selected
    }

    data class Result(
        val tokens: List<Token>,
        /** 是否检测到干扰——决定是否值得进入分词态 */
        val hasInterference: Boolean
    ) {
        /**
         * 拼接所有选中片段得到的链接原文。必须是派生属性而非构造参数：
         * 勾选/画笔式多选/编辑片段都会 copy(tokens=...)，若 joined 留在构造参数里
         * 就会一直是初始值，保存时丢掉用户的最新勾选。
         */
        val joined: String
            get() = tokens.filter { it.selected }.joinToString("") { it.text }

        val hasChineseSelected: Boolean
            get() = tokens.any { it.selected && containsCjk(it.text) }
    }

    /**
     * 提示词词根。注意：这些字**单独出现时不一定**是干扰——
     * 「都是好去处」的「去」、「除了日本」的「除」就是正文本身。
     * 判定不能只看字面，必须结合上下文：是否独立成段、是否嵌在英文单词内部。
     */
    private val HINT_ROOTS = listOf(
        "删除", "删掉", "删去", "去掉", "去除", "移除", "删", "去", "除", "掉"
    )

    /** 提示词短语里允许出现的填充字（如「删除这几个字」「删掉中文」） */
    private val HINT_FILLER = "这几个字中文的链接后请把掉除去删些".toSet()

    /** 链接结构分隔符 */
    private const val DELIMS = ":/?#&="

    /** 合法 scheme 名：RFC 3986（字母开头，仅字母 / 数字 / + - .），用于 "://" 误判拦截 */
    private val SCHEME_NAME_RE = Regex("[A-Za-z][A-Za-z0-9+.-]*")

    /**
     * 主入口：把一段（可能带干扰的）链接文本分词。
     *
     * @param input 原始文本（可能含前后缀包裹、干扰字符）
     */
    fun tokenize(input: String): Result {
        if (input.isEmpty()) return Result(emptyList(), false)

        // 0. 预处理：全角句号转半角（CleanUrl 同款），并标记干扰
        val hadFullWidthDot = input.contains('。')
        var work = input.replace('。', '.').trim()

        // 1. 拆分首尾包裹标点（.https://x. 、【https://x】 等）。
        // ⚠️ 剥离前先校验「剥完剩下的部分仍是合法 URL」；尾部配对 `)`、带路径 URL
        // 结尾的 `.` 都是链接本体，不能当包裹标点摘掉（审查 #22 / P0-3，逐字符判定
        // 见 canStripSuffix）。
        val endedWithFullWidthDot = input.trimEnd().endsWith('。')
        var prefix = ""
        var suffix = ""
        val wrapChars = charArrayOf('.', '。', '，', ',', '；', ';', '【', '】', '「', '」', '《', '》', '“', '”', '"', '\'', '（', '）', '(', ')', '、', '|')
        while (work.isNotEmpty() && work.first() in wrapChars && looksLikeUrl(work.drop(1))) {
            prefix += work.first()
            work = work.drop(1)
        }
        while (work.isNotEmpty() && work.last() in wrapChars && canStripSuffix(work, endedWithFullWidthDot)) {
            suffix = work.last() + suffix
            work = work.dropLast(1)
        }

        val tokens = mutableListOf<Token>()
        if (prefix.isNotEmpty()) tokens += Token(prefix, Kind.PREFIX, selected = false, editable = false)

        // 1. 按字符类别做粗切：把「结构 ASCII 段」「中文段」「提示词」「噪声」分开
        val chunks = coarseSplit(work)

        // 2. 识别结构段（协议 / 域名 / 路径 / 查询 / 片段），生成结构 token
        val structural = buildStructuralTokens(chunks)

        tokens += structural.first
        if (suffix.isNotEmpty()) tokens += Token(suffix, Kind.SUFFIX, selected = false, editable = false)

        // 3. 统计是否有干扰
        val hasInterference = hadFullWidthDot || tokens.any { t ->
            when (t.kind) {
                Kind.HINT, Kind.NOISE, Kind.PREFIX, Kind.SUFFIX -> true
                // 被判为干扰、默认没选中的中文段
                Kind.TEXT -> containsCjk(t.text) && !t.selected
                Kind.HOST, Kind.PATH, Kind.PARAM -> hasZeroWidth(t.text)
                else -> false
            }
        }

        return Result(tokens, hasInterference)
    }

    /**
     * 粗切：把输入切成「结构片段」与「干扰片段」。
     *
     * 规则：
     * - 零宽字符、全角句号、emoji、空白 → NOISE
     * - 中文串 → 若整体是提示词，HINT；否则 TEXT（位置判定时再决定）
     * - 其余可见 ASCII（含 URL 结构符）→ STRUCT（保持原样，后续按结构再切）
     *
     * emoji / CJK 扩展 B 区汉字是代理对（2 个 Char），按码点（codePointAt）遍历
     * 才能正确归类与整体消费（审查 #21 / #369-372）。
     */
    private data class Chunk(val text: String, val type: ChunkType)
    private enum class ChunkType { STRUCT, CJK, HINT, NOISE }

    private fun coarseSplit(text: String): List<Chunk> {
        val out = mutableListOf<Chunk>()
        val buf = StringBuilder()
        fun flushStruct() {
            if (buf.isNotEmpty()) {
                out += Chunk(buf.toString(), ChunkType.STRUCT)
                buf.setLength(0)
            }
        }

        var i = 0
        while (i < text.length) {
            val c = text[i]
            val cp = text.codePointAt(i)
            when {
                isZeroWidth(c) || isEmojiOrSymbolCp(cp) || c.isWhitespace() || c == '。' -> {
                    flushStruct()
                    val sb = StringBuilder()
                    while (i < text.length) {
                        val c2 = text[i]
                        val cp2 = text.codePointAt(i)
                        if (!(isZeroWidth(c2) || isEmojiOrSymbolCp(cp2) || c2.isWhitespace() || c2 == '。')) break
                        if (Character.isSupplementaryCodePoint(cp2)) sb.append(text[i], text[i + 1])
                        else sb.append(c2)
                        i += Character.charCount(cp2)
                    }
                    out += Chunk(sb.toString(), ChunkType.NOISE)
                }
                isCjkCp(cp) -> {
                    flushStruct()
                    val sb = StringBuilder()
                    while (i < text.length && isCjkCp(text.codePointAt(i))) {
                        val cp2 = text.codePointAt(i)
                        if (Character.isSupplementaryCodePoint(cp2)) sb.append(text[i], text[i + 1])
                        else sb.append(text[i])
                        i += Character.charCount(cp2)
                    }
                    val s = sb.toString()
                    val type = if (isHintPhrase(s)) ChunkType.HINT else ChunkType.CJK
                    out += Chunk(s, type)
                }
                else -> {
                    buf.append(c); i++
                }
            }
        }
        flushStruct()
        return out
    }

    /**
     * 剩余字符串是否仍「像 URL」：有协议头，或含「标签.标签」形态的域名段。
     * 用于包裹标点剥离前的合法性校验（审查 #22）。
     */
    private fun looksLikeUrl(s: String): Boolean {
        if (s.isEmpty()) return false
        if (s.contains("://")) return true
        return Regex("^[A-Za-z0-9\\-]+(\\.[A-Za-z0-9\\-]+)+").containsMatchIn(s)
    }

    /**
     * 尾部包裹标点能否剥离（审查 P0-3）。除「剥完仍像 URL」外，按字符加判：
     * - `)` / `）`：与 LinkParser.trimTrailingPunctuation 同口径的括号平衡判断——
     *   闭括号多于开括号（未配对）才剥；配对的尾括号是链接本体
     *   （https://en.wikipedia.org/wiki/X_(disambiguation)）。
     * - `.`：全角句号 `。`（预处理已转半角）从不属于 URL，照剥；半角句点仅在
     *   URL 不带路径 / 查询 / 片段时视为句尾标点——带路径时尾点可能是路径段本体
     *   （https://example.com/path/name.）。
     */
    private fun canStripSuffix(work: String, endedWithFullWidthDot: Boolean): Boolean {
        val rest = work.dropLast(1)
        if (!looksLikeUrl(rest)) return false
        return when (work.last()) {
            ')', '）' -> {
                val opens = work.count { it == '(' || it == '（' }
                val closes = work.count { it == ')' || it == '）' }
                closes > opens
            }
            '.' -> endedWithFullWidthDot || !hasUrlBody(rest)
            else -> true
        }
    }

    /** URL 是否带路径 / 查询 / 片段（scheme 之后出现 / ? # 任一） */
    private fun hasUrlBody(s: String): Boolean {
        val body = s.substringAfter("://", s)
        return body.any { it == '/' || it == '?' || it == '#' }
    }

    /**
     * 结构切分：把 STRUCT 段按 URL 语法切成协议 / 域名 / 路径 / 查询 / 片段；
     * 干扰 chunk 原样插入其间。返回 (tokens, 是否需要二次确认的中文 query 值标记)。
     */
    private fun buildStructuralTokens(chunks: List<Chunk>): Pair<List<Token>, Boolean> {
        val out = mutableListOf<Token>()

        // 先把连续的 STRUCT 合并，方便识别 URL 结构
        // 但中间夹了 HINT 的情况要保留，故逐块处理并维护「当前所处 URL 段」状态
        var section = Section.HOST

        for ((idx, chunk) in chunks.withIndex()) {
            when (chunk.type) {
                ChunkType.NOISE -> {
                    out += Token(chunk.text, Kind.NOISE, selected = false, editable = true)
                }
                ChunkType.HINT -> {
                    out += Token(chunk.text, Kind.HINT, selected = false, editable = true)
                }
                ChunkType.CJK -> {
                    // 中文段判定：看它是否被夹在英文单词内部，而不是看字面
                    val leftAscii = prevContent(chunks, idx)?.let { endsWithAsciiLetter(it) } ?: false
                    val rightAscii = nextContent(chunks, idx)?.let { startsWithAsciiLetter(it) } ?: false
                    val selected = judgeCjkRun(chunk.text, section, leftAscii, rightAscii)
                    out += Token(chunk.text, Kind.TEXT, selected = selected, editable = true)
                }
                ChunkType.STRUCT -> {
                    // 结构状态跨 chunk 传递：中文把 ASCII 段截断后，
                    // 后半截仍要按「整个链接当前所处的段」解析，而不是重新从头当域名
                    section = consumeStructural(chunk.text, section, out)
                }
            }
        }
        return out to false
    }

    private enum class Section { HOST, PATH, QUERY_KEY, QUERY_VALUE, FRAGMENT }

    /**
     * 中文段（最长连续中文）的默认取舍。
     *
     * 判定单位是「一段连续中文」而不是「一个字」：段长 ≥ 2 时与相邻汉字构成词组，
     * 从而豁免「单字被塞进英文单词」的判定（`都是好去处` / `除了日本`）。
     *
     * host 段按 **label** 判定，与 Chrome 的 IDN 显示策略同构：
     * - label 纯中文（`例子.中国` / `www.例子.中国`）→ 中文域名本体，保留
     * - 同一 label 内与英文字母交错（`exa去mple.com` / `co除m`）→ 插入干扰，不选中
     *
     * 其余段：
     * - 段长 = 1 且左右都是英文字母（`wel去come` / `as除ia`）→ 不选中
     * - 段长 = 1 其余情况、段长 ≥ 2 → 选中
     */
    private fun judgeCjkRun(text: String, section: Section, leftAscii: Boolean, rightAscii: Boolean): Boolean {
        return if (section == Section.HOST) {
            // 只要有一侧紧邻英文字母（未被 . 隔开），就说明它跟英文同属一个 label
            !(leftAscii || rightAscii)
        } else {
            if (text.length >= 2) true else !(leftAscii && rightAscii)
        }
    }

    /** 跳过 NOISE 找前一个有效 chunk（零宽字符不该影响「是否嵌在单词里」的判断） */
    private fun prevContent(chunks: List<Chunk>, from: Int): Chunk? {
        var j = from - 1
        while (j >= 0) {
            if (chunks[j].type != ChunkType.NOISE) return chunks[j]
            j--
        }
        return null
    }

    private fun nextContent(chunks: List<Chunk>, from: Int): Chunk? {
        var j = from + 1
        while (j < chunks.size) {
            if (chunks[j].type != ChunkType.NOISE) return chunks[j]
            j++
        }
        return null
    }

    /**
     * 该 chunk 结尾是否是英文字母——判定「中文是否与英文同属一个 label」用。
     * 只看字母不看数字：`例子123.中国` 是合法的汉字+数字 IDN，不应被判为干扰。
     */
    private fun endsWithAsciiLetter(c: Chunk): Boolean {
        if (c.type != ChunkType.STRUCT) return false
        val ch = c.text.lastOrNull() ?: return false
        return ch.code < 128 && ch.isLetter()
    }

    private fun startsWithAsciiLetter(c: Chunk): Boolean {
        if (c.type != ChunkType.STRUCT) return false
        val ch = c.text.firstOrNull() ?: return false
        return ch.code < 128 && ch.isLetter()
    }

    /**
     * 消费一段纯 STRUCT ASCII 文本，token 追加进 out，返回处理完后的段状态。
     *
     * 关键：**状态由调用方传入并接续**。中文插在链接中间会把 ASCII 切成两半，
     * 后半截不能重新从头当域名解析，必须接着前一段的段状态继续。
     *
     * 规则示例：
     * http://example.a.org/are/you?ok=1&thank-you=0
     * → http:// | example. | a.org | /are | /you | ? | ok=1 | & | thank-you=0
     *
     * 域名的点归前一块（example.），最后两段合并（a.org）：
     * a.b.example.com → a. | b. | example.com
     */
    private fun consumeStructural(text: String, start: Section, out: MutableList<Token>): Section {
        var section = start
        var i = 0

        // 协议与域名只在「链接开头」识别。
        // "://" 前必须是合法 scheme 名（字母开头，仅字母/数字/+-.）：
        // 否则 query/path 里出现的 "redirect=a://b" 会被误判成协议头（审查 P2）。
        if (section == Section.HOST) {
            val schemeIdx = text.indexOf("://")
            if (schemeIdx > 0 && SCHEME_NAME_RE.matches(text.substring(0, schemeIdx))) {
                out += Token(text.substring(0, schemeIdx + 3), Kind.SCHEME, selected = true, editable = false)
                i = schemeIdx + 3
            }
            var hostEnd = text.length
            var j = i
            while (j < text.length) {
                if (text[j] in "/?#") { hostEnd = j; break }
                j++
            }
            if (hostEnd > i) {
                splitHost(text.substring(i, hostEnd)).forEach { (t, k) ->
                    out += Token(t, k, selected = true, editable = true)
                }
                i = hostEnd
            }
        }

        // 之后逐段：路径 / 参数 / 分隔符
        while (i < text.length) {
            when (text[i]) {
                '/' -> {
                    var end = i + 1
                    while (end < text.length && text[end] !in "/?#") end++
                    out += Token(text.substring(i, end), Kind.PATH, selected = true, editable = true)
                    section = Section.PATH
                    i = end
                }
                '?' -> {
                    out += Token("?", Kind.DELIMITER, selected = true, editable = false)
                    section = Section.QUERY_KEY
                    i++
                }
                '&' -> {
                    out += Token("&", Kind.DELIMITER, selected = true, editable = false)
                    section = Section.QUERY_KEY
                    i++
                }
                '#' -> {
                    out += Token("#", Kind.DELIMITER, selected = true, editable = false)
                    section = Section.FRAGMENT
                    i++
                }
                else -> {
                    // query 的 key 段在 '=' 处停止，让赋值号单独成块（key │ = │ value）；
                    // 其余段（含 query 的 value、path、fragment）里 '=' 属于数据，不拆——
                    // 如 __biz=MzI3NTM5ODQ2NQ== 的尾部 ==、pass_ticket 的 %3D 必须整体保留。
                    val stop = if (section == Section.QUERY_KEY) "/?#&=" else "/?#&"
                    var end = i
                    while (end < text.length && text[end] !in stop) end++
                    val body = text.substring(i, end)
                    if (body.isNotEmpty()) {
                        val kind = when (section) {
                            Section.HOST -> Kind.HOST
                            Section.PATH -> Kind.PATH
                            Section.QUERY_KEY, Section.QUERY_VALUE -> Kind.PARAM
                            Section.FRAGMENT -> Kind.FRAGMENT
                        }
                        out += Token(body, kind, selected = true, editable = true)
                        i = end
                    }
                    // 仅 query 的 key 后紧跟 '=' 时切出赋值号，转入 value 段
                    if (section == Section.QUERY_KEY && i < text.length && text[i] == '=') {
                        out += Token("=", Kind.DELIMITER, selected = true, editable = false)
                        section = Section.QUERY_VALUE
                        i++
                    }
                }
            }
        }
        return section
    }

    /** 域名分词：点归前一块，最后两段合并 */
    private fun splitHost(host: String): List<Pair<String, Kind>> {
        val labels = host.split('.').filter { it.isNotEmpty() }
        if (labels.isEmpty()) return listOf(host to Kind.HOST)
        if (labels.size <= 2) return listOf(host to Kind.HOST)
        val out = mutableListOf<Pair<String, Kind>>()
        for (idx in 0 until labels.size - 2) {
            out += (labels[idx] + ".") to Kind.HOST
        }
        out += (labels[labels.size - 2] + "." + labels[labels.size - 1]) to Kind.HOST
        return out
    }

    private fun isCjk(c: Char): Boolean = isCjkCp(c.code)

    /**
     * 按**码点**判定 CJK（审查 P2：扩展 B 区 0x20000+ 的汉字是代理对，
     * 单 Char 判定永远不可达）。BMP 区用 Char.code 等价判定。
     */
    private fun isCjkCp(cp: Int): Boolean {
        return cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0xF900..0xFAFF ||
            cp in 0x20000..0x2EBEF || cp in 0x2F800..0x2FA1F
    }

    private fun isZeroWidth(c: Char): Boolean {
        val v = c.code
        return v == 0x200B || v == 0x200C || v == 0x200D || v == 0xFEFF ||
            v == 0x2060 || v == 0x00AD || v == 0x202F || v == 0x200E || v == 0x200F
    }

    /** emoji / 常见装饰符号（含全角标点，但不含 . / ? & = : 这些结构符）。按码点判定。 */
    private fun isEmojiOrSymbolCp(cp: Int): Boolean {
        if (Character.isSupplementaryCodePoint(cp)) {
            // 代理对只可能是 emoji 区段（BMP 内的装饰符号在下方按单 Char 命中）
            return cp in 0x1F000..0x1FAFF
        }
        val v = cp
        return v in 0x2600..0x27BF ||
            v in 0xFF00..0xFF65 && v.toChar() !in listOf('：', '／', '？', '＆', '＝') ||
            v.toChar() in charArrayOf('❀', 'の', '￥', '※', '★', '☆', '♪', '×', '·')
    }

    private fun hasZeroWidth(s: String) = s.any { isZeroWidth(it) }

    /** 按码点遍历，扩展 B 区汉字（代理对）也能检出 */
    private fun containsCjk(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (isCjkCp(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /**
     * 中文串是否是「提示词短语」：整体等于某个词根，或以词根开头且其余只由填充字组成。
     * 只对**独立成段**的中文生效；嵌在英文单词里的单字由 [judgeCjkRun] 判定，
     * 这样「除了日本」不会因为以「除」开头就被当成提示词。
     */
    private fun isHintPhrase(s: String): Boolean {
        val lower = s.lowercase(Locale.ROOT)
        val root = HINT_ROOTS.firstOrNull { lower.startsWith(it) } ?: return false
        if (lower.length == root.length) return true
        if (lower.length > 8) return false
        return lower.substring(root.length).all { it in HINT_FILLER }
    }

    /**
     * 判断某段文本里是否含有提示词子串（用于把夹在 URL 结构里的 "删" 单独拆出）。
     * 由 coarseSplit 在遇到中文时按连续串切分，因此 "lanzo删uc" 会切成 STRUCT(lanzo) CJK(删) STRUCT(uc)。
     * 但 "删除" 这样的双字串会整体切出，由 isHintPhrase 判定。
     */
    fun isHintToken(text: String): Boolean = isHintPhrase(text)

    /** 供外部判断某串是否应作为「可疑需确认」的中文内容 */
    fun needsChineseConfirmation(result: Result): Boolean = result.hasChineseSelected
}
