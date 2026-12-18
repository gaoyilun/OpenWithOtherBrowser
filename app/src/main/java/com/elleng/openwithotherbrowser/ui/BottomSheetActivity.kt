package com.elleng.openwithotherbrowser.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.LinkParser
import com.elleng.openwithotherbrowser.core.QrImageDecoder
import com.elleng.openwithotherbrowser.data.LinkInfo
import com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 链接选择页主入口。
 *
 * 对位 chenmc 的 BrowserSelectActivity；同时是 LinkSheet 全部 6 个
 * activity-alias（见 AndroidManifest.xml）的 targetActivity。
 */
class BottomSheetActivity : BaseResolveActivity() {

    override fun resolveTarget(incoming: Intent): LinkInfo? {
        val text = extractText(incoming).orEmpty()

        // ACTION_VIEW 场景：整条 URL 即目标（chenmc 的 z2=true）
        val wholeText = incoming.action == Intent.ACTION_VIEW
        val parsed = LinkParser.parse(text, wholeText)

        if (!parsed.hasLink()) {
            Toast.makeText(this, R.string.text_has_no_url, Toast.LENGTH_SHORT).show()
            return null
        }

        // 多链接 → 转交多链接选择页（chenmc 的 L0）
        if (parsed.all.size > 1) {
            val forward = Intent(this, MultiLinkActivity::class.java).apply {
                action = ACTION_HANDLE_LINKS
                putParcelableArrayListExtra(EXTRA_HTTP_LINKS, ArrayList(parsed.httpLinks))
                putParcelableArrayListExtra(EXTRA_NO_HTTP_LINKS, ArrayList(parsed.nonHttpLinks))
                putParcelableArrayListExtra(EXTRA_ALL_LINKS, ArrayList(parsed.all))
                putExtra(EXTRA_SHARED_TEXT, text)
            }
            startActivity(forward)
            // 注意：不要调用 overridePendingTransition(0, 0)。即便这是前向跳转，
            // Android 12+ 下它也可能干扰预测性返回手势；让其走默认转场即可。
            return null
        }

        // 单条：优先 http(s)，否则取非 http 那条（chenmc 的取法）。
        // 用 lastOrNull 兜底：非常规输入 / 解析分支下 nonHttpLinks 可能为空，last() 会抛
        // NoSuchElementException（审查 P0#5）；最终回退到 all 的首项（hasLink 已保证非空）。
        return parsed.httpLinks.firstOrNull()
            ?: parsed.nonHttpLinks.lastOrNull()
            ?: parsed.all.firstOrNull()
    }

    /**
     * 异步解析入口：分享图片时需在后台识别二维码，故在此拦截以 image 为前缀的 MIME 类型
     * （即分享图片）的 SEND 意图，其余（文本 / 链接 / NFC 等）仍走原有同步 [resolveTarget]。
     */
    override fun resolveTargetAsync(incoming: Intent, onResolved: (LinkInfo?) -> Unit) {
        val isImageShare = incoming.action == Intent.ACTION_SEND &&
            incoming.type?.startsWith("image/", ignoreCase = true) == true
        if (!isImageShare) {
            onResolved(resolveTarget(incoming))
            return
        }
        handleSharedImage(incoming, onResolved)
    }

    /**
     * 识别分享图片中的二维码：
     * - 含链接 → 回传 [LinkInfo]，复用现有弹窗流程；
     * - 不含链接 → 复制内容到剪贴板并结束；
     * - 无二维码 / 解析失败 → 提示并结束。
     */
    private fun handleSharedImage(incoming: Intent, onResolved: (LinkInfo?) -> Unit) {
        val uri = if (android.os.Build.VERSION.SDK_INT >= 33) {
            incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            incoming.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
        if (uri == null) {
            Toast.makeText(this, R.string.image_share_no_image, Toast.LENGTH_SHORT).show()
            onResolved(null)
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val texts = runCatching { QrImageDecoder.decode(this@BottomSheetActivity, uri) }
                .getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                when {
                    texts.isEmpty() -> {
                        Toast.makeText(
                            this@BottomSheetActivity,
                            R.string.qr_not_found_in_image,
                            Toast.LENGTH_SHORT
                        ).show()
                        onResolved(null)
                    }
                    // 优先采用其中的链接（多个二维码时，命中链接即视为「含链接」）
                    else -> {
                        val linkText = texts.firstOrNull { isLink(it) }
                        if (linkText != null) {
                            onResolved(LinkInfo(raw = linkText, url = LinkInfo.normalize(linkText)))
                        } else {
                            copyTextToClipboard(texts.joinToString("\n"))
                            Toast.makeText(
                                this@BottomSheetActivity,
                                R.string.qr_text_copied,
                                Toast.LENGTH_SHORT
                            ).show()
                            onResolved(null)
                        }
                    }
                }
            }
        }
    }

    /**
     * 严格 URL 口径判断二维码内容是否为链接（审查 P0-4）。
     * 不能用 parse(wholeText=true)：那条路径把任意非空文本都当链接，
     * 普通文本 / Wi-Fi / 联系人二维码会全部误判，复制分支永远走不到。
     */
    private fun isLink(content: String): Boolean = LinkParser.isStrictUrl(content)

    /**
     * 按入口类型取文本。覆盖 chenmc 的 2 个入口 + LinkSheet 的 4 个入口。
     */
    private fun extractText(incoming: Intent): String? {
        return when (incoming.action) {
            // chenmc + LinkSheet：分享
            Intent.ACTION_SEND -> incoming.getStringExtra(Intent.EXTRA_TEXT)
            // LinkSheet：长按上下文菜单
            Intent.ACTION_PROCESS_TEXT -> incoming.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
                ?.toString()
            // LinkSheet：网页搜索
            Intent.ACTION_WEB_SEARCH -> incoming.getStringExtra(android.app.SearchManager.QUERY)
            // chenmc + LinkSheet：点击链接 / NFC
            Intent.ACTION_VIEW,
            ACTION_NDEF -> incoming.dataString
            else -> incoming.dataString ?: incoming.getStringExtra(Intent.EXTRA_TEXT)
        }
    }

    companion object {
        const val ACTION_HANDLE_LINKS = "HANDLE_LINKS"
        const val EXTRA_HTTP_LINKS = "HTTP_LINKS"
        const val EXTRA_NO_HTTP_LINKS = "NO_HTTP_LINKS"
        const val EXTRA_ALL_LINKS = "ALL_LINKS"
        const val EXTRA_SHARED_TEXT = "SHARED_TEXT"

        private const val ACTION_NDEF = "android.nfc.action.NDEF_DISCOVERED"
    }
}
