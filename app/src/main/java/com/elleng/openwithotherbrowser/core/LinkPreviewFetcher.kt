package com.elleng.openwithotherbrowser.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 轻量链接预览抓取：自动解析网页标题 + favicon。
 *
 * 全部阻塞调用，必须在非主线程执行（调用方用 lifecycleScope(Dispatchers.IO) 包裹）。
 * 任意一步失败都优雅降级：标题拿不到就返回 null，图标拿不到就返回 null，
 * 上层据此回退到地球图标 / 不显示标题。
 *
 * 取数策略（兼顾命中率与速度）：
 * 1. 先直接试 `https://<host>/favicon.ico`（绝大多数站点都支持）；
 * 2. 再拉取页面 HTML（限长），解析 <title> 与 <link rel="icon" …>；
 * 3. 仍无图标则再退一步试 `http://<host>/favicon.ico`。
 * 跳过 SVG 图标（BitmapFactory 解不了），避免无效图标地址拖慢流程。
 */
object LinkPreviewFetcher {

    private const val CONNECT_TIMEOUT = 10_000
    private const val READ_TIMEOUT = 15_000
    private const val MAX_PREVIEW_BYTES = 512 * 1024
    /** favicon 字节上限（审查 P1-5）：异常站点返回超大图时拒绝解码，防内存峰值 / OOM */
    private const val MAX_ICON_BYTES = 512 * 1024
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    data class Preview(val icon: Bitmap? = null, val title: String? = null)

    /**
     * @param isCancelled 取消探针（审查 P1-5）：阻塞 IO 无法被协程取消中断，
     *   每步网络请求前查一次，链接已切换就不再发起后续请求（favicon → HTML → 页面 icon）。
     */
    fun fetch(rawUrl: String, isCancelled: () -> Boolean = { false }): Preview {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val host = uri?.host
        if (host.isNullOrEmpty()) return Preview()

        var title: String? = null
        var iconBitmap: Bitmap? = null

        // 1) 直接试 https 的 /favicon.ico（最常见、最快）
        if (isCancelled()) return Preview()
        if (iconBitmap == null) iconBitmap = loadIcon("https://$host/favicon.ico")

        // 2) 拉页面 HTML，解析标题与图标地址
        if (isCancelled()) return Preview(iconBitmap)
        val html = fetchHtml(rawUrl)
        if (html != null) {
            if (title == null) title = parseTitle(html)
            if (iconBitmap == null) {
                val iconHref = parseIconHref(html, rawUrl)
                if (iconHref != null && !isCancelled()) iconBitmap = loadIcon(iconHref)
            }
        }

        return Preview(iconBitmap, title)
    }

