package com.elleng.openwithotherbrowser.update

import android.content.Context
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.databinding.DialogUpdateBinding
import com.elleng.openwithotherbrowser.ui.base.SafeDialogs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * 「发现新版本」弹窗：更新说明 + 下载进度 + 安装。
 *
 * 「安装未知应用」授权闭环（本轮保留的关键细节）：
 * 下载完成后若缺授权，[UpdateDownloader.install] 跳系统设置页并返回 false；弹窗停在
 * 「等待授权」状态并记住会话。用户授权后返回，宿主在 onResume 调 [onHostResumed]，
 * 若已授权则复用磁盘上 SHA-256 校验通过的 APK 直接续装（绝不重新下载）。
 * 点「重试」走同一条复用路径；未授权就返回则保持等待态。
 *
 * 恢复态不替用户做决定（修复「返回应用即反复弹安装 / 杀后台重开直接弹窗」）：
 * 冷启动从磁盘恢复时，只有磁盘上存在 SHA-256 校验通过的完整包、且目标版本确实更高，
 * 才恢复成「等待安装」状态——【不自动下载、不自动拉起安装器】，由用户主动点「安装」
 * 才进入安装流程（即代表用户打算更新）。关掉弹窗即视为放弃：删除已下载包并清记录。
 * 下载中断、文件残缺、校验失败、版本已装上：一律静默清理，不弹窗打扰。
 *
 * 无「忽略」按钮：弱提示路线，发现新版要么更新、要么关掉弹窗。
 * 强制更新（mandatory）时不允许点外部/返回关闭。
 */
object UpdateDialog {
    /** 主通道失败/用户想换渠道时的回调（交由外部打开浏览器）。 */
    fun interface Listener {
        fun onOpenUrl(url: String)
    }

    /**
     * 一次「下载→安装」会话。静态持有是因为宿主 onResume 需要找到当前会话；
     * 宿主用弱引用（下载线程可能跑几十秒，期间 Activity 被销毁不该被钉住）。
     */
    private class Session(
        host: Context,
        val app: Context,
        val info: UpdateInfo,
        val dialog: AlertDialog,
        val binding: DialogUpdateBinding
    ) {
        val hostRef = WeakReference(host)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        /** install() 因缺安装授权返回 false 后置 true，授权回来自动续装。 */
        var awaitingInstallPermission = false
        /** 防止「重试」与 onHostResumed 续装并发拉起两条下载任务。 */
        var downloading = false
        /** 已拉起系统安装器：此时删包会早于用户确认，交给冷启动清理处理。 */
        var installLaunched = false
    }

    private var sSession: Session? = null

    private enum class PendingStage {
        DOWNLOADING, DOWNLOADED, AWAITING_PERMISSION, INSTALL_LAUNCHED,
        /** 恢复态：完整包已就绪，等待用户主动点「安装」，不自动续装。 */
        READY_TO_INSTALL
    }

    private const val PREFS = "update_prefs"
    private const val KEY_PENDING_INFO = "pending_update_info"
    private const val KEY_PENDING_STAGE = "pending_update_stage"

    fun show(context: Context, info: UpdateInfo, listener: Listener?) {
        showInternal(context, info, listener, resumeStage = null)
    }

