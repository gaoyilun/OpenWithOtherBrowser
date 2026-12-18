package com.elleng.openwithotherbrowser.ui

import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Parcelable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.LinkParser
import com.elleng.openwithotherbrowser.data.LinkInfo
import com.elleng.openwithotherbrowser.databinding.ActivityMultiLinkBinding
import com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity
import com.elleng.openwithotherbrowser.ui.base.Md3
import com.elleng.openwithotherbrowser.ui.base.SystemBars

/**
 * 多链接选择页。
 *
 * 对位 chenmc 的 BrowserSelectActivity2：分享文本里含有多条链接时，
 * 先列出来让用户挑一条；不挑也可以——默认选中第一条 http 链接，
 * 倒计时结束后自动用首选 App 打开它。
 *
 * 注意：chenmc 在切换链接时**不会**重启倒计时（b() → q0() → H0()，
 * 而 H0 在面板已显示时直接返回），这里保持同样行为。
 */
class MultiLinkActivity : BaseResolveActivity() {

    private var contentBinding: ActivityMultiLinkBinding? = null
    private lateinit var httpLinks: List<LinkInfo>
    private lateinit var noHttpLinks: List<LinkInfo>

    override fun createContentView(parent: ViewGroup): View {
        val binding = ActivityMultiLinkBinding.inflate(layoutInflater, parent, false)
        contentBinding = binding
        // 内容区铺满全屏（在面板之下），顶部要避开状态栏
        SystemBars.padTop(binding.root)
        return binding.root
    }

    override fun resolveTarget(incoming: Intent): LinkInfo? {
        if (incoming.action != BottomSheetActivity.ACTION_HANDLE_LINKS) return null

        val http = incoming.parcelableList<LinkInfo>(BottomSheetActivity.EXTRA_HTTP_LINKS)
        val noHttp = incoming.parcelableList<LinkInfo>(BottomSheetActivity.EXTRA_NO_HTTP_LINKS)
        if (http.isEmpty() && noHttp.isEmpty()) return null

        httpLinks = http
        noHttpLinks = noHttp
        return http.firstOrNull() ?: noHttp.last()
    }

    override fun onTargetChanged(link: LinkInfo) {
        super.onTargetChanged(link)
        val binding = contentBinding ?: return

        binding.tvLink.movementMethod = LinkMovementMethod.getInstance()
        binding.tvLink.text = buildNumberedLinks()

        val sharedText = intent.getStringExtra(BottomSheetActivity.EXTRA_SHARED_TEXT).orEmpty()
        binding.tvSharedText.movementMethod = LinkMovementMethod.getInstance()
        binding.tvSharedText.text = buildSharedText(sharedText)
    }

    /** http 链接按序在前，非 http 链接倒序在后（chenmc 的排列顺序） */
    private fun buildNumberedLinks(): CharSequence {
        val ssb = SpannableStringBuilder()
        var number = 1

        httpLinks.forEachIndexed { i, link ->
            ssb.appendNumbered(number++, link, focused = i == 0)
        }
        for (i in noHttpLinks.lastIndex downTo 0) {
            val isFocused = httpLinks.isEmpty() && i == noHttpLinks.lastIndex
            ssb.appendNumbered(number++, noHttpLinks[i], focused = isFocused)
        }
        // 去掉末尾多余的换行
        return if (ssb.isNotEmpty()) ssb.subSequence(0, ssb.length - 1) else ssb
    }

    private fun SpannableStringBuilder.appendNumbered(
        number: Int,
        link: LinkInfo,
        focused: Boolean
    ) {
        append(String.format(LINK_PREFIX, number))
        val span = SpannableString(link.raw)
        span.setSpan(
            object : ClickableSpan() {
                override fun onClick(widget: View) = selectLink(link)
                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = false
                    ds.typeface = Typeface.DEFAULT_BOLD
                }
            },
            0,
            link.raw.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        span.setSpan(
            ForegroundColorSpan(
                // MD3 语义色：普通链接用 primary，当前聚焦（默认选中）的那条用 tertiary 区分
                resolveThemeColor(if (focused) COLOR_FOCUSED_ATTR else COLOR_LINK_ATTR)
            ),
            0,
            link.raw.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        append(span)
        append('\n')
    }

    /** 把分享原文里的链接都做成可点（chenmc 的 M0） */
    private fun buildSharedText(text: String): CharSequence {
        if (text.isEmpty()) return text

        val ssb = SpannableStringBuilder()
        // 复用 LinkParser 的抽取与尾部标点规则，并保留原文偏移（审查 P2-10）
        var cursor = 0
        for (match in LinkParser.findLinks(text)) {
            ssb.append(text.substring(cursor, match.range.first))
            val link = match.link
            val span = SpannableString(link.raw)
            span.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) = selectLink(link)
                    override fun updateDrawState(ds: TextPaint) {
                        ds.isUnderlineText = false
                        ds.typeface = Typeface.DEFAULT_BOLD
                    }
                },
                0,
                link.raw.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            span.setSpan(
                ForegroundColorSpan(resolveThemeColor(COLOR_LINK_ATTR)),
                0,
                link.raw.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.append(span)
            cursor = match.range.last + 1
        }
        ssb.append(text.substring(cursor))
        return ssb
    }

    private fun selectLink(link: LinkInfo) {
        targetLink = link
        onTargetChanged(link)
        refreshCandidates()
        // 面板若还没显示（例如倒计时为 0 被秒开路径跳过了），这里补上
        if (binding.grayBackground.visibility != View.VISIBLE) showSheet()
    }

    private inline fun <reified T : Parcelable> Intent.parcelableList(key: String): List<T> {
        return if (Build.VERSION.SDK_INT >= 33) {
            getParcelableArrayListExtra(key, T::class.java) ?: emptyList()
        } else {
            @Suppress("DEPRECATION")
            getParcelableArrayListExtra(key) ?: emptyList()
        }
    }

    /**
     * 解析主题里的 MD3 语义色。用于给可点链接上色——不再用硬编码色值，
     * 以便跟随 Material You 动态取色与深色模式。
     */
    private fun resolveThemeColor(attr: Int): Int {
        val typedValue = android.util.TypedValue()
        theme.resolveAttribute(attr, typedValue, true)
        return typedValue.data
    }

    companion object {
        private val COLOR_LINK_ATTR = Md3.PRIMARY
        private val COLOR_FOCUSED_ATTR = Md3.TERTIARY
        private const val LINK_PREFIX = "[%d] "
    }
}
