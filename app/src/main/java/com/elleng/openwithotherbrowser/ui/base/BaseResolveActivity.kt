package com.elleng.openwithotherbrowser.ui.base

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import android.provider.MediaStore
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.FileProvider
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.elleng.openwithotherbrowser.R
import android.text.SpannableString
import android.text.InputFilter
import android.text.style.StrikethroughSpan
import com.google.android.material.chip.Chip
import com.elleng.openwithotherbrowser.core.LinkTokenizer
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.core.Countdown
import com.elleng.openwithotherbrowser.core.LinkPreviewFetcher
import com.elleng.openwithotherbrowser.core.PreferredResolver
import com.elleng.openwithotherbrowser.core.UsageStatsHelper
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.LinkInfo
import com.elleng.openwithotherbrowser.data.PreferredApp
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.databinding.ActivityBottomSheetBinding
import com.elleng.openwithotherbrowser.ui.LazyAppChooserAdapter
import com.elleng.openwithotherbrowser.ui.ResolveAdapter
import com.elleng.openwithotherbrowser.ui.ResolveEntry
import com.elleng.openwithotherbrowser.ui.SettingsActivity
import com.elleng.openwithotherbrowser.ui.DomainNameActivity
import com.google.android.material.bottomsheet.BottomSheetBehavior
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * 链接选择流程的公共基类。
 *
 * 对位 chenmc 的 a1.g（模板方法基类）：BottomSheet 装配、候选列表刷新、
 * 倒计时启停、长按菜单、跳转与生命周期自清理都在这里，子类只需提供
 * 「目标链接从哪来」和「要不要插一层内容视图」。
 */
abstract class BaseResolveActivity : AppCompatActivity() {

    protected lateinit var binding: ActivityBottomSheetBinding
    protected lateinit var sheetBehavior: BottomSheetBehavior<View>
    protected lateinit var adapter: ResolveAdapter

    /** 链接卡片的标题/链接是否已展开为多行（点击文本区切换） */
    private var linkExpanded = false

    protected var targetLink: LinkInfo? = null
    protected var preferred: PreferredApp = PreferredApp("", PreferredApp.TYPE_DEFAULT)

    /** 主线程 Handler（冷启动可见性补查用） */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 防止返回手势动画期间重复触发退出 */
    private var dismissing = false

    /**
     * 复位面板到 HIDDEN 时抑制 BottomSheetCallback 里的 finish：
     * 重复唤醒需要把面板收回初始态再重新装载，此时不能当作「用户收起面板」而结束自己。
     */
    private var suppressHiddenFinish = false

    /**
     * 装载代际：每次装载新入参自增，异步解析（图片二维码识别）的过期回调据此丢弃。
     * 重复唤醒时上一份入参可能仍在后台识别，若不作废会写回旧链接、重复分发。
     */
    private var loadGeneration = 0

    /**
     * 候选刷新任务句柄：同一时刻只允许一个刷新存活。
     * 新刷新启动或新一轮装载时先取消旧任务，旧链接的解析结果不得回写新 UI（审查 P0-1）。
     */
    private var refreshJob: Job? = null

    /** 链接预览抓取任务（文件大小 / 标题 / favicon）：链接切换时取消旧请求（审查 P1-5） */
    private var previewJob: Job? = null

    /** 关闭动画结束后的 finish 回调；重复唤醒时撤销，避免误关新装载的面板 */
    private val dismissFinishRunnable = Runnable { finishQuietly() }

    /** 链接预览抓取令牌：链接切换时自增，过期结果不再写回 UI */
    private var previewToken = 0

    /** 去设置页时置位，避免 onStop 把自己杀掉（对应 chenmc 的 f12w） */
    protected var leavingToSettings = false

    /** 当前分词结果（仅分词态 / 编辑态使用） */
    private var tokenResult: LinkTokenizer.Result? = null
    /** 正在编辑的 token 下标；-1 表示编辑整段 */
    private var editingTokenIndex = -1
    /** 当前是否处于分词态——驱动编辑按钮的切换态与重复点击退出 */
    private var inTokenMode = false

