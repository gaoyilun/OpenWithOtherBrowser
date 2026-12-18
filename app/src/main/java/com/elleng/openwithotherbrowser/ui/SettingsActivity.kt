package com.elleng.openwithotherbrowser.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.core.DefaultBrowserHelper
import com.elleng.openwithotherbrowser.core.UsageStatsHelper
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.BackupManager
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.databinding.ActivitySettingsBinding
import com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity
import com.elleng.openwithotherbrowser.ui.base.SafeDialogs
import com.elleng.openwithotherbrowser.ui.base.SystemBars
import com.elleng.openwithotherbrowser.ui.preferences.DefaultBrowserAlertPreference
import com.elleng.openwithotherbrowser.update.UpdateCheckDelegate
import com.elleng.openwithotherbrowser.update.UpdateDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设置主页（桌面入口）。
 *
 * 对位 chenmc 的 SettingsActivity：legacy PreferenceFragment + 自定义 DialogPreference。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // edge-to-edge：对根布局整体内缩。
        // 注意不能直接给 Toolbar 加 paddingTop——它的高度是 ?attr/actionBarSize（56dp），
        // 加了 padding 不会变高，只会把标题挤出可视区被裁掉。
        SystemBars.enableEdgeToEdge(this)
        SystemBars.applySystemBarInsets(binding.root)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        /**
         * 在线更新编排：后台只用 application context，宿主销毁时 release() 取消协程。
         * 通道未启用时 manualCheck() 仍可点，只提示「更新通道尚未配置」；
         * checkOnStart() 在通道未激活时直接返回，不会发任何请求。
         */
        private var updateDelegate: UpdateCheckDelegate? = null

        /**
         * 「备份配置」：先唤起系统保存文件选择器，拿到 URI 后在后台生成 JSON 再写出。
         * 把生成放在回调里而不是提前缓存，可避免选择器期间 Activity 重建导致内容丢失。
         */
        private val createBackupLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            val app = context?.applicationContext ?: return@registerForActivityResult
            lifecycleScope.launch(Dispatchers.IO) {
                val json = runCatching { BackupManager.exportJson(app) }.getOrNull()
                val saved = json != null && runCatching {
                    app.contentResolver.openOutputStream(uri)?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("no output stream")
                    true
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    if (isAdded) toast(if (saved) R.string.backup_saved else R.string.backup_failed)
                }
            }
        }

        /** 「还原配置」：读文件 → 校验 → 二次确认 → 后台整体覆盖 → 提示并刷新设置页 */
        private val openBackupLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            val app = context?.applicationContext ?: return@registerForActivityResult
            lifecycleScope.launch(Dispatchers.IO) {
                val raw = runCatching {
                    app.contentResolver.openInputStream(uri)?.use {
                        BackupManager.readJson(it)
                    }
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    if (raw == null || !BackupManager.isValidBackup(raw)) {
                        toast(R.string.restore_invalid_file)
                        return@withContext
                    }
                    SafeDialogs.show(requireContext()) {
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                            .setTitle(R.string.restore_confirm_title)
                            .setMessage(R.string.restore_confirm_message)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.restore_action) { _, _ -> applyRestore(app, raw) }
                            .create()
                    }
                }
            }
        }

        private fun toast(resId: Int) =
            Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()

        private fun toast(text: String) =
            Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()

        /** ACTION_CREATE_DOCUMENT：由系统文件选择器决定保存位置 */
        private fun createDocumentIntent(): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(
                    Intent.EXTRA_TITLE,
                    getString(
                        R.string.backup_file_name,
                        SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
                    )
                )
            }

        /** ACTION_OPEN_DOCUMENT：放宽 MIME，内容合法性交给 isValidBackup 校验 */
        private fun openDocumentIntent(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/json", "text/plain", "application/octet-stream")
                )
            }

        private fun setupBackupRestore() {
            val pref = findPreference<Preference>(KEY_BACKUP_RESTORE) ?: return
            pref.setOnPreferenceClickListener {
                SafeDialogs.show(requireContext()) {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.backup_restore)
                        .setItems(
                            arrayOf(
                                getString(R.string.backup_action),
                                getString(R.string.restore_action)
                            )
                        ) { _, which ->
                            when (which) {
                                0 -> createBackupLauncher.launch(createDocumentIntent())
                                1 -> openBackupLauncher.launch(openDocumentIntent())
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .create()
                }
                true
            }
        }

        private fun applyRestore(app: Context, raw: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val outcome = runCatching { BackupManager.restore(app, raw) }
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    val error = outcome.exceptionOrNull()
                    if (error != null) {
                        if (error is IllegalArgumentException) toast(R.string.restore_invalid_file)
                        else toast(getString(R.string.restore_failed, error.message ?: ""))
                        return@withContext
                    }
                    val skipped = outcome.getOrThrow().skipped
                    val message = if (skipped > 0) {
                        getString(R.string.restore_skipped, skipped)
                    } else {
                        getString(R.string.restore_done)
                    }
                    // 结果先用 Toast 落地（审查 #10）：转屏会 dismiss 掉下面的弹窗，
                    // 只靠弹窗的话「已还原 / 跳过 N 项」用户就看不到了。
                    toast(message)
                    // 覆盖写回了 SharedPreferences，重建 Activity 让所有 Preference 重新读值。
                    // 用 PositiveButton + OnCancel 而非 OnDismiss：转屏等配置变更会触发 dismiss，
                    // 那时再 recreate 会与系统自身的重建叠加。
                    var refreshed = false
                    val refresh = {
                        if (!refreshed && isAdded && !requireActivity().isFinishing) {
                            refreshed = true
                            requireActivity().recreate()
                        }
                    }
                    SafeDialogs.show(requireContext()) {
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                            .setMessage(message)
                            .setPositiveButton(R.string.ok) { _, _ -> refresh() }
                            .setOnCancelListener { refresh() }
                            .create()
                    }
                }
            }
        }

        /**
         * 去掉设置列表里的行间分割线。
         *
         * 主题里已把 android:divider 置空，但 androidx.preference 仍会根据
         * 某些机型/版本的 dividerHeight 回退值补一条 DividerItemDecoration，
         * 表现为分组之间残留几条孤立细线。这里直接清空 ItemDecoration，
         * 结果确定、不依赖主题解析顺序（MD3 的列表本来也不画行间线）。
         */
        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView?.let { rv ->
                while (rv.itemDecorationCount > 0) rv.removeItemDecorationAt(0)
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preference_main, rootKey)

            // 「尚未接管链接打开」提示条：必须在首帧绘制前定好显隐。
            // onCreatePreferences 早于 RecyclerView 首次绑定，此时同步检测并设 isVisible，
            // 首帧拿到的就是正确数据，不会出现「先画出卡片、下一帧再移除」的冷启动闪动。
            // onResume 中的调用只负责从系统设置返回后的状态刷新，不再影响首帧。
            updateDefaultBrowserAlert()

            // 排序方式切换：联动「自定义排序」「使用情况权限」可用性
            findPreference<ListPreference>(KEY_SORT_MODE)?.setOnPreferenceChangeListener { _, newValue ->
                val mode = newValue as String
                updateSortDependentPrefs(mode)
                if (mode == Prefs.SORT_MANUAL) seedManualOrderIfEmpty()
                true
            }
            updateSortDependentPrefs(Prefs.getSortMode(requireContext()))

            // 「使用情况访问权限」行尾【忽略】按钮：点击后永久隐藏整行
            setupUsageAccessIgnore()

            // 「自动跳转」总开关：开启时显示「自动打开默认浏览器 / 等待时间」，关闭时整组隐藏
            setupAutoJump()

            // 「链接分词」总开关：开启时显示「默认进入分词态」
            setupTokenizer()

            // 「备份与还原」：一行内二选一，走系统文件选择器
            setupBackupRestore()

            // 下载器开关切换：联动「默认下载器 / 下载目录」显隐
            findPreference<androidx.preference.Preference>(KEY_ENABLE_DOWNLOADER)
                ?.setOnPreferenceChangeListener { _, newValue ->
                    val enabling = (newValue as? Boolean) == true
                    // 启用下载器时：若用户此前没选过默认下载器，则默认选「内置下载器」，
                    // 避免开关开后还显示「未设置」，下载按钮也能直接走内置下载器。
                    if (enabling && Prefs.getDefaultDownloader(requireContext()).isEmpty()) {
                        Prefs.setDefaultDownloader(
                            requireContext(), BaseResolveActivity.OUR_DOWNLOADER
                        )
                    }
                    // 值即将取反；统一在回调后按最新值刷新（post 一帧）。
                    // ⚠️ Fragment 可能已 detach（审查 P2）：requireContext() 在回调里会崩，先查 isAdded。
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (!isAdded) return@post
                        updateDownloadVisibility()
                        updateDefaultDownloaderSummary()
                    }
                    true
                }

            setupDownloadDir()
            setupDefaultDownloader()
            updateDownloadVisibility()

            // 在线更新：入口常驻（未配置时点按提示），自动检查只在主线程空闲、通道激活时发请求
            updateDelegate = UpdateCheckDelegate(requireActivity()).also { delegate ->
                delegate.bindAboutPref(findPreference(KEY_ABOUT))
                delegate.refreshAboutSummary()
                delegate.checkOnStart()
            }
        }

        override fun onDestroy() {
            updateDelegate?.release()
            updateDelegate = null
            super.onDestroy()
        }

        // ---- 下载目录（自研下载器存储目标） ----

        private val dirPicker =
            registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) {
                    // 持久化 SAF 授权 + 记录目录。
                    // ⚠️ takePersistableUriPermission 需 try-catch（审查 P2）：部分文档提供方
                    // 返回的 URI 不支持持久化授权，会抛 SecurityException —— 目录本身仍可选用。
                    runCatching {
                        requireContext().contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    }
                    Prefs.setDownloadDirUri(requireContext(), uri.toString())
                }
                updateDownloadDirSummary()
            }

        private fun setupDownloadDir() {
            val pref = findPreference<Preference>(KEY_DOWNLOAD_DIR) ?: return
            updateDownloadDirSummary()
            pref.setOnPreferenceClickListener {
                SafeDialogs.show(requireContext()) {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.download_dir)
                        .setItems(
                            arrayOf(
                                getString(R.string.download_dir_pick),
                                getString(R.string.download_dir_reset)
                            )
                        ) { _, which ->
                            when (which) {
                                0 -> dirPicker.launch(null)
                                1 -> {
                                    Prefs.setDownloadDirUri(requireContext(), "")
                                    updateDownloadDirSummary()
                                }
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .create()
                }
                true
            }
        }

        /** 系统默认下载目录的真实完整路径，如 /storage/emulated/0/Download */
        @Suppress("DEPRECATION")
        private fun systemDownloadDirPath(): String =
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            ).absolutePath

        /**
         * 把 SAF tree URI 还原成完整目录路径（而非只显示最后一级目录名）。
         * treeDocumentId 常见形式：primary:Download/xxx、raw:/storage/...、<volume>:path。
         * 解析失败时退回原始 URI 字符串，保证始终有信息可读。
         */
        @Suppress("DEPRECATION")
        private fun readableTreePath(uriStr: String): String {
            val docId = runCatching {
                android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(uriStr))
            }.getOrNull() ?: return uriStr
            return when {
                docId.startsWith("raw:") -> docId.removePrefix("raw:")
                docId.startsWith("primary:") -> {
                    val rel = docId.removePrefix("primary:")
                    val base = android.os.Environment.getExternalStorageDirectory().absolutePath
                    if (rel.isEmpty()) base else "$base/$rel"
                }
                else -> {
                    val idx = docId.indexOf(':')
                    if (idx > 0) "/storage/${docId.substring(0, idx)}/${docId.substring(idx + 1)}"
                    else docId
                }
            }
        }

        /** 下载目录说明：系统默认与自定义目录都显示完整路径，不加任何多余前后缀 */
        private fun updateDownloadDirSummary() {
            val pref = findPreference<Preference>(KEY_DOWNLOAD_DIR) ?: return
            val uriStr = Prefs.getDownloadDirUri(requireContext())
            pref.summary = if (uriStr.isEmpty()) systemDownloadDirPath()
            else readableTreePath(uriStr)
        }

        // ---- 默认下载器（内置 / 系统应用；下载按钮按此直达） ----

        /** 默认下载器候选：内置下载器 + 全部浏览器（可下载 / 处理链接的应用）。
         *  含多次 PM 查询 + 图标解码，须在后台线程调用（审查 P1-8） */
        private fun buildDownloaderCandidates(ctx: Context): List<AppInfo> {
            val ours = AppInfo(
                packageName = BaseResolveActivity.OUR_DOWNLOADER,
                label = ctx.getString(R.string.download_via_app),
                icon = androidx.core.content.ContextCompat.getDrawable(
                    ctx, R.drawable.ic_download_24
                ),
                mimeType = null
            )
            return listOf(ours) + AppResolver.browsers(ctx)
        }

        private fun setupDefaultDownloader() {
            val pref = findPreference<com.elleng.openwithotherbrowser.ui.preferences.DownloaderSelectPreference>(
                KEY_DEFAULT_DOWNLOADER
            ) ?: return
            updateDefaultDownloaderSummary()
            pref.setOnPreferenceClickListener {
                // 候选解析在后台做，回主线程再弹窗（审查 P1-8）
                val ctx = requireContext()
                lifecycleScope.launch(Dispatchers.IO) {
                    val candidates = buildDownloaderCandidates(ctx)
                    withContext(Dispatchers.Main) {
                        if (!isAdded) return@withContext
                        val current = Prefs.getDefaultDownloader(requireContext())
                        val index = candidates.indexOfFirst { it.packageName == current }
                            .coerceAtLeast(0)
                        SafeDialogs.show(requireContext()) {
                            com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                                .setTitle(R.string.default_downloader_pick_title)
                                .setAdapter(AppSingleChoiceAdapter(candidates, index)) { _, which ->
                                    candidates.getOrNull(which)?.let { picked ->
                                        Prefs.setDefaultDownloader(requireContext(), picked.packageName)
                                        updateDefaultDownloaderSummary()
                                        updateDownloadVisibility()
                                        // 刷新行右侧的选中应用图标（DownloaderSelectPreference.onBindViewHolder）
                                        pref.refreshIcon()
                                    }
                                }
                                .setNegativeButton(R.string.cancel, null)
                                .create()
                        }
                    }
                }
                true
            }
        }

        private fun updateDefaultDownloaderSummary() {
            val pref = findPreference<Preference>(KEY_DEFAULT_DOWNLOADER) ?: return
            val ctx = requireContext()
            val def = Prefs.getDefaultDownloader(ctx)
            when (def) {
                "" -> pref.summary = getString(R.string.default_downloader_summary_none)
                BaseResolveActivity.OUR_DOWNLOADER ->
                    pref.summary = getString(R.string.default_downloader_summary_our)
                // 选了其它应用作下载器：先显示包名，后台取应用名后回填（审查 P1-8）。
                // 说明只保留应用名称，不再加「当前：」前缀
                else -> {
                    pref.summary = def
                    lifecycleScope.launch(Dispatchers.IO) {
                        val label = AppResolver.labelOf(ctx, def)
                        withContext(Dispatchers.Main) {
                            if (isAdded && Prefs.getDefaultDownloader(requireContext()) == def) {
                                pref.summary = label ?: def
                            }
                        }
                    }
                }
            }
        }

        /** 下载分组显隐联动：总开关关闭 → 只留开关；默认非内置 → 隐藏「下载目录」 */
        private fun updateDownloadVisibility() {
            val enabled = Prefs.isDownloaderEnabled(requireContext())
            val def = Prefs.getDefaultDownloader(requireContext())
            findPreference<Preference>(KEY_DEFAULT_DOWNLOADER)?.isVisible = enabled
            findPreference<Preference>(KEY_DOWNLOAD_DIR)?.isVisible =
                enabled && def == BaseResolveActivity.OUR_DOWNLOADER
        }

        // ---- 关于弹窗（完全对标 adbSwitch：图标 / 名称+版本 / 包名 / 主页图标 / 构建时间） ----

        private fun showAboutDialog() {
            val pm = requireContext().packageManager
            val version = runCatching {
                pm.getPackageInfo(requireContext().packageName, 0).versionName ?: "?"
            }.getOrDefault("?")

            // 结构化布局（dialog_about.xml）：直接给各 TextView 设文本，
            // 不使用带 %1$s 占位符的字符串，避免占位符未填充而原样显示。
            val view = layoutInflater.inflate(R.layout.dialog_about, null)
            view.findViewById<android.widget.TextView>(R.id.about_name_version).text =
                getString(R.string.app_name) + " " + version
            view.findViewById<android.widget.TextView>(R.id.about_package).text =
                requireContext().packageName
            view.findViewById<android.widget.TextView>(R.id.about_build_time).text =
                getString(R.string.about_build_time_label) +
                    com.elleng.openwithotherbrowser.BuildConfig.BUILD_TIME
            // 右侧信息图标：打开开发者主页
            view.findViewById<android.widget.ImageView>(R.id.about_info).setOnClickListener {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DEVELOPER_HOME_PAGE)))
                }
            }
            SafeDialogs.show(requireContext()) {
                com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                    .setView(view)
                    // 「检查更新」常驻可见：未配置时由 manualCheck() 提示，不隐藏入口
                    .setNeutralButton(R.string.update_check, null)
                    .setPositiveButton(R.string.ok, null)
                    .create()
                    .apply {
                        // 点击在 show 之前接管，否则点击会先 dismiss 弹窗
                        setOnShowListener {
                            getButton(android.app.AlertDialog.BUTTON_NEUTRAL)
                                ?.setOnClickListener { updateDelegate?.manualCheck() }
                        }
                    }
            }
        }

        override fun onResume() {
            super.onResume()
            val host = requireActivity()
            UpdateDialog.onHostResumed(host)
            UpdateDialog.restorePending(host) { url ->
                runCatching { host.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
            // 从系统「使用情况访问」页返回后刷新授权状态与相关显隐
            updateSortDependentPrefs(Prefs.getSortMode(requireContext()))
            updateDownloadVisibility()
            // 审查 P2：onResume 不刷默认下载器摘要的话，在其它入口改了默认下载器
            // （如下载按钮首次使用时写入「内置」）回来后摘要会停留在旧值
            updateDefaultDownloaderSummary()
            // 从系统「默认浏览器」设置返回后刷新提示条显隐（首帧显隐已在 onCreatePreferences 定好）
            updateDefaultBrowserAlert()
            // 回到设置页时按最新「自动跳转」总开关状态修正下属项显隐
            updateAutoJumpDependents(Prefs.isAutoJump(requireContext()))
        }

        /** 未设为默认浏览器时显示顶部提示条（已设为默认则隐藏），随列表一起滚动 */
        private fun updateDefaultBrowserAlert() {
            findPreference<DefaultBrowserAlertPreference>(KEY_DEFAULT_BROWSER_ALERT)
                ?.isVisible = !DefaultBrowserHelper.isDefaultBrowser(requireContext())
        }

        /**
         * 排序模式联动的显隐与描述：
         *  - 手动排序：显示「自定义排序」，隐藏「使用情况访问权限」；
         *  - 使用情况排序：已授权 → 隐藏权限项（描述后追加「已授权」）；
         *    未授权 → 显示权限项（红色叹号图标提醒）。
         */
        private fun updateSortDependentPrefs(mode: String) {
            findPreference<Preference>(KEY_MANUAL_SORT)?.isVisible = (mode == Prefs.SORT_MANUAL)
            updateUsageAccessPref(mode)
            updateSortModeSummary(mode)
        }

        /** 使用情况权限项：仅「使用情况排序 + 未授权 + 未点过忽略」时显示，带红色圆圈叹号图标 */
        private fun updateUsageAccessPref(mode: String) {
            val pref = findPreference<Preference>(KEY_USAGE_ACCESS) ?: return
            val has = UsageStatsHelper.hasPermission(requireContext())
            val dismissed = Prefs.isUsageAccessDismissed(requireContext())
            pref.isVisible = (mode == Prefs.SORT_USAGE) && !has && !dismissed
            pref.icon = if (!has) {
                androidx.core.content.ContextCompat.getDrawable(
                    requireContext(), R.drawable.ic_error_24
                )?.mutate()?.apply {
                    setTint(
                        com.google.android.material.color.MaterialColors.getColor(
                            requireContext(),
                            androidx.appcompat.R.attr.colorError,
                            "usage access error icon tint"
                        )
                    )
                }
            } else {
                null
            }
        }

        /** 给「使用情况访问权限」行尾的【忽略】按钮注入回调 */
        private fun setupUsageAccessIgnore() {
            val pref =
                findPreference<com.elleng.openwithotherbrowser.ui.preferences.UsageAccessPreference>(
                    KEY_USAGE_ACCESS
                ) ?: return
            pref.onIgnore = { dismissUsageAccess() }
        }

        /**
         * 永久隐藏「使用情况访问权限」整行：
         *  - 持久化标记，下次进入设置也不再显示（即使之后撤销授权）；
         *  - 立即把当前行设为不可见。
         */
        private fun dismissUsageAccess() {
            Prefs.setUsageAccessDismissed(requireContext(), true)
            findPreference<Preference>(KEY_USAGE_ACCESS)?.isVisible = false
        }

        /**
         * 「自动跳转」总开关联动下属项显隐：
         * - 关闭（纯选择器）→ 隐藏「自动打开默认浏览器」「等待时间」，二者均无意义；
         * - 开启 → 显示这两项，由「自动打开默认浏览器」选「无」(仅规则) 或某应用 (全局)。
         *
         * 注意：「域名规则」同属本分组但**始终显示**，不在这里隐藏——纯选择器模式下规则
         * 仍会把对应应用置顶/高亮，且用户随时需要增删改规则。
         */
        private fun setupAutoJump() {
            findPreference<com.elleng.openwithotherbrowser.ui.preferences.MaterialSwitchPreference>(
                KEY_AUTO_JUMP
            )?.setOnPreferenceChangeListener { _, newValue ->
                updateAutoJumpDependents((newValue as? Boolean) == true)
                true
            }
            updateAutoJumpDependents(Prefs.isAutoJump(requireContext()))
        }

        /**
         * 跟随总开关：
         * - 说明文案按状态切换（关闭=每次手动选择；开启=按规则/默认浏览器自动跳转）；
         * - 显隐「自动打开默认浏览器 / 等待时间」。
         */
        private fun updateAutoJumpDependents(on: Boolean) {
            findPreference<Preference>(KEY_AUTO_JUMP)?.summary = getString(
                if (on) R.string.auto_jump_summary_on else R.string.auto_jump_summary_off
            )
            findPreference<Preference>(KEY_DEFAULT_BROWSER)?.isVisible = on
            findPreference<Preference>(KEY_COUNT_DOWN)?.isVisible = on
        }

        /** 链接分词：总开关控制「默认进入分词态」的显隐 */
        private fun setupTokenizer() {
            findPreference<com.elleng.openwithotherbrowser.ui.preferences.MaterialSwitchPreference>(
                KEY_ENABLE_TOKENIZER
            )?.setOnPreferenceChangeListener { _, newValue ->
                val on = (newValue as? Boolean) == true
                findPreference<Preference>(KEY_TOKENIZER_AUTO_ENTER)?.isVisible = on
                true
            }
            findPreference<Preference>(KEY_TOKENIZER_AUTO_ENTER)?.isVisible =
                Prefs.isTokenizerEnabled(requireContext())
        }

        /** 排序方式描述 = 当前条目文本；已授权使用情况访问时追加「· 已授权」 */
        private fun updateSortModeSummary(mode: String) {
            val pref = findPreference<ListPreference>(KEY_SORT_MODE) ?: return
            val idx = pref.findIndexOfValue(mode)
            val entry = pref.entries?.getOrNull(idx)?.toString() ?: return
            pref.summary = if (mode == Prefs.SORT_USAGE &&
                UsageStatsHelper.hasPermission(requireContext())
            ) {
                getString(R.string.sort_mode_authorized_suffix, entry)
            } else {
                entry
            }
        }

        /**
         * 首次切到「手动排序」时，用当前使用情况顺序预填手动顺序（之后不再改动）。
         * 对齐需求：手动排序默认就是按使用情况排好的，用户再在此基础上自定义。
         * 聚合 30 天使用统计 + queryIntentActivities 较重，放后台线程执行（审查 #14）。
         */
        private fun seedManualOrderIfEmpty() {
            val ctx = requireContext()
            lifecycleScope.launch(Dispatchers.IO) {
                if (Prefs.getManualOrder(ctx).isNotEmpty()) return@launch
                val pm = ctx.packageManager
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
                val pkgs = runCatching {
                    pm.queryIntentActivities(intent, 0)
                        .map { it.activityInfo.packageName }.distinct()
                }.getOrDefault(emptyList())
                val hasUsage = UsageStatsHelper.hasPermission(ctx)
                val sys = if (hasUsage) UsageStatsHelper.query(ctx) else emptyMap()
                val ordered = pkgs.sortedWith(
                    compareByDescending<String> { sys[it]?.lastUsed ?: Prefs.lastUsed(ctx, it) }
                        .thenByDescending { sys[it]?.foregroundTime ?: Prefs.usageCount(ctx, it).toLong() }
                )
                Prefs.setManualOrder(ctx, ordered)
            }
        }

        override fun onPreferenceTreeClick(preference: Preference): Boolean {
            when (preference.key) {
                KEY_DOMAIN_RULES -> {
                    startActivity(Intent(requireActivity(), DomainRulesActivity::class.java))
                    return true
                }
                KEY_HIDDEN -> {
                    startActivity(Intent(requireActivity(), HiddenAppsActivity::class.java))
                    return true
                }
                KEY_MANUAL_SORT -> {
                    startActivity(Intent(requireActivity(), ManualSortActivity::class.java))
                    return true
                }
                KEY_USAGE_ACCESS -> {
                    // 打开系统「使用情况访问」授权页（appop 权限无法用普通运行时弹窗授予）
                    runCatching {
                        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    }
                    return true
                }
                KEY_ABOUT -> {
                    showAboutDialog()
                    return true
                }
            }
            return super.onPreferenceTreeClick(preference)
        }

        companion object {
            private const val KEY_HIDDEN = "browser_not_show_list"
            private const val KEY_DOMAIN_RULES = "domain_rules"
            private const val KEY_DEFAULT_BROWSER_ALERT = "default_browser_alert"
            private const val KEY_USAGE_ACCESS = "usage_access"
            private const val KEY_COUNT_DOWN = "default_browser_count_down"
            private const val KEY_DEFAULT_BROWSER = "default_web_browser"
            private const val KEY_AUTO_JUMP = "auto_jump"
            private const val KEY_ENABLE_TOKENIZER = "enable_tokenizer"
            private const val KEY_TOKENIZER_AUTO_ENTER = "tokenizer_auto_enter"
            private const val KEY_SORT_MODE = "sort_mode"
            private const val KEY_MANUAL_SORT = "manual_sort"
            private const val KEY_ENABLE_DOWNLOADER = "enable_downloader"
            private const val KEY_DEFAULT_DOWNLOADER = "default_downloader"
            private const val KEY_DOWNLOAD_DIR = "download_dir"
            private const val KEY_ABOUT = "about"
            private const val KEY_BACKUP_RESTORE = "backup_restore"

            /** 开发者主页（与 adbSwitch / NoAutoBTConnect 同一 GitHub 账号） */
            private const val DEVELOPER_HOME_PAGE = "https://github.com/gaoyilun"
        }
    }
}
