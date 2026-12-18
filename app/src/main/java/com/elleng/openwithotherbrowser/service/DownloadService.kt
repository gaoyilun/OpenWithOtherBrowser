package com.elleng.openwithotherbrowser.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.documentfile.provider.DocumentFile
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 自研简易下载器（前台服务）。
 *
 * 能力（对齐需求）：
 * - 下载目录：默认系统下载目录（MediaStore Downloads）；设置页可用 SAF 选择
 *   自定义目录（tree URI 持久化，见 [Prefs.getDownloadDirUri]）；
 * - 通知显示下载进度（百分比 / 不定进度），带「暂停 / 继续」「取消」动作；
 * - 暂停后可从断点续传（服务器不支持 Range 时自动从头重下）；
 * - 完成后发高优先级通知，点击可直接打开文件；
 * - 同一时间只允许一个下载任务，重复发起时提示进行中。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 下载状态（主线程改 / IO 线程读，volatile 保证可见性） */
    @Volatile private var paused = false
    @Volatile private var cancelled = false
    /** 失败态：保留断点并挂出「重试 / 删除」通知，保持前台等待用户操作 */
    @Volatile private var failed = false

    /** 下载状态在主线程写、IO 协程读，一律 @Volatile 保证可见性（审查 P2） */
    @Volatile private var url: String? = null
    @Volatile private var displayName: String? = null
    @Volatile private var downloaded = 0L
    /** 最近一次已知的总字节数（暂停/恢复时显示真实进度百分比；-1 = 未知） */
    @Volatile private var currentTotal: Long = -1L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                paused = true
                updatePausedNotification()
            }
            ACTION_RESUME -> {
                paused = false
                // 恢复后立刻刷新进度通知，避免通知短暂停留在「已暂停 X%」旧值
                notifyProgress(currentTotal)
            }
            ACTION_CANCEL -> {
                cancelled = true
                paused = false
            }
            ACTION_RETRY -> {
                // 失败态保留断点：从已下载字节继续（不重置 downloaded）
                val retryUrl = url ?: return START_NOT_STICKY
                val retryName = displayName ?: inferName(retryUrl)
                if (running) {
                    // 同一时间只允许一个任务；本服务经 startForegroundService 拉起，
                    // 未 startForeground 前返回会触发 5 秒契约异常，先补一次前台通知
                    android.widget.Toast.makeText(
                        this, R.string.download_already_running, android.widget.Toast.LENGTH_SHORT
                    ).show()
                    startForegroundCompat(buildProgressNotification(currentTotal, paused = false, preparing = true))
                    return START_NOT_STICKY
                }
                failed = false
                running = true
                cancelled = false
                paused = false
                getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID_DONE)
                startForegroundCompat(buildProgressNotification(total = -1L, paused = false, preparing = true))
                scope.launch { runDownload(retryUrl, retryName) }
            }
            ACTION_DELETE -> {
                // 删除半成品并结束服务
                abortTarget()
                getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID_DONE)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DELETE_DONE -> {
                // 「下载完成」通知上的删除：删掉成品文件并收起通知。
                // 此时下载早已结束、服务也已 stopSelf，这里是一个按需重建的短生命周期实例，
                // 不发起前台服务、处理完立即退出。
                intent.getStringExtra(EXTRA_TARGET_URI)?.let { deleteCompletedFile(it) }
                getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID_DONE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DOWNLOAD -> {
                val newUrl = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val name = intent.getStringExtra(EXTRA_NAME) ?: inferName(newUrl)
                if (running) {
                    // 同一时间只允许一个任务。⚠️ 本服务由 startForegroundService 拉起
                    // （见 DownloadService.start），此分支若不 startForeground 直接返回，
                    // Android 12+ 会因「5 秒内未进入前台」抛 ForegroundServiceDidNotStartInTimeException
                    // 杀进程 —— 表现为连续点两次下载即崩（审查 P0#2）。
                    android.widget.Toast.makeText(
                        this, R.string.download_already_running, android.widget.Toast.LENGTH_SHORT
                    ).show()
                    startForegroundCompat(
                        buildProgressNotification(currentTotal, paused = false, preparing = true)
                    )
                    return START_NOT_STICKY
                }
                // 清理上一次失败/残留的半成品后重新开始（避免遗留文件）；
                // 上次已成功（completedUri 非空）时 abortTarget 只清引用、不删成品（审查 P0#3）
                abortTarget()
                failed = false
                running = true
                cancelled = false
                paused = false
                downloaded = 0L
                url = newUrl
                displayName = name
                getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID_DONE)
                startForegroundCompat(buildProgressNotification(total = -1L, paused = false, preparing = true))
                scope.launch { runDownload(newUrl, name) }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        running = false
        super.onDestroy()
    }

    // ------------------------------------------------------------ 下载主循环

    private suspend fun runDownload(urlStr: String, name: String) {
        val notificationManager = getSystemService(NotificationManager::class.java)
        try {
            // 循环处理暂停/续传：每次进入 attempt() 从 downloaded 断点继续
            while (true) {
                if (cancelled) throw CancelledException()
                if (paused) {
                    // 非阻塞挂起：暂停期间释放 IO 线程，而不是 Thread.sleep 霸占线程池（审查 P1#6）
                    delay(PAUSE_POLL_MS)
                    continue
                }
                val done = attempt(urlStr, name)
                if (done) {
                    // 完成通知可点击打开
                    val target = completedUri ?: break
                    notificationManager.notify(
                        NOTIFY_ID_DONE,
                        buildDoneNotification(name, target)
                    )
                    break
                }
            }
        } catch (e: CancelledException) {
            abortTarget()
            // 前台服务通知由 finally 里的 stopForeground(REMOVE) 统一移除，避免直接 cancel 前台通知触发异常
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程被取消（onDestroy 的 scope.cancel）：必须原样上抛，
            // 否则会被下面的失败分支误判为下载失败，还在 onDestroy 期间 startForeground
            throw e
        } catch (e: Exception) {
            // 失败：保留断点（不删半成品），挂出带「重试 / 删除」的失败通知，
            // 并以该通知作为前台通知，保证服务在用户点击前不被回收。
            failed = true
            notificationManager.cancel(NOTIFY_ID_PROGRESS)
            val failedNotify = buildFailedNotification(
                getString(R.string.download_failed_reason, e.message ?: "?")
            )
            ServiceCompat.startForeground(
                this, NOTIFY_ID_DONE, failedNotify,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else 0
            )
            return
        } finally {
            running = false
            // 失败态保持前台、不自杀；其余情况（完成 / 取消）正常收尾
            if (!failed) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /**
     * 单次 HTTP 下载尝试（支持断点续传）。
     * @return true = 下载完成；false = 中途暂停（外层循环等待续传）
     */
    private fun attempt(urlStr: String, name: String): Boolean {
        var conn: HttpURLConnection? = null
        try {
            // P0#2 续传前置校验：进程被杀重建 / ACTION_RETRY 后，targetStoreUri、currentTargetUri
            // 等实例状态会丢失为 null。此时若仍带 Range 续传，openMediaStoreTarget 里
            // targetStoreUri!! 会直接 NPE。检测到「想续传但目标句柄已丢失」时回退为全新下载。
            if (downloaded > 0L && !canResumeCurrentTarget()) {
                downloaded = 0L
                currentTotal = -1L
            }
            var current = urlStr
            // 手动跟随重定向（跨 http/https 时 HttpURLConnection 不会自动跟）。
            // 用显式 while + break/continue：repeat { return@repeat } 只是结束当次迭代，
            // 不会跳出循环，会导致 200 响应也被重复请求 MAX_REDIRECTS 次。
            var response = 0
            var redirects = 0
            while (redirects < MAX_REDIRECTS) {
                redirects++
                conn = URL(current).openConnection() as HttpURLConnection
                conn!!.connectTimeout = CONNECT_TIMEOUT_MS
                conn!!.readTimeout = READ_TIMEOUT_MS
                conn!!.instanceFollowRedirects = false
                conn!!.setRequestProperty("User-Agent", USER_AGENT)
                if (downloaded > 0L) {
                    conn!!.setRequestProperty("Range", "bytes=$downloaded-")
                }
                response = conn!!.responseCode
                if (response in 300..399) {
                    val location = conn!!.getHeaderField("Location")
                        ?: throw IOException("redirect without Location")
                    current = URL(URL(current), location).toString()
                    conn!!.disconnect()
                    conn = null
                    continue
                } else {
                    break
                }
            }
            if (conn == null) throw IOException("too many redirects")

            if (response !in 200..299) throw IOException("HTTP $response")

            val resuming = response == 206
            if (!resuming) downloaded = 0L
            val total = conn!!.contentLengthLong.let { if (it > 0) it + downloaded else -1L }
            currentTotal = total

            openTarget(name, resuming)?.let { out ->
                conn!!.inputStream.use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var lastNotify = 0L
                    while (true) {
                        if (cancelled) throw CancelledException()
                        if (paused) {
                            out.flush()
                            out.close()
                            updatePausedNotification()
                            return false
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastNotify >= NOTIFY_INTERVAL_MS) {
                            lastNotify = now
                            notifyProgress(total)
                        }
                    }
                    out.flush()
                    out.close()
                }
                finishTarget()
                completedUri = currentTargetUri
                return true
            } ?: throw IOException("cannot create target")
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------ 存储目标

    /** 打开写入流。返回 null 表示无法创建目标文件。 */
    private fun openTarget(name: String, append: Boolean): java.io.OutputStream? {
        val treeUri = Prefs.getDownloadDirUri(this)
        return if (treeUri.isNotEmpty()) {
            openSafTarget(treeUri, name, append)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openMediaStoreTarget(name, append)
        } else {
            openLegacyTarget(name, append)
        }
    }

    /** 自定义目录：SAF tree URI + DocumentFile */
    private fun openSafTarget(treeUriStr: String, name: String, append: Boolean): java.io.OutputStream? {
        val treeUri = Uri.parse(treeUriStr)
        val dir = DocumentFile.fromTreeUri(this, treeUri) ?: return null
        // 本次下载已持有 SAF 目标（续传 / 服务器忽略 Range 返回 200 / 失败重试）：
        // 继续写同一文件——非续传以 "w" 截断重写，不新建一份把旧半成品丢成孤儿文件。
        val own = currentTargetUri
            ?.let { DocumentFile.fromSingleUri(this, it) }
            ?.takeIf { it.exists() }
        val file = when {
            own != null -> own
            // 全新下载命中用户已有的同名文件：自动追加 (1) 后缀，与 legacy 路径一致，
            // 不再静默截断覆盖旧文件（审查 P1-6）
            !append && dir.findFile(name) != null -> {
                var i = 1
                var candidate = uniqueSuffix(name, i)
                while (dir.findFile(candidate) != null) candidate = uniqueSuffix(name, ++i)
                dir.createFile(guessMime(candidate), candidate) ?: return null
            }
            else -> dir.findFile(name) ?: dir.createFile(guessMime(name), name) ?: return null
        }
        currentTargetUri = file.uri
        return contentResolver.openOutputStream(file.uri, if (append) "wa" else "w")
    }

    /**
     * 断点续传前置校验：当前存储模式下，续写目标句柄是否仍然有效。
     * 进程重建后这些实例变量会归零，失效时 [attempt] 会回退为全新下载，避免 NPE（审查 P0#2）。
     */
    private fun canResumeCurrentTarget(): Boolean = when {
        Prefs.getDownloadDirUri(this).isNotEmpty() -> currentTargetUri != null
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> targetStoreUri != null
        else -> legacyTargetFile?.exists() == true
    }

    /** 默认：MediaStore Downloads（Android 10+，无需存储权限） */
    private fun openMediaStoreTarget(name: String, append: Boolean): java.io.OutputStream? {
        // append=true 但 targetStoreUri 为空（进程重建 / retry）时，退化为新建文件，
        // 杜绝 targetStoreUri!! 空指针（审查 P0#2）
        if (!append || targetStoreUri == null) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, guessMime(name))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            targetStoreUri = contentResolver.insert(collection, values) ?: return null
        }
        currentTargetUri = targetStoreUri
        return contentResolver.openOutputStream(targetStoreUri ?: return null, "wa")
    }

    /** Android 9- 兼容：公共 Download 目录（需 WRITE_EXTERNAL_STORAGE，maxSdk=28 已声明） */
    private fun openLegacyTarget(name: String, append: Boolean): java.io.OutputStream? {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        var file = java.io.File(dir, name)
        if (!append) {
            var i = 1
            while (file.exists()) {
                file = java.io.File(dir, uniqueSuffix(name, i++))
            }
        }
        legacyTargetFile = file
        currentTargetUri = Uri.fromFile(file)
        return java.io.FileOutputStream(file, append)
    }

    /** 完成后把 MediaStore 的 IS_PENDING 置 0（对外可见） */
    private fun finishTarget() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && targetStoreUri != null) {
            val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            contentResolver.update(targetStoreUri!!, values, null, null)
        }
    }

    /** 取消 / 失败时清理半成品。上次已成功（completedUri 非空）时只清引用、**不删成品**（审查 P0#3）。 */
    private fun abortTarget() {
        if (completedUri == null) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && targetStoreUri != null) {
                    contentResolver.delete(targetStoreUri!!, null, null)
                }
                legacyTargetFile?.delete()
                // 自定义目录（SAF）目标：currentTargetUri 指向 SAF 文档，需单独清理，否则半成品残留
                if (currentTargetUri != null && currentTargetUri != targetStoreUri) {
                    runCatching { contentResolver.delete(currentTargetUri!!, null, null) }
                }
            }
        }
        targetStoreUri = null
        legacyTargetFile = null
        currentTargetUri = null
        completedUri = null
    }

    private fun uniqueSuffix(name: String, i: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            "${name.substring(0, dot)} ($i)${name.substring(dot)}"
        } else {
            "$name ($i)"
        }
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MIME_MAP[ext] ?: "application/octet-stream"
    }

    private fun inferName(url: String): String {
        val path = Uri.parse(url).lastPathSegment.orEmpty()
        return path.substringBefore('?').ifEmpty { "download_${System.currentTimeMillis()}" }
    }

    // ------------------------------------------------------------ 通知

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROGRESS,
                getString(R.string.notification_channel_download_progress),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.notification_channel_download_progress_desc) }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DONE,
                getString(R.string.notification_channel_download_done),
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = getString(R.string.notification_channel_download_done_desc) }
        )
    }

    private fun actionIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this, action.hashCode(),
            Intent(this, DownloadService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun contentBuilder(): NotificationCompat.Builder =
        NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // 立即展示（而非系统默认的 ~10s 延迟），否则进度通知会「迟迟不出现」
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

    /**
     * 构建下载进度通知。
     * - Android 15+（API 35，Live Updates）：使用 [Notification.ProgressStyle] 实时进度样式，
     *   在通知、锁屏与状态栏区域显示连续更新的进度条；
     * - 旧版本：沿用 NotificationCompat 的 setProgress。
     * total<0 表示未知总大小（不定进度）；preparing=true 为「正在准备下载」准备态。
     */
    private fun buildProgressNotification(total: Long, paused: Boolean, preparing: Boolean = false): Notification {
        val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else -1
        val title = when {
            preparing -> getString(R.string.notification_download_preparing)
            paused && pct >= 0 -> getString(R.string.notification_download_paused, pct)
            paused -> getString(R.string.notification_download_paused_unknown)
            pct >= 0 -> getString(R.string.notification_download_progress, pct)
            else -> getString(R.string.notification_download_indeterminate)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            buildLiveUpdates(total, paused, title)
        } else {
            buildLegacyProgress(title, total, paused, pct)
        }
    }

    /** Android 15+ Live Updates 样式（Notification.ProgressStyle） */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun buildLiveUpdates(total: Long, paused: Boolean, title: String): Notification {
        val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else -1
        // 进度条本身已能表达进度，不再叠加 tracker 图标（否则下载图标会盖在进度位置，观感异常）
        val style = Notification.ProgressStyle()
        if (pct >= 0) {
            // ProgressStyle 以 0~100 为进度刻度，直接喂百分比即可实现实时进度条
            style.setProgress(pct)
        } else {
            style.setProgressIndeterminate(true)
        }
        val builder = Notification.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            // 立即展示，避免 Live Updates 被系统延迟约 10s 才出现
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setStyle(style)

        // —— 关键：请求被提升为「实时更新（Live Update）」——
        // 仅设 ProgressStyle + ongoing 还不够，系统只把它当普通常驻通知：
        // 不进状态栏胶囊、不上锁屏置顶，也就不会出现在小米 HyperOS 的「超级岛」上。
        // 官方硬性条件（developer.android.com/.../live-update）：
        //   ① manifest 声明 POST_PROMOTED_NOTIFICATIONS（normal 权限）
        //   ② 调用 setRequestPromotedOngoing(true) 显式请求提升
        // 本方法在 Android 16 QPR1 才落地，compileSdk 36 的 android.jar 未必收录，
        // 故用反射：编译期不报错、旧设备自动跳过（优雅退化为普通常驻通知）。
        val shortText = when {
            paused && pct >= 0 -> getString(R.string.notification_live_short_paused, pct)
            paused -> getString(R.string.notification_live_short_paused_unknown)
            pct >= 0 -> "$pct%"
            else -> getString(R.string.notification_live_short_preparing)
        }
        builder.requestLiveUpdate(shortText)

        if (paused) {
            builder.addAction(
                0, getString(R.string.notification_action_resume), actionIntent(ACTION_RESUME)
            )
        } else {
            builder.addAction(
                0, getString(R.string.menu_pause), actionIntent(ACTION_PAUSE)
            )
        }
        builder.addAction(0, getString(R.string.menu_delete), actionIntent(ACTION_CANCEL))
        return builder.build()
    }

    /**
     * 显式请求把通知提升为实时更新（Live Update）。
     *
     * 这里是「上不了岛」的关键修复点。核对 androidx.core 1.19.1 字节码后确认：
     * - NotificationCompat.Builder#setRequestPromotedOngoing 的实现就是往 extras 里
     *   写 `android.requestPromotedOngoing = true`，平台层并无同名方法；
     * - NotificationCompat.Builder#setShortCriticalText 在 API 36+ 依赖平台方法
     *   Notification.Builder.setShortCriticalText。
     * 我们的工程用官方 material 队列（core 1.13.1 没有 compat 的 Live Updates 封装），
     * 所以直接按 compat 的做法操作：写 extra + 反射调平台短文本方法。
     */
    private fun Notification.Builder.requestLiveUpdate(shortText: String): Notification.Builder {
        // ① 请求提升（等价于 setRequestPromotedOngoing(true)）
        runCatching {
            addExtras(android.os.Bundle().apply {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            })
        }
        // ② 平台若确实提供同名方法，再调一次作双保险（Android 16+ 才有，旧设备忽略）
        runCatching {
            Notification.Builder::class.java
                .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                .invoke(this, true)
        }
        // ③ 状态栏胶囊 / 超级岛上那行短文本
        runCatching {
            Notification.Builder::class.java
                .getMethod("setShortCriticalText", String::class.java)
                .invoke(this, shortText)
        }
        return this
    }

    /** 旧版本兼容：NotificationCompat.setProgress */
    private fun buildLegacyProgress(title: String, total: Long, paused: Boolean, pct: Int): Notification {
        val builder = contentBuilder().setContentTitle(title)
        if (total > 0) builder.setProgress(100, pct, false) else builder.setProgress(0, 0, true)
        if (paused) {
            builder.addAction(0, getString(R.string.notification_action_resume), actionIntent(ACTION_RESUME))
        } else {
            builder.addAction(0, getString(R.string.menu_pause), actionIntent(ACTION_PAUSE))
        }
        builder.addAction(0, getString(R.string.menu_delete), actionIntent(ACTION_CANCEL))
        return builder.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        ServiceCompat.startForeground(
            this, NOTIFY_ID_PROGRESS, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else 0
        )
    }

    /**
     * 刷新进度通知。
     * ⚠️ 必须走 startForeground（而非 NotificationManager.notify）来更新：
     * Live Updates（API 35+）的进度卡片只在「前台服务通知」这一身份下才会实时刷新，
     * 单纯 notify() 同 id 不会更新 Live Updates 卡片，表现为「进度卡住、实际已下载更多」。
     */
    private fun notifyProgress(total: Long) {
        startForegroundCompat(buildProgressNotification(total, paused = false))
    }

    private fun updatePausedNotification() {
        startForegroundCompat(buildProgressNotification(currentTotal, paused = true))
    }

    /** 完成通知：点击直接打开文件（安装包经 ApkInstallActivity 中转，处理未知来源授权） */
    private fun buildDoneNotification(name: String, target: Uri): Notification {
        val mime = guessMime(name)
        val open = PendingIntent.getActivity(
            this, target.hashCode(),
            Intent(this, com.elleng.openwithotherbrowser.ui.ApkInstallActivity::class.java).apply {
                putExtra(com.elleng.openwithotherbrowser.ui.ApkInstallActivity.EXTRA_URI, target)
                putExtra(com.elleng.openwithotherbrowser.ui.ApkInstallActivity.EXTRA_MIME, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 「删除」按钮：删掉已下载的文件并收起通知（服务此时已停止，会按需重建一个短生命周期实例）
        val delete = PendingIntent.getService(
            this, DELETE_DONE_REQUEST,
            Intent(this, DownloadService::class.java).apply {
                setAction(ACTION_DELETE_DONE)
                putExtra(EXTRA_TARGET_URI, target.toString())
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.notification_download_complete))
            .setContentText(name)
            .setContentIntent(open)
            // 保留通知：授权引导 / 重试安装时仍需它存在，不自动消失
            .setAutoCancel(false)
            .addAction(0, getString(R.string.download_action_open), open)
            .addAction(0, getString(R.string.menu_delete), delete)
            .build()
    }

    /** 删除已下载的文件：MediaStore / SAF 用 contentResolver，旧版 file:// 直接删 */
    private fun deleteCompletedFile(rawUri: String) {
        val uri = Uri.parse(rawUri)
        runCatching {
            if (uri.scheme == "file") {
                uri.path?.let { java.io.File(it).delete() }
            } else {
                contentResolver.delete(uri, null, null)
            }
        }
    }

    private fun buildFailedNotification(text: String): Notification {
        val retry = PendingIntent.getService(
            this, ACTION_RETRY.hashCode(),
            Intent(this, DownloadService::class.java).setAction(ACTION_RETRY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val delete = PendingIntent.getService(
            this, ACTION_DELETE.hashCode(),
            Intent(this, DownloadService::class.java).setAction(ACTION_DELETE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(getString(R.string.notification_download_failed, ""))
            .setContentText(text)
            .setAutoCancel(true)
            .addAction(0, getString(R.string.notification_action_retry), retry)
            .addAction(0, getString(R.string.menu_delete), delete)
            .build()
    }

    // ------------------------------------------------------------ 状态

    private class CancelledException : IOException("cancelled")

    companion object {
        const val ACTION_DOWNLOAD = "com.elleng.openwithotherbrowser.action.DOWNLOAD"
        const val ACTION_PAUSE = "com.elleng.openwithotherbrowser.action.PAUSE"
        const val ACTION_RESUME = "com.elleng.openwithotherbrowser.action.RESUME"
        const val ACTION_CANCEL = "com.elleng.openwithotherbrowser.action.CANCEL"
        const val ACTION_RETRY = "com.elleng.openwithotherbrowser.action.RETRY"
        const val ACTION_DELETE = "com.elleng.openwithotherbrowser.action.DELETE"

        /** 完成通知上的「删除」：删除成品文件（区别于 [ACTION_DELETE] 删半成品） */
        const val ACTION_DELETE_DONE = "com.elleng.openwithotherbrowser.action.DELETE_DONE"
        const val EXTRA_TARGET_URI = "target_uri"
        private const val DELETE_DONE_REQUEST = 4001

        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"

        private const val CHANNEL_PROGRESS = "download_progress"
        private const val CHANNEL_DONE = "download_done"
        private const val NOTIFY_ID_PROGRESS = 3001
        private const val NOTIFY_ID_DONE = 3002
        private const val MAX_REDIRECTS = 5
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_SIZE = 64 * 1024
        private const val NOTIFY_INTERVAL_MS = 500L
        private const val PAUSE_POLL_MS = 200L
        private const val USER_AGENT = "OpenWith/1.0"

        /** MIME 映射表：静态不可变常量，避免每次 guessMime 都分配 mapOf（审查 P2#5） */
        private val MIME_MAP: Map<String, String> = mapOf(
            "apk" to "application/vnd.android.package-archive",
            "pdf" to "application/pdf", "zip" to "application/zip",
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png",
            "gif" to "image/gif", "webp" to "image/webp",
            "mp3" to "audio/mpeg", "mp4" to "video/mp4", "txt" to "text/plain",
            "html" to "text/html", "json" to "application/json"
        )

        /** 系统用来判定「是否请求提升为实时更新」的 extra key（与 androidx.core 一致） */
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

        @Volatile private var running = false

        fun isRunning(): Boolean = running

        /** 便捷启动（在 ACTION_DOWNLOAD 分支里统一处理 running 判断）；name 为 null 时按 URL 推断 */
        fun start(context: Context, url: String, name: String?) {
            val intent = Intent(context, DownloadService::class.java)
                .setAction(ACTION_DOWNLOAD)
                .putExtra(EXTRA_URL, url)
            name?.let { intent.putExtra(EXTRA_NAME, it) }
            context.startForegroundService(intent)
        }
    }

    // 下载过程中的目标文件状态（实例级；主线程写 / IO 协程读，@Volatile 保证可见性）
    @Volatile private var targetStoreUri: Uri? = null
    @Volatile private var legacyTargetFile: java.io.File? = null
    @Volatile private var currentTargetUri: Uri? = null
    @Volatile private var completedUri: Uri? = null
}