    /**
     * 冷启动恢复未完成的更新——【只恢复到「等待用户点击」为止，不自动下载、不自动拉起安装器】。
     *
     * 判断用户意图不可能：从安装器返回、杀后台重开，都无法得知用户想继续还是放弃。
     * 因此这里只做一件事：若磁盘上有 SHA-256 校验通过的完整包、且目标版本确实更高，
     * 就恢复成「等待安装」状态把决定权交还用户；其余情况（下载中断/文件残缺/校验失败/
     * 版本已装上）一律静默清理，绝不主动弹窗打扰正常使用。
     */
    fun restorePending(context: Context, listener: Listener?) {
        if (!UpdateConfig.ENABLED || sSession?.dialog?.isShowing == true) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_INFO, null) ?: return
        val info = runCatching { decodeInfo(JSONObject(raw)) }.getOrNull() ?: run {
            clearPending(context)
            return
        }
        val current = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
            }
        }.getOrDefault(Long.MAX_VALUE)
        if (info.versionCode <= current) {
            // 更新已生效（或当前版本更高）：清记录并回收可能残留的包
            UpdateDownloader.discardDownload(context)
            clearPending(context)
            return
        }
        // 只有「完整 + sha256 校验通过 + 有可用直链」的包才值得恢复成等待安装态。
        // 缺 sha256（蒲公英通道）无法校验，一律清理，交由用户下次主动检查。
        val cached = UpdateDownloader.downloadedFile(context)
        val ready = !info.sha256.isNullOrBlank() &&
            info.apkUrls.isNotEmpty() &&
            UpdateDownloader.looksValid(cached) &&
            UpdateDownloader.sha256Matches(cached, info.sha256)
        if (!ready) {
            // 下载中断、文件残缺、校验失败：静默清理，不弹窗、不下载、不安装
            UpdateDownloader.discardDownload(context)
            clearPending(context)
            return
        }
        showInternal(context, info, listener, PendingStage.READY_TO_INSTALL)
    }

    private fun showInternal(
        context: Context,
        info: UpdateInfo,
        listener: Listener?,
        resumeStage: PendingStage?
    ) {
        if (!info.hasUpdate) return

        val binding = DialogUpdateBinding.inflate(LayoutInflater.from(context))
        if (info.notes.isBlank()) {
            binding.updateNotes.visibility = View.GONE
        } else {
            binding.updateNotes.text = info.notes.trim()
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.update_found, info.versionName))
            .setView(binding.root)
            // 点击逻辑在 onShow 里接管，否则点了就自动 dismiss，来不及显示进度
            .setPositiveButton(R.string.update_now, null)
            .setNeutralButton(R.string.update_backup, null)
        val dialog = builder.create()
        val session = Session(context, context.applicationContext, info, dialog, binding)

        dialog.setOnDismissListener {
            if (sSession === session) sSession = null
            session.downloading = false
            UpdateDownloader.cancelActiveDownload()
            session.scope.cancel()
            // 用户放弃本次更新（且没有在等安装授权、也没有拉起安装器）时立即回收文件。
            // installLaunched=true 的场景不能在这里删：安装器尚未确认，且提交后进程会被杀，
            // 那种情况由冷启动空闲清理按版本号判断（见 UpdateDownloader.cleanupStale）。
            if (!session.installLaunched && !session.awaitingInstallPermission) {
                UpdateDownloader.discardDownload(session.app)
                clearPending(session.app)
            }
        }
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

            if (neutral != null) {
                val fallback = info.fallbackUrl
                if (info.mandatory || fallback.isNullOrBlank()) {
                    neutral.visibility = View.GONE
                } else {
                    neutral.setOnClickListener {
                        listener?.onOpenUrl(fallback)
                        dialog.dismiss()
                    }
                }
            }

            // 恢复态：「等待安装」——按钮改为「安装」，点击只复用已校验缓存拉起安装器，
            // 绝不重新下载、也不在这里自动安装（决定是否更新的是用户这一次点击）。
            if (resumeStage == PendingStage.READY_TO_INSTALL) {
                positive?.setText(R.string.update_install)
                binding.updateNotes.visibility = View.GONE
                binding.updateProgressText.visibility = View.VISIBLE
                binding.updateProgressText.setText(R.string.update_ready_to_install)
                positive?.setOnClickListener { installReadyApk(session) }
                return@setOnShowListener
            }

            // 直链下载必须同时有直链与 sha256：缺 sha256 时主按钮退化为打开安装页，
            // 否则「立刻更新」必失败并误导用户。
            val directDownload = info.apkUrls.isNotEmpty() && !info.sha256.isNullOrBlank()
            if (!directDownload) {
                positive?.setText(R.string.update_open_page)
            }
            positive?.setOnClickListener {
                if (!directDownload) {
                    listener?.onOpenUrl(
                        info.fallbackUrl?.takeIf { it.isNotBlank() }
                            ?: UpdateConfig.PGYER_PAGE_URL
                    )
                    if (!info.mandatory) dialog.dismiss()
                    return@setOnClickListener
                }
                startDownload(session)
            }
            if (resumeStage != null) resumeSession(session, resumeStage)
        }
        dialog.setCancelable(!info.mandatory)
        SafeDialogs.show(context) { dialog }
        sSession = session
    }

    /**
     * 宿主 onResume 回调：弹窗停在「等待安装授权」且用户刚在系统设置里完成授权返回时，
     * 复用已下载的 APK 续装（内部命中缓存，不重新下载）。未授权返回则什么都不做。
     */
    fun onHostResumed(host: Context) {
        val session = sSession ?: return
        if (!session.awaitingInstallPermission || !session.dialog.isShowing) return
        if (session.hostRef.get() !== host) {
            // 宿主已重建（配置变更/进程回收后恢复）：旧弹窗已随旧实例销毁，会话作废
            sSession = null
            return
        }
        if (!canInstall(host)) return // 仍未授权：保持「等待授权」状态
        session.awaitingInstallPermission = false
        startDownload(session)
    }

    /** 下载 → 校验 → 拉起安装器；后台在 download() 内部，UI 更新回主线程。 */
    private fun startDownload(session: Session) {
        if (session.downloading) return
        session.downloading = true
        savePending(session, PendingStage.DOWNLOADING)
        val info = session.info
        val binding = session.binding
        val positive = session.dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positive?.isEnabled = false
        binding.updateNotes.visibility = View.GONE
        binding.updateProgressBar.visibility = View.VISIBLE
        binding.updateProgressBar.isIndeterminate = true
        binding.updateProgressText.visibility = View.VISIBLE
        binding.updateProgressText.setText(R.string.update_preparing)

        session.scope.launch {
            var failure: String? = null
            var installed = false
            try {
                val cached = UpdateDownloader.downloadedFile(session.app)
                val apk: File = if (
                    !info.sha256.isNullOrBlank() &&
                    UpdateDownloader.looksValid(cached) &&
                    UpdateDownloader.sha256Matches(cached, info.sha256)
                ) {
                    // 之前下载完成但没装上（缺授权/中途返回）：校验通过就直接复用
                    cached
                } else {
                    UpdateDownloader.download(
                        session.app,
                        info.apkUrls,
                        info.sha256.orEmpty(),
                        isCancelled = { !session.scope.isActive }
                    ) { progress ->
                        // 回调发生在 IO 线程，必须切回主线程再写 UI
                        session.scope.launch(Dispatchers.Main.immediate) {
                            if (!session.scope.isActive) return@launch
                            binding.updateProgressBar.isIndeterminate = false
                            binding.updateProgressBar.progress = (progress.fraction * 100).toInt()
                            if (progress.totalBytes > 0) {
                                binding.updateProgressText.text = session.app.getString(
                                    R.string.update_progress,
                                    formatSize(progress.downloadedBytes),
                                    formatSize(progress.totalBytes),
                                    formatSize(progress.speedBytesPerSec)
                                )
                            } else {
                                binding.updateProgressText.setText(R.string.update_downloading)
                            }
                        }
                    }
                }
                // 下载/校验完成后先持久化，再拉起安装器；进程被杀也能在下次启动续装。
                savePending(session, PendingStage.DOWNLOADED)
                installed = UpdateDownloader.install(session.app, apk)
                if (installed) {
                    session.installLaunched = true
                    savePending(session, PendingStage.INSTALL_LAUNCHED)
                }
            } catch (t: Throwable) {
                failure = t.message ?: t.toString()
                if (session.scope.isActive) clearPending(session.app)
            }

            if (!session.scope.isActive) return@launch
            session.downloading = false
            if (installed) {
                session.dialog.dismiss()
                return@launch
            }
            binding.updateProgressBar.visibility = View.GONE
            binding.updateProgressText.visibility = View.VISIBLE
            if (failure == null) {
                // install() 返回 false：缺「安装未知应用」授权时它已跳系统设置页。
                // 记住等待状态；若权限其实已授予（如设备上没有安装器），按失败处理，
                // 避免 onHostResumed 无意义自旋。
                val missingPermission = !canInstall(session.app)
                session.awaitingInstallPermission = missingPermission
                if (missingPermission) savePending(session, PendingStage.AWAITING_PERMISSION)
                binding.updateProgressText.setText(
                    if (missingPermission) R.string.update_need_install_permission
                    else R.string.update_download_failed
                )
            } else {
                binding.updateProgressText.setText(R.string.update_download_failed)
            }
            positive?.isEnabled = true
            positive?.setText(R.string.update_retry)
        }
    }

    private fun resumeSession(session: Session, stage: PendingStage) {
        if (stage == PendingStage.AWAITING_PERMISSION && !canInstall(session.app)) {
            session.awaitingInstallPermission = true
            session.binding.updateNotes.visibility = View.GONE
            session.binding.updateProgressText.visibility = View.VISIBLE
            session.binding.updateProgressText.setText(R.string.update_need_install_permission)
            return
        }
        startDownload(session)
    }

    /**
     * 恢复态「安装」按钮：复用磁盘上已校验通过的 APK，仅拉起系统安装器。
     * 不重新下载（sha256 已在 [restorePending] 校验）；缺授权时跳设置页并保持等待态，
     * 与授权返回后的 [onHostResumed] 续装走同一条路径。
     */
    private fun installReadyApk(session: Session) {
        if (session.downloading) return
        val apk = UpdateDownloader.downloadedFile(session.app)
        // 双保险：真正安装前再校验一次，避免磁盘文件在等待期间被替换/损坏
        if (!UpdateDownloader.looksValid(apk) ||
            session.info.sha256.isNullOrBlank() ||
            !UpdateDownloader.sha256Matches(apk, session.info.sha256)
        ) {
            UpdateDownloader.discardDownload(session.app)
            clearPending(session.app)
            session.dialog.dismiss()
            return
        }
        val positive = session.dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positive?.isEnabled = false
        session.downloading = true
        session.scope.launch {
            val installed = UpdateDownloader.install(session.app, apk)
            if (!session.scope.isActive) return@launch
            session.downloading = false
            if (installed) {
                session.installLaunched = true
                savePending(session, PendingStage.INSTALL_LAUNCHED)
                session.dialog.dismiss()
            } else {
                val missingPermission = !canInstall(session.app)
                session.awaitingInstallPermission = missingPermission
                if (missingPermission) savePending(session, PendingStage.AWAITING_PERMISSION)
                session.binding.updateProgressText.setText(
                    if (missingPermission) R.string.update_need_install_permission
                    else R.string.update_download_failed
                )
                positive?.isEnabled = true
            }
        }
    }

    private fun savePending(session: Session, stage: PendingStage) {
        val json = encodeInfo(session.info).toString()
        session.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PENDING_INFO, json)
            .putString(KEY_PENDING_STAGE, stage.name)
            .commit()
    }

    private fun clearPending(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_PENDING_INFO)
            .remove(KEY_PENDING_STAGE)
            .commit()
    }

    private fun encodeInfo(info: UpdateInfo): JSONObject = JSONObject().apply {
        put("hasUpdate", info.hasUpdate)
        put("versionCode", info.versionCode)
        put("versionName", info.versionName)
        put("notes", info.notes)
        put("mandatory", info.mandatory)
        put("apkUrls", JSONArray(info.apkUrls))
        put("fallbackUrl", info.fallbackUrl)
        put("sha256", info.sha256)
        put("source", info.source.name)
    }

    private fun decodeInfo(json: JSONObject): UpdateInfo {
        val urls = json.optJSONArray("apkUrls") ?: JSONArray()
        return UpdateInfo(
            hasUpdate = json.optBoolean("hasUpdate", true),
            versionCode = json.optInt("versionCode", 0),
            versionName = json.optString("versionName", ""),
            notes = json.optString("notes", ""),
            mandatory = json.optBoolean("mandatory", false),
            apkUrls = (0 until urls.length()).map { urls.optString(it, "") }.filter { it.isNotBlank() },
            fallbackUrl = json.optString("fallbackUrl").ifEmpty { null },
            sha256 = json.optString("sha256").ifEmpty { null },
            source = runCatching { UpdateSource.valueOf(json.optString("source", "NONE")) }
                .getOrDefault(UpdateSource.NONE)
        )
    }

    private fun canInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    private fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> "0 B"
        bytes < 1024 * 1024 -> String.format(Locale.getDefault(), "%d KB", bytes / 1024)
        else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