    /** 滑动多选：起始 token 下标、是否已进入滑动 */
    private var dragStartIndex = -1
    private var dragActivated = false
    private var dragDownX = 0f
    private var dragDownY = 0f
    /** 多选拖动时手指当前屏幕坐标，供限高滚动区边缘自动滚动定位 */
    private var dragPointerX = 0f
    private var dragPointerY = 0f
    /**
     * 画笔式多选：手指最后处理的片段下标、当前划动方向（1 向后 / -1 向前 / 0 未定）。
     * 同向移动只切换新跨过的片段；折返时连上一位置一起切换，实现「划回去取消」。
     */
    private var dragLastPainted = -1
    private var dragDirection = 0
    /** 边缘自动滚动方向：-1 向上、1 向下、0 停止 */
    private var autoScrollDir = 0
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }


    /**
     * 多选拖到限高滚动区（tokenChipScroll）上下边缘时自动滚动，
     * 让后续片段进入视野并可继续被选中。拖动多选申请了 disallowIntercept，
     * NestedScrollView 不会自行滚动，必须手动 scrollBy。
     */
    private val chipAutoScroll = object : Runnable {
        override fun run() {
            // 分词总开关关闭时不应有任何分词逻辑在跑（正常链接根本不会进入分词态）
            if (!Prefs.isTokenizerEnabled(this@BaseResolveActivity)) {
                stopChipAutoScroll()
                return
            }
            if (!dragActivated || autoScrollDir == 0 || tokenResult == null) return
            val scroll = binding.tokenChipScroll
            val before = scroll.scrollY
            val step = (8 * resources.displayMetrics.density).toInt() * autoScrollDir
            scroll.scrollBy(0, step)
            if (scroll.scrollY != before) {
                // 手指屏幕坐标不变，滚动后重新定位其下的片段并续选
                val cur = chipIndexAt(dragPointerX, dragPointerY)
                if (cur >= 0) paintDragRange(cur)
            }
            mainHandler.postDelayed(this, 16L)
        }
    }

    /** 手指进入滚动区上下边缘感应带时启动自动滚动；离开或到边界则停止 */
    private fun updateChipAutoScroll() {
        val scroll = binding.tokenChipScroll
        if (scroll.visibility != View.VISIBLE) {
            stopChipAutoScroll()
            return
        }
        val loc = IntArray(2)
        scroll.getLocationOnScreen(loc)
        val edge = (48 * resources.displayMetrics.density).toInt()
        val inBandX = dragPointerX >= loc[0] && dragPointerX <= loc[0] + scroll.width
        val newDir = when {
            !inBandX -> 0
            dragPointerY <= loc[1] + edge && scroll.canScrollVertically(-1) -> -1
            dragPointerY >= loc[1] + scroll.height - edge && scroll.canScrollVertically(1) -> 1
            else -> 0
        }
        if (newDir == autoScrollDir) return
        autoScrollDir = newDir
        mainHandler.removeCallbacks(chipAutoScroll)
        if (newDir != 0) mainHandler.postDelayed(chipAutoScroll, 16L)
    }

    private fun stopChipAutoScroll() {
        autoScrollDir = 0
        mainHandler.removeCallbacks(chipAutoScroll)
    }

    /**
     * 长按编辑完全自己管理（不用 Chip 的 OnLongClickListener）：
     * 一旦手指移动超过 touchSlop 就撤销，避免滑动途中误触发长按。
     */
    private var longPressIndex = -1
    private var longPressFired = false
    private val chipLongPress = Runnable {
        val idx = longPressIndex
        if (idx >= 0 && !dragActivated && tokenResult?.tokens?.getOrNull(idx)?.editable == true) {
            longPressFired = true
            enterEditMode(idx)
        }
    }

    /** 下载方式弹窗里「本应用下载」的伪包名标记（常量在 companion） */

    /** 通知权限请求码 */
    private val REQ_POST_NOTIFICATIONS = 4001

    /** 通知权限回调后继续执行的下载 URL（lambda 无法跨状态保存，改存可序列化的 URL） */
    private var pendingDownloadUrl: String? = null

    private var countdown: Countdown? = null

    /**
     * 页面是否处于前台：onResume 置 true、onPause 置 false。
     *
     * 停表不能只靠 onPause 里的 cancelCountdown：倒计时是在 capSheetHeight 的
     * sheet.post{} 里延迟启动的，若按 Home 时该 post 尚未执行，cancelCountdown
     * 扑空（countdown 还是 null），随后 post 又启动倒计时 → 后台归零 → 从桌面
     * 把用户拉回。故需要显式标记，让 startCountdown 与 finishListener 都据此拦截。
     */
    private var inForeground = true

    /**
     * 本次触摸手势是否就是"停表"的那次触摸。
     * 停表发生在 dispatchTouchEvent 的 ACTION_DOWN（早于 click 分发），
     * 该手势随后产生的 click 仍需保持「倒计时中点击 = 仅停表、不打开」语义。
     */
    private var touchCancelledCountdown = false

    /** 包名 -> 命中它的 MIME 类型（null 表示纯 URI 命中）。跳转 Via/Quetta 这类浏览器时必带。 */
    private val resolvedMime = mutableMapOf<String, String?>()

    /**
     * 「更多应用」二级入口里的包名（= 用户隐藏的应用，已按名称排好序）。
     * 空列表时入口整行不显示。
     */
    private var moreAppPackages: List<String> = emptyList()

    /**
     * 从入参解析出目标链接。
     * @return null 表示本页无法继续（无链接 / 已转交其它页），调用方会立即结束
     */
    protected abstract fun resolveTarget(incoming: Intent): LinkInfo?

    /** 子类想在主布局下方插入内容视图时重写（对应 chenmc 的 z0） */
    protected open fun createContentView(parent: ViewGroup): View? = null

    /**
     * 从入参解析目标链接。
     *
     * 默认同步走 [resolveTarget]；需要后台识别（如分享图片识别二维码）的子类
     * 覆写此方法，在解析完成后通过 [onResolved] 回传结果。
     * 回传 null 表示本页结束、不再弹窗（子类可在此之前已完成自身处理，如复制到剪贴板）。
     */
    protected open fun resolveTargetAsync(
        incoming: Intent,
        onResolved: (LinkInfo?) -> Unit
    ) {
        onResolved(resolveTarget(incoming))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBottomSheetBinding.inflate(layoutInflater)

        createContentView(binding.root)?.let { binding.root.addView(it, 0) }
        setContentView(binding.root)

        setupSheet()
        setupList()

        // 「更多应用」入口已改为候选列表末尾的一个网格项（见 ResolveEntry.MoreApps），
        // 由适配器统一渲染并响应点击，不再需要这里单独的固定行。

        // 权限结果回调续跑的下载任务跨转屏 / 重建恢复
        pendingDownloadUrl = savedInstanceState?.getString(KEY_PENDING_DOWNLOAD)

        // 装载入参：首次创建走这里；重复唤醒走 onNewIntent → 同一方法，
        // 两者都先复位全部瞬时状态，保证「按最新入参 / 最新设置重新加载」。
        loadIncoming(intent)
    }

    /**
     * 重复唤醒（实例被复用而非重建）时走这里。
     * 必须 setIntent 更新 getIntent()，否则后续任何读取 intent 的逻辑仍拿到旧链接；
     * 随后与 onCreate 共用 [loadIncoming] 做全量复位 + 重新解析 + 重新分发。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        loadIncoming(intent)
    }

    /**
     * 装载一份入参并分发：复位瞬时状态 → 异步解析链接 → 刷新目标视图 / 候选列表。
     *
     * 复位是「重复唤醒按最新状态重新加载」的关键：面板折叠态、分词编辑态、倒计时、
     * 链接展开态、上一份候选 / 预览的异步结果都不得跨唤醒残留。
     * 设置类状态（默认浏览器 / 规则 / 排序 / 置顶隐藏名单）不在这里复位——它们由
     * [refreshCandidates] 每次实时读取 SharedPreferences，天然是最新值。
     */
    private fun loadIncoming(incoming: Intent) {
        val generation = ++loadGeneration

        // 先撤销上一轮的所有在途工作，避免旧回调写回 UI
        cancelCountdown()
        refreshJob?.cancel()
        previewJob?.cancel()
        previewToken++
        mainHandler.removeCallbacks(chipLongPress)
        // 撤销上一次关闭动画排队的 finish：若重复唤醒恰好落在淡出窗口内，
        // 旧回调会把刚装载的新面板结束掉
        mainHandler.removeCallbacks(dismissFinishRunnable)

        // 交互态复位
        dismissing = false
        leavingToSettings = false
        linkExpanded = false
        preferred = PreferredApp("", PreferredApp.TYPE_DEFAULT)
        tokenResult = null
        editingTokenIndex = -1
        inTokenMode = false
        setEditButtonActive(false)
        dragStartIndex = -1
        dragLastPainted = -1
        dragDirection = 0
        dragActivated = false
        longPressIndex = -1
        longPressFired = false
        touchCancelledCountdown = false
        resolvedMime.clear()
        moreAppPackages = emptyList()
        binding.tokenChipGroup.removeAllViews()
        // 瞬时复位（不走过渡动画），并清掉可能残留的 alpha，避免上次切换的淡入淡出
        // 在重复唤醒后把视图停在半透明
        binding.tokenChipScroll.animate().cancel()
        binding.tokenActionBar.animate().cancel()
        binding.linkTextGroup.animate().cancel()
        binding.tokenChipScroll.alpha = 1f
        binding.tokenActionBar.alpha = 1f
        binding.linkTextGroup.alpha = 1f
        binding.tokenChipScroll.visibility = View.GONE
        binding.tokenActionBar.visibility = View.GONE
        binding.linkTextGroup.visibility = View.VISIBLE
        applyLinkTextExpanded(false)

        // 面板复位到初始态：收回并清空动画残留，让 showSheet 从干净状态重新定高展开
        suppressHiddenFinish = true
        sheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
        binding.grayBackground.animate().cancel()
        binding.grayBackground.visibility = View.INVISIBLE
        binding.grayBackground.alpha = 1f
        binding.sheetContainer.translationY = 0f
        suppressHiddenFinish = false

        // 解析可能是异步的（如分享图片需后台识别二维码），结果通过回调回传：
        // null 表示本页结束、不再弹窗（含「已自行处理」的场景）。
        resolveTargetAsync(incoming) { link ->
            // 代际校验：若期间又来了一次唤醒，丢弃本次过期结果
            if (generation != loadGeneration) return@resolveTargetAsync
            if (link == null) {
                finishQuietly()
                return@resolveTargetAsync
            }
            targetLink = link
            onTargetChanged(link)
            onLinkReady(link)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingDownloadUrl?.let { outState.putString(KEY_PENDING_DOWNLOAD, it) }
    }

    /**
     * 链接就绪后的分发入口：先判断是否要进入分词态。
     *
     * - 分词开关关闭 → 直接走原有 dispatch；
     * - 分词开关开启且「默认进入分词态」→ 无条件进入分词态；
     * - 分词开关开启但未开默认进入 → 仅当检测到干扰时进入分词态，
     *   否则照常 dispatch（避免对正常链接打扰）。
     */
    private fun onLinkReady(link: LinkInfo) {
        if (!Prefs.isTokenizerEnabled(this)) {
            dispatch()
            return
        }
        val result = LinkTokenizer.tokenize(link.raw)
        if (!Prefs.isTokenizerAutoEnter(this) && !result.hasInterference) {
            dispatch()
            return
        }
        // 分词态绕过了 dispatch()，但面板里仍要显示候选浏览器列表，
        // 且 capSheetHeight 量高依赖列表已有数据——否则量出的高度只够放 chip，
        // 面板被钉成矮条、列表被挤出屏幕。进入分词态前先把候选加载好
        // （候选解析已移入后台线程，回调到主线程后再进分词态）。
        refreshCandidates(coldStart = true) { enterTokenMode(result) }
    }

    /** 目标链接发生变化（含首次确定）。子类用它刷新自己的视图。 */
    protected open fun onTargetChanged(link: LinkInfo) {
        // 第二行：原完整链接，沿用域名样式（BodySmall + colorOnSurfaceVariant）。
        binding.linkLine2.text = link.raw
        // 切换链接时先把文件大小收起，避免上一条链接的残留；大小拿到后再显示。
        binding.linkFileSize.visibility = View.GONE
        // 切换链接后复位为单行（新的标题/链接可能又需要用户按需展开）
        linkExpanded = false
        applyLinkTextExpanded(false)

        // 文件类链接（图片 / 视频 / 压缩包 / 文档 / 音频 / 安装包 / 其他文件）：
        // 首行显示「文件名」而非域名，左侧显示类型图标，不抓 favicon（文件没有站点图标）；
        // 文件大小异步获取后显示在首行右侧（浅色字重），取不到则不显示。
        val fileIcon = fileTypeIcon(link.url)
        if (fileIcon != null) {
            val fileName = runCatching { Uri.parse(link.url).lastPathSegment }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: link.url
            binding.linkLine1.text = fileName
            binding.linkIcon.setImageResource(fileIcon)
            binding.linkIcon.visibility = View.VISIBLE
            binding.linkIconProgress.visibility = View.GONE
            val token = ++previewToken
            previewJob?.cancel()
            previewJob = lifecycleScope.launch(Dispatchers.IO) {
                val size = LinkPreviewFetcher.fetchContentLength(link.url)
                withContext(Dispatchers.Main) {
                    if (token != previewToken) return@withContext // 链接已切换，丢弃过期结果
                    if (size != null && size > 0) {
                        binding.linkFileSize.text = formatFileSize(size)
                        binding.linkFileSize.visibility = View.VISIBLE
                    } else {
                        binding.linkFileSize.visibility = View.GONE
                    }
                }
            }
        } else {
            // 网页类：首行先显示域名，抓取成功后再替换为网页标题；
            // 抓取期间图标位显示旋转圆圈，抓取完成后切回 favicon / 地球图标。
            val host = runCatching { Uri.parse(link.url).host }.getOrNull()
            binding.linkLine1.text = if (!host.isNullOrEmpty()) host else link.raw
            binding.linkIcon.setImageResource(R.drawable.ic_link_24)
            binding.linkIcon.visibility = View.GONE
            binding.linkIconProgress.visibility = View.VISIBLE
            val token = ++previewToken
            previewJob?.cancel()
            previewJob = lifecycleScope.launch(Dispatchers.IO) {
                // 取消探针：链接切换后不再发起后续网络步骤（审查 P1-5）
                val preview = runCatching { LinkPreviewFetcher.fetch(link.url) { !isActive } }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (token != previewToken) return@withContext // 链接已切换，丢弃过期结果
                    // 抓取结束：隐藏旋转圆圈，恢复正常图标
                    binding.linkIconProgress.visibility = View.GONE
                    binding.linkIcon.visibility = View.VISIBLE
                    if (preview?.icon != null) binding.linkIcon.setImageBitmap(preview.icon)
                    if (!preview?.title.isNullOrEmpty()) {
                        // 抓取成功：第一行更新为网页标题
                        binding.linkLine1.text = preview!!.title
                    }
                }
            }
        }

        // 下载按钮：仅当「启用下载器」开启且该 URL 像是直链时才显示
        val showDownload = Prefs.isDownloaderEnabled(this) && isDirectDownload(link.url)
        binding.downloadButton.visibility = if (showDownload) View.VISIBLE else View.GONE
        // 下载按钮可见性变化后刷新热区（TapTarget 只覆盖 VISIBLE 的按钮，审查 P3#4）
        applyButtonTouchTargets()
    }

    /** 把操作行 5 个 40dp 图标按钮的点击热区扩到 48dp（只扩触发面积，不改按钮尺寸，审查 P3#4） */
    private fun applyButtonTouchTargets() {
        // 委托必须挂在足够大的祖先上：按钮行自身只有 40dp 高，48dp 热区上下各溢出的 4dp
        // 落在行外就拿不到触摸事件了。卡片内层容器（按钮行的父级）覆盖整块卡片，可完整容纳。
        val host = binding.copyButton.parent?.parent as? android.view.ViewGroup ?: return
        TouchDelegateGroup.expand(
            host, 48,
            binding.editTokenButton, binding.copyButton, binding.shareButton,
            binding.qrCodeButton, binding.downloadButton
        )
    }

    // ---------------------------------------------------------------- 初始化

    private fun setupSheet() {
        // edge-to-edge：遮罩铺满（含系统栏区域），底部面板再按导航栏 inset 补下边距，
        // 否则 Android 15+ 上面板底部会被导航栏 / 手势条盖住。
        SystemBars.enableEdgeToEdge(this)
        SystemBars.padBottom(binding.bottomSheet)
        // 整屏是深色遮罩，浅色模式下的深色状态栏图标会看不见，统一改浅色
        SystemBars.useLightIcons(this)

        sheetBehavior = BottomSheetBehavior.from(binding.bottomSheet)
        sheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
        // skipCollapsed 改由 showSheet 按「是否命中默认浏览器」动态设置

        binding.grayBackground.visibility = View.INVISIBLE
        binding.grayBackground.setOnClickListener { cancel() }
        binding.settingsIconButton.setOnClickListener { openSettings() }

        // 链接卡片：复制 / 分享 / 点击展开预览
        setupLinkCard()

        sheetBehavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                when (newState) {
                    BottomSheetBehavior.STATE_EXPANDED -> {
                        // 展开到位：遮罩补到最终值，避免「面板瞬间到位、没有 onSlide」时
                        // 遮罩停在起始的透明态。onSlide 过程中已按面板位置插值，这里幂等。
                        if (!dismissing) binding.grayBackground.alpha = 1f
                        // 用户从折叠态（peek）上滑展开：停止倒计时。
                        // 旧逻辑用 lastSheetState==COLLAPSED 判断，但展开途中状态会经过
                        // DRAGGING/SETTLING，到达 EXPANDED 时 lastSheetState 已不是 COLLAPSED，
                        // 导致判断永不命中、倒计时不停、6 秒后自动跳转。
                        // 倒计时只可能在 peek（COLLAPSED 起手）场景下运行，故「展开」必然是
                        // 用户主动展开，直接停表（无倒计时时 cancelCountdown 为空操作）。
                        cancelCountdown()
                    }
                    BottomSheetBehavior.STATE_HIDDEN,
                    BottomSheetBehavior.STATE_COLLAPSED -> {
                        // peekHeight=0 的面板（分词态）停在 COLLAPSED 时视觉上已完全滑出，
                        // 等同关闭——防止个别机型状态机不走 HIDDEN 导致弹窗卡住。
                        if (newState == BottomSheetBehavior.STATE_COLLAPSED &&
                            sheetBehavior.peekHeight > 0) {
                            // 折叠起手到位：遮罩到最终值（同 EXPANDED，兜底无 onSlide 的场景）
                            if (!dismissing) binding.grayBackground.alpha = 1f
                            return
                        }
                        cancelCountdown()
                        // 复位到初始态（重复唤醒）时不要把自己 finish 掉；
                        // 已由 dismissWithAnimation 接管时也不要重复播动画 / finish。
                        if (!suppressHiddenFinish && !dismissing) {
                            // 用户下滑卡片关闭：卡片随手势下滑，这里补遮罩淡出 + 延迟 finish。
                            // 与点击遮罩共用一套动画收口，保证顶部区域关闭观感一致。
                            dismissWithAnimation()
                        }
                    }
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {
                // 拖拽手势（上滑展开/下滑收起）必然触发 slide，点击手势不会。
                // 它不是"点击停表"的点击手势，清掉标记，让展开后的第一次点击直接打开应用。
                touchCancelledCountdown = false

                // 遮罩透明度实时跟随卡片：按面板顶边的实际位置插值，不用 slideOffset。
                // - 普通折叠面板（peek>0）：分母取 peek，折叠到位即 alpha=1，之后保持；
                //   从折叠继续下滑时随位移淡出，与旧版 1+slideOffset 观感一致。
                // - 分词态（peek=0、skipCollapsed）：分母取面板高度，展开↔隐藏全程线性，
                //   手指拖到哪背景就淡到哪。
                // showSheet 先把 alpha 置 0 再显示遮罩，靠这里随面板滑入淡入，
                // 避免「遮罩先全黑、面板后滑入」造成的启动闪黑。
                // dismissing 时交由 dismissWithAnimation 的属性动画接管，避免两处打架。
                if (!dismissing) {
                    val parentH = (bottomSheet.parent as? View)?.height ?: 0
                    val span = if (sheetBehavior.peekHeight > 0) {
                        sheetBehavior.peekHeight.toFloat()
                    } else {
                        bottomSheet.height.toFloat()
                    }
                    binding.grayBackground.alpha = if (span > 0f) {
                        ((parentH - bottomSheet.top).toFloat() / span).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                }
            }
        })

        setupBackNavigation()
    }

    /**
     * 预测性返回：API 34+ 用 OnBackAnimationCallback 自己根据手势进度驱动
     * 面板下滑 + 遮罩淡出，从而绕过「透明 Activity 不渲染系统预览」的平台限制
     * （enableOnBackInvokedCallback=true 对 windowIsTranslucent 的窗口不画系统预览）。
     * 低版本无进度 API，退回 OnBackPressedCallback（功能正常、无预览动画）。
     */
    @SuppressLint("NewApi")
    private fun setupBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                object : OnBackAnimationCallback {
                    private var startY = 0f
                    override fun onBackStarted(backEvent: BackEvent) {
                        startY = binding.sheetContainer.translationY
                    }
                    override fun onBackProgressed(backEvent: BackEvent) {
                        val h = binding.sheetContainer.height.toFloat()
                        binding.sheetContainer.translationY = startY + backEvent.progress * h
                        binding.grayBackground.alpha = 1f - backEvent.progress
                    }
                    override fun onBackCancelled() {
                        binding.sheetContainer.animate().translationY(startY).setDuration(200).start()
                        binding.grayBackground.animate().alpha(1f).setDuration(200).start()
                    }
                    override fun onBackInvoked() {
                        dismissing = true
                        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(this)
                        // 卡片下滑动画期间遮罩已随手势淡出（onBackProgressed），这里补停表：
                        // 之前靠 onStop 兜底，120ms 动画窗口里倒计时仍可能触发幽灵跳转。
                        cancelCountdown()
                        val h = binding.sheetContainer.height.toFloat()
                        binding.sheetContainer.animate().translationY(h).setDuration(120)
                            .withEndAction { finishQuietly() }.start()
                    }
                }
            )
        } else {
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = cancel()
            })
        }
    }

    private fun setupLinkCard() {
        binding.copyButton.setOnClickListener {
            targetLink?.let { copyLink(it.url) }
        }
        binding.shareButton.setOnClickListener { shareLink() }
        binding.qrCodeButton.setOnClickListener { showQrCode() }
        binding.downloadButton.setOnClickListener { downloadLink() }

        // 编辑按钮：常驻显示。分词开→点击进分词态；分词关→点击直接弹窗编辑全部。
        // 已处于分词态时再次点击 = 保存并退出。
        setEditButtonActive(false)
        binding.editTokenButton.setOnClickListener {
            when {
                inTokenMode -> finishTokenMode()
                Prefs.isTokenizerEnabled(this) ->
                    targetLink?.let { enterTokenMode(LinkTokenizer.tokenize(it.raw)) }
                else -> enterEditMode(-1)
            }
        }

        // 图标按钮热区扩到 48dp（链接还没就绪时下载按钮 GONE，onLinkReady 会再刷新一次）
        applyButtonTouchTargets()

        // 分词态操作：编辑全部走弹窗（不再用卡片内嵌输入框）
        binding.tokenEditAllButton.setOnClickListener { enterEditMode(-1) }

        // 标题 / 链接被省略时：点击文本区展开为多行看全，再点收起。
        binding.linkTextGroup.setOnClickListener {
            linkExpanded = !linkExpanded
            applyLinkTextExpanded(linkExpanded)
        }
    }

    /** 编辑按钮切换态：未开启与普通按钮一致，开启后用强调色 */
    private fun setEditButtonActive(active: Boolean) {
        binding.editTokenButton.imageTintList = android.content.res.ColorStateList.valueOf(
            resolveColorAttr(
                if (active) android.R.attr.colorPrimary
                else com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        )
    }

    // ---------------------------------------------------------------- 链接分词

    /**
     * 分词态 ⇄ 默认态的交叉淡入淡出：链接原文区与分词片段区互斥显示。
     * 用属性动画改真实 alpha（不回弹），动画期间禁用点击避免误触；
     * 结束态严格置 1f / 对应 visibility，保证与后续布局量高一致。
     */
    private fun switchTokenViews(enter: Boolean) {
        val fadeOut = if (enter) binding.linkTextGroup else binding.tokenChipScroll
        val fadeIn = if (enter) {
            listOf(binding.tokenChipScroll, binding.tokenActionBar)
        } else {
            listOf(binding.linkTextGroup)
        }
        // 先取消在途动画，避免连续切换（快速点编辑按钮）时 alpha 停在中间值
        fadeOut.animate().cancel()
        fadeIn.forEach { it.animate().cancel() }
        fadeOut.animate().alpha(0f).setDuration(TOKEN_FADE_MS)
            .withEndAction { fadeOut.visibility = View.GONE }.start()
        fadeIn.forEach { v ->
            v.alpha = 0f
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).setDuration(TOKEN_FADE_MS).start()
        }
    }

    /** 进入分词态：渲染 token 片段，暂停自动跳转 */
    private fun enterTokenMode(result: LinkTokenizer.Result) {
        tokenResult = result
        inTokenMode = true
        setEditButtonActive(true)
        cancelCountdown()

        switchTokenViews(enter = true)
        binding.tokenChipGroup.removeAllViews()
        // 限高：屏幕高度的 25%，让长链接 token 在容器内纵向滚动，
        // 不再把卡片撑满、挤走下方应用列表。子 ChipGroup 保持 wrap_content，
        // 滚动与高度都由外层 NestedScrollView 承担。
        val maxH = (resources.displayMetrics.heightPixels * TOKEN_SCROLL_SCREEN_RATIO).toInt()
        binding.tokenChipScroll.layoutParams.height = maxH
        binding.tokenChipScroll.requestLayout()

        result.tokens.forEachIndexed { index, token ->
            val chip = Chip(this).apply {
                text = if (token.struck) strikeText(token.text) else token.text
                isCheckable = false
                isClickable = true
                isCloseIconVisible = false
                // Chip 默认强制 48dp 最小触摸高度，是行距看起来大的真正原因。
                // 只关掉高度限制（配合 ChipGroup 的 2dp 垂直间距），
                // 左右内边距保留 Material 默认，避免 token 挤在一起。
                setEnsureMinTouchTargetSize(false)
                chipMinHeight = 0f
                minimumHeight = 0
                applyChipStyle(this, token.selected)
                // 单击 / 长按编辑 / 滑动多选全部由 handleChipTouch 统一判定，
                // 避免 Chip 自带长按计时与滑动手势冲突。
                setOnTouchListener { v, event -> handleChipTouch(index, v, event) }
            }
            binding.tokenChipGroup.addView(chip)
        }

        // 进入分词态即展开面板；内容变高，需重新按内容定高再展开，
        // 否则沿用折叠时的高度会把 token 行挤出可视区。
        expandSheetForTokens()
    }

    /** 分词态面板展开：先按当前内容重新定高，再置为 EXPANDED */
    private fun expandSheetForTokens() {
        capSheetHeight(collapsed = false) {
            // 分词态 peekHeight=0，若允许折叠，下滑会停在「视觉已完全隐藏、状态却是
            // COLLAPSED」的中间态：遮罩不淡出、STATE_HIDDEN 回调也不触发，弹窗关不掉。
            // 跳过折叠态，让下滑直达 HIDDEN 走统一关闭流程。
            sheetBehavior.skipCollapsed = true
            sheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    /**
     * token 视觉：选中=主色实心+反色文字；未选中=无底色+删除线。
     * 两者靠「有无实心填充」制造强对比，避免旧的两种浅底色与面板背景融为一体。
     */
    private fun applyChipStyle(chip: Chip, selected: Boolean) {
        chip.setTextColor(resolveColorAttr(
            if (selected) com.google.android.material.R.attr.colorOnPrimary
            else com.google.android.material.R.attr.colorOnSurfaceVariant
        ))
        chip.chipBackgroundColor = if (selected) {
            android.content.res.ColorStateList.valueOf(resolveColorAttr(android.R.attr.colorPrimary))
        } else {
            // 透明底色：未选中片段看起来像「从链接里被拿掉」
            android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
        }
    }

    private fun resolveColorAttr(attr: Int): Int {
        val ta = obtainStyledAttributes(intArrayOf(attr))
        val c = ta.getColor(0, Color.GRAY)
        ta.recycle()
        return c
    }

    private fun strikeText(text: String): SpannableString {
        val sp = SpannableString(text)
        sp.setSpan(StrikethroughSpan(), 0, text.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sp
    }

    /** 切换某个 token 的选中状态 */
    private fun toggleToken(index: Int) {
        val result = tokenResult ?: return
        val tokens = result.tokens.toMutableList()
        val t = tokens[index]
        tokens[index] = t.copy(selected = !t.selected)
        tokenResult = result.copy(tokens = tokens)
        refreshChip(index, tokens[index])
    }

    private fun refreshChip(index: Int, token: LinkTokenizer.Token) {
        val chip = binding.tokenChipGroup.getChildAt(index) as? Chip ?: return
        chip.text = if (token.struck) strikeText(token.text) else token.text
        applyChipStyle(chip, token.selected)
    }

    /**
     * 片段触摸统一判定三种手势（不再用 Chip 的 click / longClick 监听，避免计时器冲突）：
     * - 单击（未移动就抬手）→ 切换该片段选中
     * - 长按（按住不动超过门限）→ 编辑该片段
     * - 横向滑动（dx > touchSlop 且为主方向）→ 撤销长按、申请独占，把经过片段统一设为「起点的反面」
     * - 纵向滑动 → 不申请独占，交给外层 tokenChipScroll 滚动浏览（滚到边缘再传给 BottomSheet）
     *
     * 关键：只有判定为横向多选时才 requestDisallowInterceptTouchEvent(true)；
     * 纵向时保持父容器可拦截，NestedScrollView 才能在 MOVE 时接管滚动。
     */
    private fun handleChipTouch(index: Int, view: View, event: MotionEvent): Boolean {
        val result = tokenResult ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartIndex = index
                // 每次手势重置画笔记录：首次经过切换、折返经过取消
                dragLastPainted = -1
                dragDirection = 0
                dragActivated = false
                dragDownX = event.rawX
                dragDownY = event.rawY
                dragPointerX = event.rawX
                dragPointerY = event.rawY
                longPressIndex = index
                longPressFired = false
                mainHandler.removeCallbacks(chipLongPress)
                mainHandler.postDelayed(chipLongPress, ViewConfiguration.getLongPressTimeout().toLong())
                return true // 自己接管，避免父视图把点击当拖拽起手吞掉
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragStartIndex < 0) return false
                val dx = event.rawX - dragDownX
                val dy = event.rawY - dragDownY
                // 只要移动超过一个 touchSlop 就撤销长按——用户已经开始滑动，不该再判长按
                if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) {
                    mainHandler.removeCallbacks(chipLongPress)
                }
                if (!dragActivated && kotlin.math.abs(dx) > touchSlop &&
                    kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                    dragActivated = true
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (!dragActivated) return false
                // 手指靠近限高滚动区的上下边缘时自动滚动，让后续片段进入视野
                dragPointerX = event.rawX
                dragPointerY = event.rawY
                updateChipAutoScroll()
                // 画笔式续选：把手指新经过的片段切换、折返经过的片段恢复
                val current = chipIndexAt(event.rawX, event.rawY)
                if (current >= 0) paintDragRange(current)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(chipLongPress)
                stopChipAutoScroll()
                // 手势结束：交还父视图拦截权（拖拽起手时申请过 disallow，不复位会让
                // 后续在 Chip 区域的纵向滑动无法交给 BottomSheet 展开 / 关闭）
                view.parent?.requestDisallowInterceptTouchEvent(false)
                val wasUp = event.actionMasked == MotionEvent.ACTION_UP
                if (wasUp && !dragActivated && !longPressFired) toggleToken(index)
                dragStartIndex = -1
                longPressIndex = -1
                return true
            }
        }
        return false
    }

    /** 找到屏幕坐标下的片段下标 */
    private fun chipIndexAt(x: Float, y: Float): Int {
        val rect = Rect()
        for (i in 0 until binding.tokenChipGroup.childCount) {
            val child = binding.tokenChipGroup.getChildAt(i)
            if (child.getGlobalVisibleRect(rect) && rect.contains(x.toInt(), y.toInt())) return i
        }
        return -1
    }

    /**
     * 画笔式多选：处理本次 MOVE 新经过的片段，每个片段每经过一次就切换一次。
     *
     * - 首次落笔：从起点到 [to] 全部切换；
     * - 同向继续：只处理上次位置之后新跨过的片段（含 [to]、不含上次位置，避免重复切换）；
     * - 折返：连上次位置一起反向处理，于是划过去选中、原路划回来取消。
     * 同向时按区间而非只看 [to]，避免手指快速移动跨过的片段被漏掉。
     */
    private fun paintDragRange(to: Int) {
        val result = tokenResult ?: return
        if (to == dragLastPainted && dragLastPainted >= 0) return // 同一片段内抖动不重复处理
        val from = if (dragLastPainted >= 0) dragLastPainted else dragStartIndex
        val newDir = when {
            to > from -> 1
            to < from -> -1
            else -> dragDirection
        }
        val reversed = dragDirection != 0 && newDir != dragDirection
        val lo: Int
        val hi: Int
        if (dragLastPainted < 0 || reversed) {
            // 首次落笔 / 折返：整段（含上次位置）都切换
            lo = minOf(from, to)
            hi = maxOf(from, to)
        } else if (newDir > 0) {
            lo = from + 1 // 同向：跳过上次已处理的片段
            hi = to
        } else {
            lo = to
            hi = from - 1
        }

        val tokens = result.tokens.toMutableList()
        var changed = false
        for (i in lo..hi) {
            if (i !in tokens.indices) continue
            val t = tokens[i]
            tokens[i] = t.copy(selected = !t.selected)
            refreshChip(i, tokens[i])
            changed = true
        }
        if (changed) tokenResult = result.copy(tokens = tokens)
        dragLastPainted = to
        dragDirection = newDir
    }

    /**
     * 编辑：index = -1 表示整段，否则编辑某个片段。
     * 用 Material 对话框承载输入框（含校验），取代原先卡片内嵌的单行输入框。
     */
    private fun enterEditMode(index: Int) {
        // P0#1：长按 Chip 的延迟回调可能在 Activity 已销毁后才触发，
        // 此时 show() 会抛 BadTokenException，入口先拦截。
        if (isFinishing || isDestroyed) return
        // 弹出独立窗口的弹窗意味着用户要手动编辑：独立窗口的触摸不经过
        // dispatchTouchEvent，先主动停掉倒计时，避免归零时掀掉正在编辑的弹窗。
        cancelCountdown()
        // 编辑全部在非分词态（tokenResult 为空）时也要能工作，初始值取原文；
        // 编辑单个片段只在分词态出现，必须有 tokenResult。
        val result = tokenResult
        if (index >= 0 && result == null) return
        editingTokenIndex = index
        val initial = if (index < 0) {
            result?.joined ?: targetLink?.raw.orEmpty()
        } else {
            result!!.tokens[index].text
        }
        if (initial.isEmpty()) return
        val view = layoutInflater.inflate(R.layout.dialog_token_edit, null, false)
        val layout = view.findViewById<com.google.android.material.textfield.TextInputLayout>(
            R.id.tokenEditInputLayout
        )
        val input = view.findViewById<com.google.android.material.textfield.TextInputEditText>(
            R.id.tokenEditInput
        )
        // 显示层自动折行（textMultiLine），但内容里绝不留换行符——链接本身是单行文本。
        input.filters = arrayOf(InputFilter { source, _, _, _, _, _ ->
            source.replace(Regex("[\\r\\n]"), "")
        })
        input.setText(initial)
        input.setSelection(initial.length)
        val title = if (index < 0) R.string.token_edit_all else R.string.token_edit_single
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .create()

        // ⚠️ setSoftInputMode 必须在 show() 之后调：show() 前 dialog.window 为 null，
        // 之前的写法永远空转（审查 P2）。
        SafeDialogs.show(this, dialog)
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )
        input.post {
            input.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as
                android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }

        // 校验 + 提交，确定按钮与键盘确认键共用同一套逻辑。
        // committed 防止「确定按钮」与「键盘确认键」同一次操作里被触发两次。
        var committed = false
        fun commitEdit() {
            if (committed) return
            val edited = input.text?.toString()?.trim().orEmpty()
            if (edited.isEmpty()) {
                layout.error = getString(R.string.text_has_no_url)
                return
            }
            committed = true
            layout.error = null
            dialog.dismiss()
            confirmEdit(edited)
        }

        // 键盘确认键（完成/前往/搜索/发送）直接提交
        input.setOnEditorActionListener { _, actionId, event ->
            val isConfirm = when (actionId) {
                EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_GO,
                EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_SEND -> true
                else -> event?.action == KeyEvent.ACTION_DOWN &&
                    event.keyCode == KeyEvent.KEYCODE_ENTER
            }
            if (isConfirm) {
                commitEdit()
                true
            } else {
                false
            }
        }

        // 校验失败时保持对话框不关闭
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            .setOnClickListener { commitEdit() }
    }

    /**
     * 编辑确认：
     * - 编辑「整段」→ 按新文本回填链接并退出分词态（仍不自动分发）；
     * - 编辑「单个片段」→ 只替换该片段并刷新对应 Chip，继续留在分词态，
     *   让用户可以接着勾选/编辑其他片段；只有再次点笔（编辑全部）确认才退出。
     */
    private fun confirmEdit(edited: String) {
        if (editingTokenIndex < 0) {
            applyJoinedLink(edited, openAfter = false)
            return
        }
        val result = tokenResult ?: return
        val index = editingTokenIndex
        val tokens = result.tokens.toMutableList()
        if (index !in tokens.indices) return
        tokens[index] = tokens[index].copy(text = edited)
        val newResult = result.copy(tokens = tokens)
        tokenResult = newResult
        refreshChip(index, tokens[index])

        // 链接卡片与分发用的 targetLink 同步到最新拼接结果（不切换视图、不退出分词态）
        val joined = newResult.joined
        if (joined.isEmpty()) {
            // 全反选时拼出的是空串：不回填、不分发，提示保持至少一个片段选中
            Toast.makeText(this, R.string.text_has_no_url, Toast.LENGTH_SHORT).show()
            return
        }
        targetLink = LinkInfo(raw = joined, url = LinkInfo.normalize(joined))
        onTargetChanged(targetLink!!)
    }

    /**
     * 再次点击编辑按钮 = 保存当前拼接结果并退出分词态。
     * 只回填链接卡片，不调用 dispatch（不会启动倒计时 / 自动打开），由用户再手动选应用。
     * 含中文时保留一次确认，避免误存错误域名。
     */
    private fun finishTokenMode() {
        val result = tokenResult ?: return
        val joined = result.joined
        if (joined.isEmpty()) {
            Toast.makeText(this, R.string.text_has_no_url, Toast.LENGTH_SHORT).show()
            return
        }
        if (result.hasChineseSelected) {
            SafeDialogs.show(this) {
                MaterialAlertDialogBuilder(this@BaseResolveActivity)
                    .setTitle(R.string.token_confirm_title)
                    .setMessage(getString(R.string.token_confirm_message, joined))
                    .setPositiveButton(R.string.token_confirm_open) { _, _ -> saveJoinedLink(joined) }
                    .setNegativeButton(R.string.token_confirm_back, null)
                    .create()
            }
        } else {
            saveJoinedLink(joined)
        }
    }

    /** 把拼接结果回填到链接卡片并退出分词态，不触发分发 / 倒计时 */
    private fun saveJoinedLink(raw: String) {
        val link = LinkInfo(raw = raw, url = LinkInfo.normalize(raw))
        targetLink = link
        tokenResult = null
        inTokenMode = false
        setEditButtonActive(false)

        switchTokenViews(enter = false)
        onTargetChanged(link)
    }

    /**
     * 编辑确认：回填链接并恢复正常态。
     * openAfter=false（当前编辑弹窗确认）：只保存、不 dispatch，不启动倒计时/自动打开，
     *   与「再次点笔保存」一致；用户要打开时再手动选应用。
     */
    private fun applyJoinedLink(raw: String, openAfter: Boolean = true) {
        val link = LinkInfo(raw = raw, url = LinkInfo.normalize(raw))
        targetLink = link
        tokenResult = null
        inTokenMode = false
        setEditButtonActive(false)

        switchTokenViews(enter = false)
        onTargetChanged(link)
        if (openAfter) dispatch()
    }

    /** 展开 / 收起链接卡片的第一行（标题）与第二行（链接）。 */
    private fun applyLinkTextExpanded(expanded: Boolean) {
        // 展开给足行数（长标题 / 长链接也能基本看全），仍保留上限避免极端内容撑破面板
        val maxLines = if (expanded) 10 else 1
        binding.linkLine1.setSingleLine(!expanded)
        binding.linkLine1.maxLines = maxLines
        binding.linkLine2.setSingleLine(!expanded)
        binding.linkLine2.maxLines = maxLines
    }

    private fun shareLink() {
        val url = targetLink?.url ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_link_title)))
    }

    /** 生成该链接的二维码并弹窗展示（与复制 / 分享 / 下载并列） */
    private fun showQrCode() {
        val url = targetLink?.url ?: return
        // 弹独立窗口的弹窗前先停倒计时：弹窗触摸不经过 dispatchTouchEvent，
        // 不停表的话倒计时归零会用旧链接自动打开并掀掉弹窗（审查 #16）
        cancelCountdown()
        // 按屏幕密度算像素，保证清晰；至少 300px
        val sizePx = (resources.displayMetrics.density * 300f).toInt().coerceAtLeast(300)
        // 编码在 IO 线程做（ZXing 纯 CPU 计算，大尺寸也很快），结果与主线程弹窗解耦
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = runCatching { generateQr(url, sizePx) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (bitmap != null) showQrDialog(bitmap)
                else Toast.makeText(this@BaseResolveActivity, R.string.qr_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 用 ZXing 把文本编码为二维码位图（黑模块 / 白底） */
    private fun generateQr(content: String, sizePx: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        // 先在 IntArray 里填满，再一次性 setPixels 写回：
        // 避免逐像素 setPixel 造成的 9 万次 JNI 穿透（审查 P1#5）
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val row = y * sizePx
            for (x in 0 until sizePx) {
                pixels[row + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        bitmap.setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        return bitmap
    }

    private fun showQrDialog(bitmap: Bitmap) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_qr_code, null)
        // 位图释放守护：约 900×900 的 ARGB_8888 位图峰值 ~3MB，弹窗关闭即回收；
        // 保存 / 分享在 IO 线程 compress 期间暂缓回收，避免「use a recycled bitmap」。
        val busy = java.util.concurrent.atomic.AtomicBoolean(false)
        var dismissed = false
        fun recycleIfIdle() {
            if (dismissed && !busy.get() && !bitmap.isRecycled) bitmap.recycle()
        }
        dialogView.findViewById<ImageView>(R.id.qrImageView).setImageBitmap(bitmap)

        // 保存 / 分享用对话框自带的操作按钮，与「确定」严格同一行：
        // 左侧依次放保存、分享图标，右侧保留确定；不再长按图片。
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.qr_code_title)
            .setView(dialogView)
            // 不能用空字符串当按钮文案：AlertDialog 会把「无文案」的按钮当作未设置而隐藏，
            // 导致两个图标按钮根本不生成。先给真实文案，show() 后再由
            // styleIconOnlyDialogButton 清空文字、只留图标。
            .setNeutralButton(R.string.qr_save_action) { _, _ ->
                busy.set(true)
                saveQrImage(bitmap) {
                    busy.set(false)
                    recycleIfIdle()
                }
            }
            .setNegativeButton(R.string.qr_share_action) { _, _ ->
                busy.set(true)
                shareQrImage(bitmap) {
                    busy.set(false)
                    recycleIfIdle()
                }
            }
            .setPositiveButton(R.string.ok, null)
            .create()
        dialog.setOnDismissListener {
            dismissed = true
            recycleIfIdle()
        }
        SafeDialogs.show(this, dialog)

        val saveButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        val shareButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        styleIconOnlyDialogButton(saveButton, R.drawable.ic_save_24, getString(R.string.qr_save_action))
        styleIconOnlyDialogButton(shareButton, R.drawable.ic_share_24, getString(R.string.qr_share_action))

        // Material 按钮行默认顺序：保存、伸缩占位、分享、确定。
        // 把「分享」挪到占位之前即可实现「两个图标靠左、确定仍靠右」；
        // 不能隐藏占位，否则确定也会被一起拉到左边。
        (shareButton.parent as? ViewGroup)?.let { bar ->
            val saveIndex = bar.indexOfChild(saveButton)
            if (saveIndex >= 0 && bar.indexOfChild(shareButton) > saveIndex + 1) {
                bar.removeView(shareButton)
                bar.addView(shareButton, saveIndex + 1)
            }
        }
    }

    /** 把对话框的 neutral / negative 文本按钮收成 48dp 图标按钮（仍用标准 Material 按钮行） */
    private fun styleIconOnlyDialogButton(button: Button, iconRes: Int, label: String) {
        button.text = ""
        button.contentDescription = label
        button.minWidth = 0
        button.minimumWidth = 0
        val side = (12 * resources.displayMetrics.density).toInt()
        button.setPaddingRelative(side, button.paddingTop, side, button.paddingBottom)
        val icon = AppCompatResources.getDrawable(this, iconRes)?.mutate()
        icon?.setTint(button.currentTextColor)
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
    }

    /** 把二维码 PNG 写入「相册 / OpenWith」目录（MediaStore 写入，后台线程） */
    private fun saveQrImage(bitmap: Bitmap, onDone: () -> Unit) {
        val filename = "OpenWith_QR_${System.currentTimeMillis()}.png"
        val collection: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OpenWith")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            // PNG 压缩 + MediaStore 插入回写较重（低端机可掉帧），全程在 IO 线程执行
            var createdUri: Uri? = null
            val ok = runCatching {
                val uri = contentResolver.insert(collection, values)
                    ?: throw IOException("MediaStore insert failed")
                createdUri = uri
                contentResolver.openOutputStream(uri)?.use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        throw IOException("compress failed")
                    }
                } ?: throw IOException("openOutputStream failed")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    if (contentResolver.update(uri, values, null, null) == 0) {
                        throw IOException("publish failed")
                    }
                }
            }.isSuccess
            if (!ok) createdUri?.let { uri ->
                runCatching { contentResolver.delete(uri, null, null) }
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    Toast.makeText(this@BaseResolveActivity, R.string.qr_saved, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@BaseResolveActivity, R.string.qr_save_failed, Toast.LENGTH_SHORT).show()
                }
                onDone()
            }
        }
    }

    /**
     * 分享二维码图片：写到应用私有 cacheDir/qr，经 FileProvider 授权给分享目标，
     * 不写入相册（与「保存」入口互不干扰）。压缩在 IO 线程完成。
     */
    private fun shareQrImage(bitmap: Bitmap, onDone: () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) {
            val uri = runCatching {
                val dir = File(cacheDir, "qr").apply { mkdirs() }
                pruneQrCache(dir)
                val file = File(dir, "OpenWith_QR_${System.currentTimeMillis()}.png")
                try {
                    FileOutputStream(file).use { out ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                            throw IOException("compress failed")
                        }
                    }
                    FileProvider.getUriForFile(
                        this@BaseResolveActivity,
                        "${packageName}.fileprovider",
                        file
                    ).also {
                        Handler(Looper.getMainLooper()).postDelayed({ file.delete() }, QR_CACHE_TTL_MS)
                    }
                } catch (error: Throwable) {
                    file.delete()
                    throw error
                }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (uri != null) {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        startActivity(Intent.createChooser(intent, getString(R.string.qr_share_title)))
                    }.onFailure {
                        Toast.makeText(
                            this@BaseResolveActivity,
                            R.string.qr_share_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    Toast.makeText(
                        this@BaseResolveActivity,
                        R.string.qr_share_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                onDone()
            }
        }
    }

    private fun pruneQrCache(dir: File) {
        val cutoff = System.currentTimeMillis() - QR_CACHE_TTL_MS
        dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { index, file ->
                if (index >= QR_CACHE_MAX_FILES - 1 || file.lastModified() < cutoff) file.delete()
            }
    }

    private fun setupList() {
        val layoutMode = Prefs.getLayoutMode(this)
        adapter = ResolveAdapter(
            layoutMode = layoutMode,
            showPackage = Prefs.isAlwaysShowPackageName(this),
            onItemClick = { entry ->
                when (entry) {
                    is ResolveEntry.App -> {
                        val app = entry.appInfo
                        when {
                            // 本次点击所在的手势正是触发停表的那次触摸：
                            // 保持「倒计时中点击 = 仅停表、不打开」，下一次点击才真正打开
                            touchCancelledCountdown -> touchCancelledCountdown = false
                            // 兜底：倒计时仍在（如未来有不停表的触摸路径），点击仅停表
                            countdown != null -> cancelCountdown()
                            // 倒计时已停止，点击即正常打开该应用
                            else -> openWith(app.packageName)
                        }
                    }
                    // 列表末尾的「更多应用」入口：展开被隐藏应用的二级弹窗
                    ResolveEntry.MoreApps -> showMoreAppsDialog()
                }
            },
            onItemLongClick = { entry, anchor ->
                // 仅候选应用支持长按菜单；「更多应用」入口长按不弹菜单
                if (entry is ResolveEntry.App) showAppMenu(entry.appInfo, anchor)
            }
        )
        binding.recyclerView.layoutManager = when (layoutMode) {
            // 网格：每行 4 个（grid_span_count）
            Prefs.LAYOUT_GRID ->
                GridLayoutManager(this, resources.getInteger(R.integer.grid_span_count))
            // 双栏：每行固定 2 个，每项是带边框的卡片
            Prefs.LAYOUT_DUAL -> GridLayoutManager(this, 2)
            else -> LinearLayoutManager(this)
        }
        binding.recyclerView.adapter = adapter
        // 关掉默认增删动画：本列表每次都是整体重排，动画期间高度会来回变，
        // 叠加面板限高会出现「弹起来又缩回去」。
        binding.recyclerView.itemAnimator = null
    }

    // ------------------------------------------------------------ 主流程

    /** chenmc 的 X()+H0()：分流到「无候选 / 秒开 / 弹窗」三条路径 */
    private fun dispatch() {
        // 自动打开决策绑定「链接快照 + 代际」：回调触发时链接若已被切换，或同一
        // URL 被重新装载（重复唤醒同一链接），旧回调的首选应用都不得打开当前链接
        // （审查 P0-1 / 残留项 2：只比 URL 时，同链接重新装载的旧回调会误通过）
        val dispatchUrl = targetLink?.url ?: return
        val dispatchGeneration = loadGeneration
        // 候选解析（6 次 PM 查询 + 图标解码 + 使用统计）已移入后台线程，
        // 主线程只做「拿到首查结果后」的分流决策（见 refreshCandidates 的 onComplete）。
        refreshCandidates(coldStart = true) { count ->
            if (dispatchGeneration != loadGeneration || targetLink?.url != dispatchUrl) return@refreshCandidates
            if (count == 0) {
                // chenmc 的 D0()：开启自动打开且首选可用 → 直接打开；否则只提示
                if (preferred.isValid() && shouldAutoOpen(preferred)) {
                    Toast.makeText(this, R.string.no_selectable_app_auto_open, Toast.LENGTH_SHORT).show()
                    // 直达成功时 openWith 内部会 finish；失败（应用无法处理该链接）也要收尾，
                    // 否则会留下一个透明 Activity 卡在屏幕上。
                    if (!openWith(preferred.packageName)) finishQuietly()
                } else {
                    Toast.makeText(this, R.string.no_selectable_app, Toast.LENGTH_SHORT).show()
                    finishQuietly()
                }
                return@refreshCandidates
            }

            // 应当自动打开：时长 0 = 立即跳转（自动分流器，不弹面板）；>0 = 弹面板倒计时后自动打开。
            if (shouldAutoOpen(preferred)) {
                if (countdownDuration() == 0L) {
                    if (openWith(preferred.packageName)) return@refreshCandidates
                    // 直达失败（如规则应用只声明了特定深链路径，当前 URL 不在其范围内）：
                    // 清掉首选态，回退到完整候选弹窗让用户改选其他应用
                    preferred = PreferredApp("", PreferredApp.TYPE_DEFAULT)
                    adapter.setPreferredPackage("")
                    showSheet()
                    return@refreshCandidates
                }
                showSheet()
                return@refreshCandidates
            }

            // 不应自动打开（纯选择器 / 仅规则模式下命中默认浏览器等）：弹面板，首选置顶/高亮，等用户手动点
            showSheet()
        }
    }

    /**
     * 刷新候选列表（chenmc 的 q0）。
     *
     * 重活（PM 查询 / 图标解码 / 使用统计聚合）全部在后台线程执行，
     * 主线程只做「提交结果 + 分发决策」：[onComplete] 在**首次拿到候选**（或冷启动
     * 补查耗尽仍为空）时回调一次，且仅此一次，避免冷启动首查为空就误判「无应用可打开」。
     *
     * @param coldStart 冷启动补查：PM 包可见性缓存在冷态（进程刚启动）下，首查
     *   queryIntentActivities 可能返回残缺结果（实测首查仅 1 个候选、且会反复），
     *   故冷启动路径做几次短延迟重查并**取并集**，确保酷安等非浏览器深链 App 不漏。
     *   仅在进程内首次分发时启用；缓存转暖后普通刷新走单次查询，不重试。
     */
    protected fun refreshCandidates(coldStart: Boolean = false, onComplete: (Int) -> Unit = {}) {
        val link = targetLink ?: return
        // 进入时捕获代际：装载新入参会自增 loadGeneration，据此丢弃本次刷新的过期回写（审查 P0-1）
        val generation = loadGeneration

        // 冷启动：跨多次重查取并集（acc），任一次查到完整结果即包含酷安等全部 App。
        // 非冷启动：单次查询即可（缓存已暖）。
        // 原子读取并置暖：保持「任何一次调用都会把标记置 true」的原语义，同时消除竞态（审查 P2#4）
        val wasWarmed = sColdVisibilityWarmed.getAndSet(true)
        val retry = coldStart && !wasWarmed
        val maxAttempts = if (retry) COLD_RESOLVE_RETRIES + 1 else 1

        val base = Intent(Intent.ACTION_VIEW, Uri.parse(link.url)).setPackage(null)
        val hidden = Prefs.getHiddenSet(this)
        val stick = Prefs.getStickSet(this)
        val sortMode = Prefs.getSortMode(this)

        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch(Dispatchers.IO) {
            // 首选解析 / 使用统计聚合 / 排序基准都在后台算好
            val resolvedPreferred = PreferredResolver.resolve(this@BaseResolveActivity, link.url)
            val hasUsageAccess = UsageStatsHelper.hasPermission(this@BaseResolveActivity)
            val sysStats = if (hasUsageAccess) UsageStatsHelper.query(this@BaseResolveActivity) else emptyMap()
            fun lastUsedOf(pkg: String): Long =
                if (hasUsageAccess) sysStats[pkg]?.lastUsed ?: 0L else Prefs.lastUsed(this@BaseResolveActivity, pkg)
            fun freqOf(pkg: String): Long =
                if (hasUsageAccess) sysStats[pkg]?.foregroundTime ?: 0L
                else Prefs.usageCount(this@BaseResolveActivity, pkg).toLong()

            val manualRank = if (sortMode == Prefs.SORT_MANUAL) {
                Prefs.getManualOrder(this@BaseResolveActivity).withIndex().associate { it.value to it.index }
            } else {
                emptyMap()
            }

            // 置顶权重（两种排序模式通用，优先级从高到低）：
            //   ① 域名规则命中的应用（TYPE_CUSTOM / TYPE_VERIFIED / TYPE_HIDDEN）——排第一；
            //      未命中规则时首选本身就是默认浏览器，此处为空，交由 ② 置顶。
            //   ② 用户设置的默认浏览器——排第二（若与 ① 是同一个应用，自然合并为一位）。
            // 二者均预先取值，避免在 O(n log n) 次比较里反复读 SharedPreferences。
            val rulePkg = if (resolvedPreferred.type != PreferredApp.TYPE_DEFAULT) {
                resolvedPreferred.packageName
            } else {
                ""
            }
            val defaultBrowserPkg = Prefs.getDefaultBrowser(this@BaseResolveActivity)
            val priorityComparator = compareByDescending<AppInfo> {
                rulePkg.isNotEmpty() && it.packageName == rulePkg
            }.thenByDescending {
                defaultBrowserPkg.isNotEmpty() && it.packageName == defaultBrowserPkg
            }

            val comparator = if (sortMode == Prefs.SORT_MANUAL) {
                // 手动排序：前两位是规则应用 / 默认浏览器，其后冻结为手动顺序；
                // 未纳入手动顺序的靠后、按名称收尾。
                priorityComparator
                    .thenBy { app -> manualRank[app.packageName] ?: Int.MAX_VALUE }
                    .thenBy { it.label.lowercase() }
            } else {
                // 使用情况排序（对位 LinkSheet，默认）：前两位是规则应用 / 默认浏览器，
                // 其后按置顶集合 → 最近使用 → 前台累计时长（频率）→ 名称。
                priorityComparator
                    .thenByDescending { it.packageName in stick }
                    .thenByDescending { lastUsedOf(it.packageName) }
                    .thenByDescending { freqOf(it.packageName) }
                    .thenBy { it.label.lowercase() }
            }

            val acc = LinkedHashMap<String, AppInfo>()
            var decided = false
            for (attempt in 0 until maxAttempts) {
                // 已过期（新一轮装载）就不再浪费 PM 查询与图标解码
                if (generation != loadGeneration) return@launch
                val batch = AppResolver.resolve(this@BaseResolveActivity, base)
                    // 隐藏名单过滤；唯一的例外：本链接的**首选应用**（域名规则指定 /
                    // 默认浏览器）即使被隐藏也照常显示 —— 否则会出现「规则命中 A，
                    // 链接会自动跳 A，列表里却看不到 A」的困惑。这条例外固定生效，不再做成开关。
                    .filter { it.packageName !in hidden || it.packageName == resolvedPreferred.packageName }
                for (app in batch) if (!acc.containsKey(app.packageName)) acc[app.packageName] = app

                // 「更多应用」入口：被隐藏的应用（可选）作为列表末尾的一项，
                // 见 updateMoreAppsEntry() —— 逐包取名也是 PM 查询，一并留在后台线程。
                updateMoreAppsEntry(resolvedPreferred.packageName)
                val list = acc.values.sortedWith(comparator)
                val entries = ArrayList<ResolveEntry>(list.size + 1)
                for (app in list) entries.add(ResolveEntry.App(app))
                if (moreAppPackages.isNotEmpty()) entries.add(ResolveEntry.MoreApps)

                val isLastAttempt = attempt == maxAttempts - 1
                withContext(Dispatchers.Main) {
                    // 代际校验贯穿到回写处：旧链接的候选结果不得回写新 UI（审查 P0-1）
                    if (generation != loadGeneration || isFinishing || isDestroyed) return@withContext
                    adapter.submitList(entries)
                    adapter.setPreferredPackage(resolvedPreferred.packageName)
                    // 记住每个候选是通过哪种 MIME 查询命中的，跳转时要带上同样的 type
                    resolvedMime.clear()
                    acc.values.forEach { resolvedMime[it.packageName] = it.mimeType }

                    // 首次拿到候选（或补查耗尽仍为空）时才做一次分发决策；
                    // 后续补查只更新列表，不再触发 onComplete。
                    if (!decided && (acc.isNotEmpty() || isLastAttempt)) {
                        decided = true
                        preferred = resolvedPreferred
                        onComplete(acc.size)
                    }
                }
                if (isLastAttempt) break
                kotlinx.coroutines.delay(COLD_RESOLVE_RETRY_MS)
            }
        }
    }

    /**
     * 计算「更多应用」入口里要列出的包名（用户**主动隐藏**的应用，隐藏后不再出现在主列表）。
     *
     * 结果只写入 [moreAppPackages]，由 [refreshCandidates] 组装候选列表时决定是否在
     * 列表末尾追加一个 [ResolveEntry.MoreApps] 项（仅当本名单非空）。
     * 开关「在折叠菜单显示隐藏应用」关闭 = 立刻返回空列表，不查 PMS、不枚举应用。
     */
    private fun updateMoreAppsEntry(preferredPkg: String) {
        if (!Prefs.isShowHiddenInMore(this)) {
            moreAppPackages = emptyList()
            return
        }
        val hidden = Prefs.getHiddenSet(this)
        if (hidden.isEmpty()) {
            moreAppPackages = emptyList()
            return
        }
        // 隐藏名单一般只有几个到十几个，逐个取名称（不取图标）成本可忽略：
        // 顺带把「已卸载但还留在名单里」的包名过滤掉（labelOf 返回 null）；
        // 首选应用若被隐藏已经照常显示在主列表里（见 refreshCandidates），这里去重。
        val items = hidden
            .filter { it != preferredPkg }
            .mapNotNull { pkg -> AppResolver.labelOf(this, pkg)?.let { pkg to it } }
            .sortedBy { it.second.lowercase() }
            .map { it.first }
        moreAppPackages = items
    }

    /** 展开「更多应用」：列出被隐藏的应用，选中即用该应用打开（不必先去应用管理里取消隐藏） */
    private fun showMoreAppsDialog() {
        if (moreAppPackages.isEmpty()) {
            Toast.makeText(this, R.string.more_apps_empty, Toast.LENGTH_SHORT).show()
            return
        }
        // 打开二级菜单意味着用户要手动选，别让倒计时抢跑
        cancelCountdown()

        // 逐包解析（图标 + 名称）先在后台完成，再回主线程弹窗：
        // LazyAppChooserAdapter 的「按行懒加载」仍落在主线程首绑上（审查 P2），
        // 隐藏名单只有几个到几十个，一次性后台解析完不会拖慢点击响应。
        val packages = moreAppPackages
        lifecycleScope.launch(Dispatchers.IO) {
            val items = packages.mapNotNull { pkg ->
                AppResolver.byPackage(this@BaseResolveActivity, pkg)
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val adapter = com.elleng.openwithotherbrowser.ui.AppSingleChoiceAdapter(items, -1, showRadio = false)
                val dialog = MaterialAlertDialogBuilder(this@BaseResolveActivity)
                    .setTitle(R.string.more_apps)
                    .setAdapter(adapter) { _, which ->
                        items.getOrNull(which)?.let { openWith(it.packageName) }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .create()
                SafeDialogs.show(this@BaseResolveActivity, dialog)
                // 任务 B：按屏幕高度给弹窗一个「适当的高度」（约 80% 屏高），
                // 名单再多也在弹窗内滚动，而不是贴着内容缩成一小条。
                sizeMoreAppsDialog(dialog)
                // 长按列表项：弹对应菜单（含「取消隐藏」，不含「置顶」——隐藏与置顶互斥）。
                dialog.listView?.setOnItemLongClickListener { _, view, which, _ ->
                    items.getOrNull(which)?.let { app ->
                        showMoreAppsItemMenu(app.packageName, view, dialog)
                    }
                    true
                }
            }
        }
    }

    /** 把「更多应用」弹窗高度设为屏幕高度的固定比例，仅改高度、保留系统算出的宽度。 */
    private fun sizeMoreAppsDialog(dialog: AlertDialog) {
        val window = dialog.window ?: return
        val screenHeight = resources.displayMetrics.heightPixels
        val params = window.attributes
        params.height = (screenHeight * MORE_APPS_DIALOG_HEIGHT_RATIO).toInt()
        window.attributes = params
    }

    /** 「更多应用」弹窗内长按某应用弹出的菜单（含「取消隐藏」，不含「置顶」） */
    private fun showMoreAppsItemMenu(pkg: String, anchor: View, dialog: AlertDialog) {
        cancelCountdown()
        val popup = PopupMenu(this, anchor)
        popup.inflate(R.menu.popup_menu_more_apps)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.popup_menu_cancel_hidden -> {
                    // 把该应用从隐藏名单移除，使其回到主列表
                    Prefs.removeHidden(this, pkg)
                    refreshCandidates()
                    // 弹窗列的就是隐藏应用，取消隐藏后该项已不属于此名单，关闭弹窗使其重新同步
                    dialog.dismiss()
                    Toast.makeText(this, R.string.toast_unhidden, Toast.LENGTH_SHORT).show()
                    true
                }
                R.id.popup_menu_edit_domain_name -> {
                    openDomainRule(pkg)
                    true
                }
                R.id.popup_menu_app_info -> {
                    openAppInfo(pkg)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /**
     * 面板高度按「内容自然高度」自适应，上限 = 屏幕高度 - 状态栏高度（顶到状态栏下沿）：
     * 用 AT_MOST(max) 显式量一次面板，量到多少就把 **面板自身** 高度钉多少，
     * 于是候选少时面板贴着内容（底部不留大片空白），
     * 候选多时直接铺满到状态栏下沿、列表在面板内滚动。
     *
     * 为什么钉「面板」而不是「列表」：
     * BottomSheetBehavior 的展开偏移 expandedOffset = 父高 - 面板高，
     * 是在 onLayoutChild 里按「面板当时的高度」算并**缓存**的。旧实现只削列表高度，
     * 面板整体高度虽对，但 behavior 缓存的偏移是按更早的布局算的，
     * 实测把面板摆到 40%（top=1004）而非 20%（top=502），底部按钮行被推出屏外，
     * 于是倒计时数字「完全不出现」。直接钉面板高度，behavior 据此稳定算出偏移。
     *
     * ⚠️ 量测时列表必须临时去掉 weight（见 [setListWeighted]）：
     * 带 weight 的子项在 AT_MOST 量测下会吃掉全部剩余空间，量出的「自然高度」永远等于上限。
     *
     * ⚠️ 上限要扣掉状态栏：本页是 edge-to-edge，容器画到屏幕顶端，
     * 不扣的话展开后面板会盖住状态栏（时间 / 电量看不见）。
     *
     * 为什么不会「跳一下」：整个过程发生在 OnPreDraw（这一帧还没画），
     * 改完高度就 return false 取消本帧，按新高度重新布局后才绘制，中间态不显示。
     *
     * ⚠️ 顺序：先在「隐藏」状态定高（onDone 里才 setState EXPANDED）。
     * behavior 的偏移在 onLayoutChild 按当时高度缓存，先展开再改高会摆错位置。
     */
    private fun capSheetHeight(collapsed: Boolean, onDone: () -> Unit) {
        val container = binding.sheetContainer
        val sheet = binding.bottomSheet
        val list = binding.recyclerView

        // 量高期间把列表临时改成「按内容量高」（去掉 0dp + weight=1）。
        // ⚠️ 这是整个自适应高度的关键：LinearLayout 在 AT_MOST 量测下会把剩余空间
        // 全部分给带 weight 的子项，列表被撑满后「面板自然高度」恒等于上限 ——
        // 候选只有两三个时面板照样占 85%、底部留一大片空白。
        setListWeighted(false)

        var done = false
        fun finish() {
            if (done) return
            done = true
            // ⚠️ 必须 post 到下一轮消息，不能就在 OnPreDraw 里改：
            // setListWeighted(true) 会改列表的 layoutParams 并触发一次布局请求，
            // 而 OnPreDraw 运行在 performTraversals 的绘制阶段内，此时发起的
            // requestLayout 会被 ViewRootImpl 当成「本轮已在遍历」而吞掉，
            // 于是下一次真正的 layout 永远不会到来 —— 表现为列表首屏之后**再也不会重绑**：
            // 倒计时数字不刷新、默认行高亮不出现、其余行也不变半透明（计时器本身仍在跑）。
            // 放到 post 里，布局请求落在遍历之外，下一次 traversal 才能正常生效。
            sheet.post {
                // Activity 可能在这段延迟窗口内销毁（倒计时自动打开 / 按返回等），
                // 此时改布局参数只会白折腾已分离的视图
                if (isFinishing || isDestroyed) return@post
                setListWeighted(true) // 恢复 0dp+weight=1：面板定高后列表在剩余空间内滚动
                onDone()
            }
        }

        // 兜底：极端情况下没等来 preDraw 也不能让面板永远不弹
        sheet.postDelayed({
            if (!isFinishing && !isDestroyed) finish()
        }, SHEET_CAP_TIMEOUT_MS)

        var round = 0
        sheet.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val vto = sheet.viewTreeObserver
                if (!sheet.isAttachedToWindow || round++ > MAX_CAP_ROUNDS) {
                    vto.removeOnPreDrawListener(this)
                    finish()
                    return true
                }

                // 上限：铺到状态栏下沿（不遮挡状态栏）
                val max = container.height - statusBarInsetPx()
                val width = container.width
                if (max <= 0 || width <= 0) return false // 还没量好，等下一帧

                // 显式量一次：AT_MOST(max) 量出的就是 min(内容自然高度, 上限)，
                // 不再依赖 RecyclerView 在 wrap_content 父布局里的抖动测量，
                // 也不需要「chrome + 列表内容」这种估算。
                sheet.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST)
                )
                val target = sheet.measuredHeight.coerceIn(1, max)

                val mode = Prefs.getLayoutMode(this@BaseResolveActivity)
                // 折叠态（命中默认浏览器）：peek 至少露出「手柄+顶栏+链接卡片+若干行列表」，
                // 否则卡片变高后 30% 屏高连默认浏览器行都看不到。
                if (collapsed) {
                    val rowMinDp = when (mode) {
                        Prefs.LAYOUT_GRID -> GRID_ROW_MIN_DP
                        Prefs.LAYOUT_DUAL -> DUAL_ROW_MIN_DP
                        else -> LIST_ROW_MIN_DP
                    }
                    var rowPx = (resources.displayMetrics.density * rowMinDp).toInt()
                    // 取真实行高（此时子项已按最终宽度量过），保证露出行数准确
                    list.getChildAt(0)?.let { if (it.height > 0) rowPx = it.height }
                    // 折叠态底部至少露出的行数（用户定稿）：
                    // 列表 3.5 行（3 个完整 + 第 4 个顶部）、双栏 2.5 行（5 个 + 下一行顶部）、
                    // 网格 1.5 行（每行多个，整行 + 下一行顶部）。
                    val rowsToShow = when (mode) {
                        Prefs.LAYOUT_GRID -> GRID_PEEK_ROWS
                        Prefs.LAYOUT_DUAL -> DUAL_PEEK_ROWS
                        else -> LIST_PEEK_ROWS
                    }
                    val need = (chromeHeight() + rowPx * rowsToShow +
                        list.paddingTop + list.paddingBottom).toInt()
                    val peek = maxOf((container.height * COLLAPSED_RATIO).toInt(), need)
                    sheetBehavior.peekHeight = minOf(peek, target)
                } else {
                    sheetBehavior.peekHeight = 0
                }

                // 直接钉面板高度（随后恢复的 0dp+weight=1 会占满剩余空间）
                val lp = sheet.layoutParams
                if (lp.height != target) {
                    lp.height = target
                    sheet.layoutParams = lp
                }
                vto.removeOnPreDrawListener(this)
                // 先取消本帧，让新高度生效后由下一帧统一绘制（避免中间态闪现）
                finish()
                return false
            }
        })
    }

    /** 列表布局参数在「按内容量高（wrap_content）」与「占满剩余空间（0dp + weight=1）」间切换。 */
    private fun setListWeighted(weighted: Boolean) {
        val lp = binding.recyclerView.layoutParams as? LinearLayout.LayoutParams ?: return
        val height = if (weighted) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
        val weight = if (weighted) 1f else 0f
        if (lp.height == height && lp.weight == weight) return
        lp.height = height
        lp.weight = weight
        binding.recyclerView.layoutParams = lp
    }

    /**
     * 状态栏高度（px）。面板最大高度要扣掉它，否则展开后会盖住状态栏。
     * 优先取根窗口 insets（跟随旋转 / 挖孔 / 显示大小设置），取不到再回退系统资源。
     */
    private fun statusBarInsetPx(): Int {
        val top = ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        if (top > 0) return top
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val fallback = if (id > 0) resources.getDimensionPixelSize(id) else 0
        return if (fallback > 0) fallback else (resources.displayMetrics.density * 24).toInt()
    }

    /**
     * 面板内列表以外的「固定高度」（拖拽手柄 + 链接卡片 + 标题行 + 内外边距）。
     * 用各子项的实际量测高度累加，不依赖列表的 top（量测阶段它还是旧值）。
     */
    private fun chromeHeight(): Int {
        val sheet = binding.bottomSheet
        val list = binding.recyclerView
        var total = sheet.paddingTop + sheet.paddingBottom
        for (i in 0 until sheet.childCount) {
            val child = sheet.getChildAt(i)
            if (child === list) continue
            val lp = child.layoutParams as? ViewGroup.MarginLayoutParams
            total += child.measuredHeight + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
        }
        return total
    }

        /**
         * 自动跳转三态（由「自动跳转」总开关 + 「自动打开默认浏览器」选择共同决定）：
         * - [AUTO_JUMP_OFF]    总开关关 → 纯选择器，永不自动打开任何链接；
         * - [AUTO_JUMP_RULES]  总开关开 + 未选默认浏览器 → 仅域名规则 / 系统已验证域名自动打开；
         * - [AUTO_JUMP_GLOBAL] 总开关开 + 已选默认浏览器 → 命中规则跳规则应用，其余跳默认浏览器。
         */
        private val AUTO_JUMP_OFF = 0
        private val AUTO_JUMP_RULES = 1
        private val AUTO_JUMP_GLOBAL = 2

        private fun autoJumpMode(): Int {
            if (!Prefs.isAutoJump(this)) return AUTO_JUMP_OFF
            return if (Prefs.getDefaultBrowser(this).isEmpty()) AUTO_JUMP_RULES
            else AUTO_JUMP_GLOBAL
        }

        /**
         * 当前命中的首选应用是否应当自动打开：
         * - OFF：任何情况都不自动打开（纯选择器）；
         * - RULES：仅「规则来源」的首选自动打开，即域名自定义规则 / 系统已验证域名 /
         *   命中规则但被列入隐藏名单（TYPE_HIDDEN，本质仍是规则命中）；默认浏览器不自动打开。
         *   resolve() 里除 TYPE_DEFAULT 外全是规则来源，故用 type != TYPE_DEFAULT 判定最完整。
         * - GLOBAL：任何有效首选都自动打开（规则应用或默认浏览器）。
         */
        protected fun shouldAutoOpen(preferred: PreferredApp): Boolean {
            return when (autoJumpMode()) {
                AUTO_JUMP_OFF -> false
                AUTO_JUMP_RULES ->
                    preferred.isValid() && preferred.type != PreferredApp.TYPE_DEFAULT
                AUTO_JUMP_GLOBAL -> preferred.isValid()
                else -> false
            }
        }

        /**
         * 自动打开倒计时时长（仅当 [shouldAutoOpen] 为真时才有意义）：
         * 直接返回「等待时间」毫秒值；为 0 表示立即跳转（自动分流器，不弹面板）。
         */
        protected fun countdownDuration(): Long = Prefs.getCountDownMillis(this)

    protected fun showSheet() {
        // 遮罩从全透明开始，随面板滑入由 onSlide 按面板真实位置插值淡入。
        // 之前这里直接把 alpha=1 的遮罩置为 VISIBLE，面板还在屏幕外时背景先变黑，
        // 随后 onSlide 又把 alpha 按位移拉回 0 → 1，启动时就会看到背景「闪一下」。
        binding.grayBackground.animate().cancel()
        binding.grayBackground.alpha = 0f
        binding.grayBackground.visibility = View.VISIBLE

        // 顺序很重要：先在「隐藏」状态下把高度定死，再决定最终状态。
        // （BottomSheetBehavior 会缓存按当时高度算出的偏移量，先展开再改高度会摆错位置。）
        // 命中默认浏览器 → 折叠起手（约 30%），上滑再展开到 85%；否则直接展开到 85%。
        val collapsed = preferred.isValid()
        sheetBehavior.skipCollapsed = !collapsed
        capSheetHeight(collapsed) {
            sheetBehavior.state = if (collapsed) {
                BottomSheetBehavior.STATE_COLLAPSED
            } else {
                BottomSheetBehavior.STATE_EXPANDED
            }
            // 面板一出现就开始倒计时（首帧即显示初始值，见 startCountdown）
            startCountdown()
        }
    }

    protected fun startCountdown() {
        cancelCountdown()
        // 不在前台时不启动：showSheet → capSheetHeight → sheet.post 是延迟链，
        // 用户可能在面板弹出前就按了 Home；此时启动倒计时会在后台归零跳转。
        if (!inForeground) return
        if (!preferred.isValid()) return
        // 不应自动打开时（纯选择器 / 仅规则模式下命中默认浏览器），即便进入面板也不启动倒计时
        if (!shouldAutoOpen(preferred)) return

        val duration = countdownDuration()
        if (duration == 0L) return

        // 立即显示初始值并切换按钮（对齐 chenmc：观察者首个 emit 即刷新 UI），
        // 避免首帧空白 / 可见性切换竞态。后续每个 tick 只更新文字。
        // 倒计时显示移到默认应用对应行（见 ResolveAdapter），右上角设置按钮保持常显。
        adapter.setCountdownText(Prefs.formatSeconds(duration))

        // 旧 timer 被 stop() 后其延迟收尾的 stopListener 会把新倒计时的初始文本清掉
        // （首帧空白）。所有回调都带「代际校验」：只有当前 countdown 引用仍是自己才动 UI。
        val timer = Countdown(duration)
        timer.tickListener = Countdown.TickListener { remaining ->
            if (countdown === timer) adapter.setCountdownText(Prefs.formatSeconds(remaining))
        }
        timer.stopListener = Countdown.StopListener {
            if (countdown === timer) adapter.setCountdownText("")
        }
        timer.finishListener = Countdown.FinishListener {
            if (countdown !== timer) return@FinishListener
            adapter.setCountdownText("")
            // 计时自然结束：清除引用与引导态，避免失败回退后拦截后续点击
            countdown = null
            adapter.setCountdownActive(false)
            if (!openWith(preferred.packageName)) {
                // 直达失败（目标应用不支持该链接）→ 展开完整列表让用户改选
                sheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        countdown = timer
        timer.start()
        // 倒计时运行：除默认应用外整体半透明，引导用户先停表
        adapter.setCountdownActive(true)
    }

    protected fun cancelCountdown() {
        countdown?.stop()
        countdown = null
        // 清空默认应用行上的计时数字 + 取消半透明引导态。
        // ⚠️ 必须在这里同步清文本：Countdown.stop() 只置标记，真正收尾在下一个 100ms tick
        // 的 stopListener，而上面已把 countdown 置 null → 回调里的 `countdown === timer`
        // 代际校验恒为假，文本永远清不掉（数字卡在屏幕上）。
        if (::adapter.isInitialized) {
            adapter.setCountdownText("")
            adapter.setCountdownActive(false)
        }
    }

    // ------------------------------------------------------------ 跳转与收尾

    /**
     * 跳转指定应用。
     * @return 是否成功启动。失败（如规则应用只声明了特定深链路径、当前 URL 不在
     * 其 filter 范围内）时 toast 明确提示并**不结束本页**，用户可继续选其他应用。
     */
    protected fun openWith(packageName: String): Boolean {
        // 统一跳转出口的前台守卫：候选解析、0 时长秒开、倒计时归零都可能发生在
        // 后台线程回调里。若用户已按 Home / 切 App（onPause 置 inForeground=false），
        // 此时跳应用会把用户从桌面拉回。用户主动点击条目时必然在前台，不受影响。
        if (!inForeground) return false
        val link = targetLink ?: return false
        val uri = Uri.parse(link.url)
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(packageName)
        // 若该 App 是靠带 MIME 的查询命中的，跳转必须带上同样的 type，否则它的 filter 不匹配
        resolvedMime[packageName]?.let { intent.setDataAndType(uri, it) }
        val started = runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(this, R.string.app_cannot_handle_link, Toast.LENGTH_LONG).show()
            }
            .isSuccess
        // 仅当跳转真正成功时才记录使用（用于排序），避免失败的尝试污染排序
        if (started) {
            Prefs.recordUsage(this, packageName)
            finish()
        }
        return started
    }

    private fun openSettings() {
        cancelCountdown()
        leavingToSettings = true
        val intent = Intent(this, SettingsActivity::class.java)
        targetLink?.let { intent.putExtra(EXTRA_TARGET_URL, it.url) }
        // 关键：必须用 NEW_TASK 把设置页放到「本 App 自己的任务」（包名 affinity）里，
        // 而不是进当前这个空 affinity 的弹窗任务。
        // 否则弹窗任务会变成 [BottomSheet, Settings]，下次第三方 App 再发 VIEW+NEW_TASK
        // 时系统会复用这个空 affinity 任务并把栈顶的 SettingsActivity 直接提到前台 ——
        // 表现就是「再次唤起弹窗却跳到了主界面」。
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    /** 用户主动取消（点击顶部遮罩 / 低版本返回键）：带淡出动画收起面板 */
    protected fun cancel() {
        dismissWithAnimation()
    }

    /**
     * 统一的「带动画关闭」：遮罩淡出 + 卡片下滑，动画结束再 finish。
     *
     * 之前 cancel() 直接把遮罩置 INVISIBLE 并立即 finish，窗口瞬间销毁，
     * 顶部空白透明区域没有任何过渡；下滑到 HIDDEN 的回调里也直接 finish，
     * 同样丢了遮罩淡出。三条主动关闭路径（点遮罩 / 下滑卡片 / 返回键）统一走这里。
     *
     * 必须先停表再播动画：动画的 200ms 内倒计时若继续，可能触发幽灵跳转。
     * dismissing 防重入；下滑路径 setting state=HIDDEN 会再触发回调，靠 dismissing 挡住重复。
     */
    private fun dismissWithAnimation() {
        if (dismissing) return
        dismissing = true
        cancelCountdown()

        // 用属性动画把 alpha 真正渐变并停在 0。此前用 fade_out.xml（View 动画，
        // 无 fillAfter），动画结束 alpha 会回弹到 1，窗口销毁前遮罩重新变黑 ——
        // 表现就是「关了之后又闪一次半透明到全透明」。属性动画改的是真实属性，
        // 不会回弹。
        val bg = binding.grayBackground
        bg.animate().cancel()
        if (bg.visibility == View.VISIBLE) {
            bg.animate().alpha(0f).setDuration(FADE_OUT_MS).start()
        }
        // 卡片下滑到 HIDDEN 触发回调；回调里因 dismissing=true 不再重复关闭
        sheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN

        // 等淡出动画播完再结束窗口，避免瞬间消失。用 postDelayed 而非动画监听：
        // 遮罩可能已不可见（如重复唤醒复位态），此时没有动画对象可挂监听。
        mainHandler.postDelayed(dismissFinishRunnable, FADE_OUT_MS)
    }

    protected fun finishQuietly() {
        // 不要调用 overridePendingTransition(0, 0)：在 enableOnBackInvokedCallback=true 下，
        // 它会禁用系统预测性返回手势的预览动画（Android 12+ 已知坑，LinkSheet 也不这么做）。
        // 透明主题已用 windowAnimationStyle=@null 关闭传统转场，finish() 本身即无动画。
        finish()
    }

    @SuppressLint("ObsoleteSdkInt")
    private fun copyLink(text: String) {
        copyTextToClipboard(text)
        Toast.makeText(this, R.string.current_link_copied, Toast.LENGTH_SHORT).show()
    }

    /** 复制任意文本到剪贴板（复制链接、二维码非链接内容等共用） */
    protected fun copyTextToClipboard(text: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText(null, text))
    }

    /**
     * 点击下载按钮：弹「下载方式」选择。
     * - 首项 = 本应用自研下载器（前台服务：进度通知 / 暂停 / 取消 / 完成通知，
     *   目录可在设置页选择）；
     * - 其余 = 系统里能处理该下载链接的应用（浏览器 / 下载工具），点击交由其打开。
     */
    private fun downloadLink() {
        val url = targetLink?.url ?: return
        // 弹「下载方式」弹窗意味着用户要手动选：先停倒计时，避免归零掀掉弹窗（审查 #16）
        cancelCountdown()
        val uri = Uri.parse(url)

        // 设置了默认下载器：内置 → 直接下载；其他应用 → 直接重定向，不再弹选择
        when (val def = Prefs.getDefaultDownloader(this)) {
            OUR_DOWNLOADER -> {
                requestNotificationPermissionThen(url)
                return
            }
            "" -> Unit // 未设置：走下面的「下载方式」选择弹窗
            else -> {
                openWith(def)
                return
            }
        }

        // 候选 = 本应用 + 能处理该 URL 的系统应用（resolve 会带上 MIME 探测与图标解码，
        // 是整段链路最重的一步 → 移到后台线程，回主线程再弹选择框）
        val items = mutableListOf(
            AppInfo(
                packageName = OUR_DOWNLOADER,
                label = getString(R.string.download_via_app),
                icon = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_download_24),
                mimeType = null
            )
        )
        val base = Intent(Intent.ACTION_VIEW, uri).setPackage(null)
        lifecycleScope.launch(Dispatchers.IO) {
            val resolved = AppResolver.resolve(this@BaseResolveActivity, base)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                items.addAll(resolved)

                if (items.size == 1) {
                    // 只有本应用可选：直接开始下载（先请求通知权限，Android 13+）
                    requestNotificationPermissionThen(url)
                    return@withContext
                }

                val adapter = com.elleng.openwithotherbrowser.ui.AppListAdapter(items)
                SafeDialogs.show(this@BaseResolveActivity) {
                    MaterialAlertDialogBuilder(this@BaseResolveActivity)
                        .setTitle(R.string.download_chooser_title)
                        .setAdapter(adapter) { _, which ->
                            val picked = items.getOrNull(which) ?: return@setAdapter
                            if (picked.packageName == OUR_DOWNLOADER) {
                                requestNotificationPermissionThen(url)
                            } else {
                                // 交由系统应用（浏览器 / 下载工具）处理该链接
                                openWith(picked.packageName)
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .create()
                }
            }
        }
    }

    private fun startOurDownload(url: String) {
        com.elleng.openwithotherbrowser.service.DownloadService.start(this, url, null)
        Toast.makeText(this, R.string.download_started, Toast.LENGTH_SHORT).show()
        finishQuietly()
    }

    /** Android 13+ 通知运行时权限：未授权时也继续下载（只是无通知） */
    private fun requestNotificationPermissionThen(url: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                startOurDownload(url)
                return
            }
            pendingDownloadUrl = url
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
        } else {
            startOurDownload(url)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            // 无论授权与否都继续下载（未授权只是收不到通知）
            pendingDownloadUrl?.let { startOurDownload(it) }
            pendingDownloadUrl = null
        }
    }

    /** 启发式判断 URL 是否像「直接下载链接」（按路径扩展名） */
    private fun isDirectDownload(url: String): Boolean {
        val path = Uri.parse(url).path ?: return false
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return false
        return ext in DIRECT_DOWNLOAD_EXTENSIONS
    }

    /**
     * 按 URL 路径末段扩展名推断「文件类型图标」。
     * - 没有扩展名 / 扩展名不像文件（过短或含非单词字符）→ 视为网页，返回 null（走 favicon 逻辑）；
     * - 命中已知分类 → 返回对应类型图标；
     * - 命中「像文件但不在已知分类」→ 返回通用文件图标。
     */
    private fun fileTypeIcon(url: String): Int? {
        val path = Uri.parse(url).path ?: return null
        val ext = path.substringAfterLast('.', "").lowercase()
        // 扩展名须像文件：长度 2~6 且仅含字母 / 数字（排除 v1.2、a.b 这种伪扩展名）
        if (ext.length !in 2..6 || !ext.all { it.isLetterOrDigit() }) return null
        return when (ext) {
            in IMAGE_EXT -> R.drawable.ic_image_24
            in VIDEO_EXT -> R.drawable.ic_movie_24
            in ARCHIVE_EXT -> R.drawable.ic_archive_24
            in DOC_EXT -> R.drawable.ic_description_24
            in AUDIO_EXT -> R.drawable.ic_audio_file_24
            in APP_EXT -> R.drawable.ic_android_24
            else -> R.drawable.ic_insert_drive_file_24
        }
    }

    /** 把字节数格式化为带单位的易读文本（B / KB / MB / GB / TB，1024 进制）。 */
    private fun formatFileSize(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        var i = 0
        while (size >= 1024 && i < units.lastIndex) {
            size /= 1024
            i++
        }
        val value = if (i == 0) bytes.toString() else String.format(Locale.US, "%.1f", size)
        return "$value ${units[i]}"
    }

    // ------------------------------------------------------------ 长按菜单

    /** 长按候选项 → 三项菜单（chenmc 的 B0/C0） */
    private fun showAppMenu(app: AppInfo, anchor: View) {
        cancelCountdown()
        val popup = PopupMenu(this, anchor)
        popup.inflate(R.menu.popup_menu_app)

        val stick = app.packageName in Prefs.getStickSet(this)
        popup.menu.findItem(R.id.popup_menu_select_stick)
            .setTitle(if (stick) R.string.cancel_stick else R.string.select_stick)

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.popup_menu_do_not_show_again -> {
                    Prefs.addHidden(this, app.packageName)
                    refreshCandidates()
                    true
                }
                R.id.popup_menu_edit_domain_name -> {
                    openDomainRule(app.packageName)
                    true
                }
                R.id.popup_menu_select_stick -> {
                    Prefs.toggleStick(this, app.packageName)
                    refreshCandidates()
                    true
                }
                R.id.popup_menu_app_info -> {
                    openAppInfo(app.packageName)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun openDomainRule(packageName: String) {
        cancelCountdown()
        leavingToSettings = true
        Intent(this, DomainNameActivity::class.java).apply {
            putExtra(EXTRA_PACKAGE_NAME, packageName)
            targetLink?.let { putExtra(EXTRA_TARGET_URL, it.url) }
            // 同上：域名规则页也必须离开空 affinity 的弹窗任务，否则同样会被复用任务时带到前台
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }.also { startActivity(it) }
    }

    private fun openAppInfo(packageName: String) {
        cancelCountdown()
        // 与 openSettings / openDomainRule 一致：去系统页期间 onStop 不自杀，
        // 返回后还能继续选应用（onRestart 会刷新候选）
        leavingToSettings = true
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null))
            )
        }
    }

    override fun onRestart() {
        super.onRestart()
        // chenmc：从设置页回来，配置可能变了，重建候选列表
        if (leavingToSettings) {
            // 「始终显示包名」可能被改过，同步给适配器
            adapter.setShowPackage(Prefs.isAlwaysShowPackageName(this))
            refreshCandidates()
        }
        leavingToSettings = false
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
    }

    override fun onPause() {
        // 先置标记再停表：离开前台期间，后台回调里的 openWith 与延迟启动的
        // startCountdown 都要据此拒绝执行，否则用户按 Home 后仍会被拉回。
        inForeground = false
        super.onPause()
        // 离开前台的第一时间就停表（Home 键 / 切 App / 锁屏都会立即触发 onPause）。
        // 之前只在 onStop 停表，而透明 Activity 的 onStop 可能滞后，用户按 Home
        // 回桌面后倒计时仍在跑，归零触发 openWith → 从桌面被拉回、跳了应用。
        // 这里提前到 onPause 兜住，onStop 里的 cancelCountdown 保留作双保险（幂等）。
        cancelCountdown()
    }

    override fun onStop() {
        super.onStop()
        // 先停倒计时再 finish：从 finish() 到 onDestroy() 的间隙里倒计时仍可能
        // 触发 finishListener → openWith，产生「页面已退、又跳了个应用」的幽灵跳转。
        cancelCountdown()
        // chenmc：只要不是去设置页，就在 stop 时自我清理
        if (!leavingToSettings) finish()
    }

    /**
     * 触摸分发层停表：倒计时进行中，任何触摸（列表条目、链接卡片、拖拽手柄、遮罩）
     * 的 ACTION_DOWN 都立即停止倒计时。
     *
     * 为什么不能依赖列表的 click 事件停表：倒计时场景面板处于折叠态（peek）且可拖拽，
     * BottomSheetBehavior 参与触摸仲裁，首次 tap 容易被当作「拖拽起手」吞掉 click，
     * 表现为「点了没反应、计时器还在走、点好几次才停」。ACTION_DOWN 一定最先
     * 经过 Activity 分发（无论下游谁拦截），在此停表彻底摆脱对 click 的依赖。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // 新手势开始：清掉上一个手势可能残留的标记（该手势未产生 click 时会残留）
            touchCancelledCountdown = false
            if (countdown != null) {
                cancelCountdown()
                touchCancelledCountdown = true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        // P0#1：长按 Chip 的延迟回调若在销毁后触发会对已销毁 Activity show() 弹窗
        // （BadTokenException），销毁时必须摘掉。
        mainHandler.removeCallbacks(chipLongPress)
        mainHandler.removeCallbacks(dismissFinishRunnable)
        countdown?.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TARGET_URL = "TARGET_URL"
        const val EXTRA_PACKAGE_NAME = "PACKAGE_NAME"

        /** onSaveInstanceState：通知权限回调后待续跑的下载 URL */
        private const val KEY_PENDING_DOWNLOAD = "pending_download_url"

        const val TAG = "OpenWith"

        /** 下载方式弹窗里「本应用下载」的伪包名标记 */
        /** 内置下载器伪包名（设置页「默认下载器」复用同一值） */
        internal const val OUR_DOWNLOADER = "__our_downloader__"

        private const val QR_CACHE_TTL_MS = 60 * 60 * 1000L
        private const val QR_CACHE_MAX_FILES = 8

        /** 命中默认浏览器时折叠态（peek）占屏幕高度的比例 */
        private const val COLLAPSED_RATIO = 0.3f

        /** 「更多应用」弹窗高度占屏幕高度的比例 */
        private const val MORE_APPS_DIALOG_HEIGHT_RATIO = 0.8f

        /** 文件类型图标：按扩展名归类（与下载器直链判断互补，这里只用于选图标） */
        private val IMAGE_EXT = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "tiff", "ico"
        )
        private val VIDEO_EXT = setOf(
            "mp4", "flv", "rmvb", "mkv", "avi", "mov", "webm", "m4v", "wmv", "3gp", "mpg", "mpeg"
        )
        private val ARCHIVE_EXT = setOf(
            "7z", "zip", "rar", "cab", "tar", "gz", "tgz", "bz2", "xz", "zst", "lz4", "iso"
        )
        private val DOC_EXT = setOf(
            "html", "htm", "csv", "txt", "pdf", "xls", "xlsx", "doc", "docx",
            "ppt", "pptx", "epub", "rtf", "md", "json", "xml", "yaml", "yml"
        )
        private val AUDIO_EXT = setOf(
            "mp3", "wav", "flac", "m4a", "aac", "ogg", "wma", "opus", "ape"
        )
        private val APP_EXT = setOf(
            "apk", "apkm", "xapk", "exe", "dmg", "deb", "rpm", "msi"
        )

        /** 折叠态至少露出的列表行高（dp）：按真实行高优先，这里仅作兜底 */
        private const val LIST_ROW_MIN_DP = 76f
        private const val GRID_ROW_MIN_DP = 104f
        /** 双栏卡片行高（卡片 minHeight 64dp + 上下各 4dp 外边距） */
        private const val DUAL_ROW_MIN_DP = 72f

        /** 折叠态底部至少露出的行数（用户定稿） */
        private const val LIST_PEEK_ROWS = 3.5f
        private const val GRID_PEEK_ROWS = 1.5f
        private const val DUAL_PEEK_ROWS = 2.5f

        /** 关闭面板时顶部遮罩淡出时长 */
        const val FADE_OUT_MS = 200L

        /** 分词区滚动容器高度占屏幕高度的比例（限高，避免长链接撑满卡片） */
        const val TOKEN_SCROLL_SCREEN_RATIO = 0.25f

        /** 分词态 ⇄ 默认态交叉淡入淡出时长 */
        const val TOKEN_FADE_MS = 180L

        /** 冷启动补查：重试次数与间隔（实测首查约 330ms 后 PM 可见性缓存才补全，取 4 次/150ms 留余量） */
        const val COLD_RESOLVE_RETRIES = 4
        const val COLD_RESOLVE_RETRY_MS = 150L

        /** 进程内是否已完成过一次「冷启动补查」（缓存转暖后不再重试，避免每次打开都重查） */
        @JvmField val sColdVisibilityWarmed = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 自校正迭代的轮数上限，防止极端情况下死循环 */
        private const val MAX_CAP_ROUNDS = 6

        /** 限高兜底超时（毫秒），避免没等来 preDraw 时面板永远不弹 */
        private const val SHEET_CAP_TIMEOUT_MS = 600L

        /** 视为「直接下载链接」的扩展名（对标 LinkSheet 下载器对直链的判断） */
        private val DIRECT_DOWNLOAD_EXTENSIONS = setOf(
            "apk", "apkm", "xapk", "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz",
            "pdf", "exe", "dmg", "deb", "rpm", "msi", "iso",
            "mp3", "mp4", "m4a", "mkv", "avi", "mov", "webm", "flac", "wav",
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "epub", "txt", "csv", "json", "xml"
        )
    }
}