    private fun fetchHtml(rawUrl: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            var current = rawUrl
            // 手动跟随重定向（含跨 http/https）。
            // 注意：这里必须用显式 while + break/continue，不能用 repeat { return@repeat }——
            // return@repeat 只是结束「当次迭代」而非跳出循环，会导致 200 响应也被重复请求 5 次。
            var redirects = 0
            while (redirects < 5) {
                redirects++
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT
                    readTimeout = READ_TIMEOUT
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "text/html,*/*;q=0.8")
                }
                val code = conn!!.responseCode
                if (code in 300..399) {
                    val loc = conn!!.getHeaderField("Location") ?: break
                    current = resolve(current, loc)
                    conn!!.disconnect()
                    conn = null
                    continue
                } else {
                    break
                }
            }
            if (conn == null) return null
            if (conn!!.responseCode !in 200..299) return null
            val contentType = conn!!.contentType ?: ""
            if (contentType.isNotEmpty() &&
                !contentType.contains("html", true) &&
                !contentType.contains("xml", true)
            ) {
                return null
            }
            readLimited(conn!!.inputStream)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 读取限长 HTML，拿到 </head> 或足够长度即停，避免大页面拖慢解析。
     *  ⚠️ 先按字节累计、最后一次性 UTF-8 解码（审查 P2）：之前每 8KB 块独立解码，
     *  跨块的多字节字符（中文标题）会被截成 U+FFFD 乱码。 */
    private fun readLimited(stream: InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        var headEndFound = false
        val needle = "</head>"
        // 只保留上一块末尾 needle.length-1 字节作为前缀，防标签跨块漏检。
        // 每轮仅对「前缀 + 本块」这一小段做 ASCII 解码比对，不再 out.toByteArray()
        // 全量复制累积内容 —— 后者在 512KB / 8KB 块下会产生 64 次全量大对象拷贝（审查 P1#4）。
        val overlap = ByteArray(needle.length - 1)
        var overlapLen = 0
        while (total < MAX_PREVIEW_BYTES && !headEndFound) {
            val n = stream.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
            val window = ByteArray(overlapLen + n)
            if (overlapLen > 0) System.arraycopy(overlap, 0, window, 0, overlapLen)
            System.arraycopy(buf, 0, window, overlapLen, n)
            if (String(window, Charsets.US_ASCII).contains(needle, ignoreCase = true)) {
                headEndFound = true
            }
            overlapLen = minOf(needle.length - 1, n)
            if (overlapLen > 0) System.arraycopy(buf, n - overlapLen, overlap, 0, overlapLen)
        }
        return String(out.toByteArray(), 0, out.size(), Charsets.UTF_8)
    }

    private fun parseTitle(html: String): String? {
        val matcher = TITLE_PATTERN.matcher(html)
        if (!matcher.find()) return null
        return matcher.group(1)
            ?.replace(Regex("<[^>]+>"), "")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /** 从 <link> 标签里找图标地址，优先 apple-touch-icon / icon，跳过 svg */
    private fun parseIconHref(html: String, baseUrl: String): String? {
        val linkMatcher = LINK_PATTERN.matcher(html)
        var fallback: String? = null
        while (linkMatcher.find()) {
            val tag = linkMatcher.group()
            val relMatcher = REL_PATTERN.matcher(tag)
            if (!relMatcher.find()) continue
            val rel = relMatcher.group(1)?.lowercase() ?: continue
            if ("icon" !in rel && "apple-touch-icon" !in rel && "shortcut" !in rel) continue
            val hrefMatcher = HREF_PATTERN.matcher(tag)
            if (!hrefMatcher.find()) continue
            val href = hrefMatcher.group(1) ?: continue
            // 跳过 data: / javascript: 等非网络地址（部分站点用 data:, 占位图标）
            if (!href.startsWith("http", true) &&
                !href.startsWith("//") &&
                !href.startsWith("/") &&
                !href.startsWith(".")
            ) {
                continue
            }
            if (href.endsWith(".svg", true)) continue
            val resolved = resolve(baseUrl, href)
            if (!resolved.startsWith("http://", true) && !resolved.startsWith("https://", true)) continue
            if ("apple-touch-icon" in rel || "icon" in rel) return resolved
            fallback = resolved
        }
        return fallback
    }

    private val TITLE_PATTERN = java.util.regex.Pattern.compile(
        "<title[^>]*>(.*?)</title>",
        java.util.regex.Pattern.CASE_INSENSITIVE or java.util.regex.Pattern.DOTALL
    )
    private val LINK_PATTERN = java.util.regex.Pattern.compile(
        "<link\\b[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE
    )
    private val REL_PATTERN = java.util.regex.Pattern.compile(
        "rel=[\"']?([^\"'> ]+)[\"']?", java.util.regex.Pattern.CASE_INSENSITIVE
    )
    private val HREF_PATTERN = java.util.regex.Pattern.compile(
        "href=[\"']?([^\"'> ]+)[\"']?", java.util.regex.Pattern.CASE_INSENSITIVE
    )

    /** 把相对/协议相对地址解析成绝对地址 */
    private fun resolve(base: String, rel: String): String {
        if (rel.startsWith("//")) return "https:$rel"
        if (rel.startsWith("http://", true) || rel.startsWith("https://", true)) return rel
        return runCatching { URL(URL(base), rel).toString() }.getOrDefault(rel)
    }

    private fun loadIcon(iconUrl: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(iconUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn!!.responseCode !in 200..299) return null
            val mime = conn!!.contentType ?: ""
            if (mime.contains("svg", true)) return null
            // 大小上限（审查 P1-5）：Content-Length 超限直接拒绝；无该头时流式读取兜底
            if (conn!!.contentLengthLong > MAX_ICON_BYTES) return null
            val bytes = readBytesLimited(conn!!.inputStream, MAX_ICON_BYTES) ?: return null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 限长读满字节流；超过 [max] 返回 null（调用方据此放弃解码） */
    private fun readBytesLimited(stream: InputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > max) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * 取文件大小（字节）。先试 HEAD 的 Content-Length；拿不到再退回
     * `Range: bytes=0-0` 解析响应头 Content-Range（含总大小）。都失败返回 null，
     * 上层据此「不显示」文件大小。
     */
    fun fetchContentLength(rawUrl: String): Long? {
        return runCatching { headContentLength(rawUrl) ?: rangeContentLength(rawUrl) }.getOrNull()
    }

    private fun headContentLength(rawUrl: String): Long? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn!!.responseCode !in 200..399) return null
            conn!!.getHeaderField("Content-Length")?.toLongOrNull()
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun rangeContentLength(rawUrl: String): Long? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Range", "bytes=0-0")
            }
            val code = conn!!.responseCode
            if (code == 206 || code in 200..299) {
                val cr = conn!!.getHeaderField("Content-Range")
                if (cr != null) {
                    // 形如 "bytes 0-0/12345" 或 "bytes */12345"
                    val total = cr.substringAfterLast('/').toLongOrNull()
                    if (total != null && total > 0) return total
                }
                if (code in 200..299) {
                    val cl = conn!!.getHeaderField("Content-Length")?.toLongOrNull()
                    if (cl != null && cl > 0) return cl
                }
            }
            null
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
