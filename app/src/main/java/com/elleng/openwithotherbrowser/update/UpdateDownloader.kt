package com.elleng.openwithotherbrowser.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 更新 APK 的下载与安装（移植自 adbSwitch）。
 *
 * 下载：点「立刻更新」时才测速选源 + 真实失败才切源 + 强制 SHA-256 + 200MB 上限 + 进程级互斥。
 * 安装：FileProvider + ACTION_INSTALL_PACKAGE；缺「安装未知应用」授权时跳系统设置页并返回 false，
 * 由 [UpdateDialog] 记录等待态，宿主 onResume 时复用已校验的 APK 续装。
 *
 * 不用 DownloadManager：需要边下边显示进度、失败时清掉半截文件。
 * 写入 getExternalFilesDir：应用专属目录，无需存储权限，且与 res/xml/file_paths.xml 严格对应。
 * 不做断点续传：SHA-256 是强制的，续传时前段数据未参与摘要，哈希必然对不上。
 */
object UpdateDownloader {
    private const val TAG = "UpdateDownloader"
    private const val FILE_NAME = "update.apk"
    private const val TIMEOUT = 15_000
    /** 进度回调节流：200ms 一次，避免每个网络包都往主线程 post。 */
    private const val PROGRESS_INTERVAL_MS = 200L
    /** 体积上限：远超正常 APK 说明响应异常（错误页/被劫持），及时止损。 */
    private const val MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024
    /** 测速取样字节数与单源时限。 */
    private const val PROBE_BYTES = 256 * 1024
    private const val PROBE_DEADLINE_MS = 4_000L
    /** 上次成功源的吞吐达到最快源的该比例时继续沿用，减少来回跳源。 */
    private const val PREFERRED_HOST_RATIO = 0.75

    private const val PREFS = "update_prefs"
    private const val KEY_BEST_HOST = "best_download_host"

    /** 进程级互斥：同一时刻只允许一个下载，防止并发写同一个 .part 互相损坏。 */
    private val DOWNLOADING = AtomicBoolean(false)

    /** 当前下载/测速连接；弹窗关闭时主动 disconnect，尽快打断阻塞 IO（审查 P3-15）。 */
    private val ACTIVE_CONNECTIONS = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    fun cancelActiveDownload() {
        ACTIVE_CONNECTIONS.forEach { connection ->
            runCatching { connection.disconnect() }
        }
        ACTIVE_CONNECTIONS.clear()
    }

    data class Progress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val sourceIndex: Int,
        val sourceCount: Int
    ) {
        /** 总长未知时给 0f，由调用方用不确定样式进度条。 */
        val fraction: Float
            get() = if (totalBytes <= 0) 0f
            else (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceAtMost(1f)
    }

    private class Candidate(val url: String) {
        val host: String = hostOf(url)
        /**
         * 是否跳过测速。Gitee 附件忽略 Range（实测：请求 bytes=0-262143 仍返回 200 + 整包），
         * 让它参与测速等于每次白拉一个完整 APK，比省下的流量还多。这类源不测速，
         * 按加入顺序垫底，仅当前面的源全部失败时才轮到它。
         */
        val noProbe: Boolean = host == "gitee.com" || host.endsWith(".gitee.com")
        var speed: Long = 0L
        var probed: Boolean = false
    }

    /** 下载目录：优先应用专属外部 Download 目录，未挂载时退回内部缓存。 */
    fun targetDir(context: Context): File =
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.cacheDir, "download")

    fun downloadedFile(context: Context): File = File(targetDir(context), FILE_NAME)

    /**
     * 冷启动空闲时调用：只清理「已经生效」的更新包。
     *
     * 判据是 APK 自身版本号而不是安装回调：自更新提交时系统会杀掉本进程，
     * 进程内没有任何回调可依赖；下次冷启动运行的是新版本，此时磁盘上的 APK
     * 版本号 ≤ 当前版本，说明更新已装上（或已过期），可以安全删除。
     * 若 APK 版本号仍高于当前版本（用户取消安装 / 还在等安装授权），保留不动。
     *
     * 只应在冷启动、没有下载在进行时调用；.part 是半截文件，可直接删除。
     */
    fun cleanupStale(context: Context) {
        val dir = targetDir(context)
        deleteQuietly(File(dir, "$FILE_NAME.part"))
        val apk = downloadedFile(context)
        if (!looksValid(apk)) {
            deleteQuietly(apk)
            return
        }
        val archiveInfo = context.packageManager.getPackageArchiveInfo(apk.path, 0)
        if (archiveInfo == null) {
            // 损坏 / 截断的 APK 没有任何复用价值
            deleteQuietly(apk)
            return
        }
        val currentVersion = context.packageManager
            .getPackageInfo(context.packageName, 0).longVersionCode
        if (archiveInfo.longVersionCode <= currentVersion) {
            deleteQuietly(apk)
        }
    }

    /** 用户主动放弃本次更新时立即删除；与 [cleanupStale] 共用同一套删除逻辑。 */
    fun discardDownload(context: Context) {
        deleteQuietly(File(targetDir(context), "$FILE_NAME.part"))
        deleteQuietly(downloadedFile(context))
    }

    /**
     * 下载 APK（挂起，内部切 Dispatchers.IO）。
     *
     * @param expectedSha256 必填；缺失时直接拒绝下载——没有完整性依据的包绝不落盘、绝不安装。
     */
    suspend fun download(
        context: Context,
        urls: List<String>,
        expectedSha256: String,
        isCancelled: () -> Boolean = { false },
        listener: ((Progress) -> Unit)? = null
    ): File = withContext(Dispatchers.IO) {
        val clean = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) throw IllegalStateException("没有可用的下载直链")
        if (expectedSha256.isBlank()) throw IllegalStateException("缺少 SHA-256，拒绝下载")
        ensureActive(isCancelled)
        if (!DOWNLOADING.compareAndSet(false, true)) {
            throw IllegalStateException("已有下载进行中")
        }
        try {
            downloadLocked(context, clean, expectedSha256, isCancelled, listener)
        } finally {
            DOWNLOADING.set(false)
        }
    }

    private fun downloadLocked(
        context: Context,
        urls: List<String>,
        expectedSha256: String,
        isCancelled: () -> Boolean,
        listener: ((Progress) -> Unit)?
    ): File {
        val dir = targetDir(context)
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("无法创建下载目录: $dir")

        val candidates = rankSources(context, urls, isCancelled)
        var last: Exception? = null
        candidates.forEachIndexed { index, candidate ->
            ensureActive(isCancelled)
            try {
                val file = downloadFrom(
                    context, candidate, expectedSha256, isCancelled, listener,
                    index + 1, candidates.size
                )
                rememberBestHost(context, candidate.host)
                return file
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "源 ${index + 1}/${candidates.size} 失败（${candidate.host}）: ${e.message}")
            }
        }
        throw last ?: IllegalStateException("下载失败")
    }

    // —— 选源 ——

    /**
     * 按实测吞吐排序候选源。只有一条时不测速；测速全部失败时保持原顺序
     * （有些源对 Range 请求不友好，测速失败不等于下载必然失败）。
     * Gitee 镜像不支持 Range，不参与测速，恒排在主源之后作为最后退路。
     */
    private fun rankSources(
        context: Context,
        urls: List<String>,
        isCancelled: () -> Boolean
    ): List<Candidate> {
        val list = urls.map(::Candidate).toMutableList()
        if (list.size == 1) return list
        val preferred = preferredHost(context)

        val pool = Executors.newFixedThreadPool(minOf(list.size, 3))
        try {
            // Gitee 等不支持 Range 的源跳过测速，留待垫底，避免为测速白拉整包
            val futures = list.filter { !it.noProbe }.map { c -> pool.submit { probe(c, isCancelled) } }
            futures.forEach { future ->
                ensureActive(isCancelled)
                try {
                    future.get(PROBE_DEADLINE_MS + 3000L, TimeUnit.MILLISECONDS)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.w(TAG, "测速任务未按时完成", t)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        ensureActive(isCancelled)

        // 稳定排序：探测成功且更快的在前，探测失败的垫底
        val ranked = list.sortedWith(
            compareByDescending<Candidate> { it.probed }.thenByDescending { it.speed }
        ).toMutableList()

        if (preferred != null && ranked.isNotEmpty()) {
            val fastest = ranked[0]
            for (i in 1 until ranked.size) {
                val c = ranked[i]
                if (c.probed && c.host == preferred && c.speed >= fastest.speed * PREFERRED_HOST_RATIO) {
                    ranked.removeAt(i)
                    ranked.add(0, c)
                    break
                }
            }
        }
        Log.i(TAG, "选源结果: " + ranked.joinToString { "${it.host}=${it.speed / 1024}KB/s" })
        return ranked
    }

    /** Range 请求拉一小段实测吞吐；失败只置 probed=false，不抛异常。 */
    private fun probe(c: Candidate, isCancelled: () -> Boolean) {
        var conn: HttpURLConnection? = null
        val start = System.currentTimeMillis()
        var read = 0L
        try {
            ensureActive(isCancelled)
            conn = open(c.url)
            conn.readTimeout = PROBE_DEADLINE_MS.toInt()
            conn.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
            val code = conn.responseCode
            // 206=支持 Range；200=服务器忽略 Range 返回整包，读够取样量就断开
            if (code != HttpURLConnection.HTTP_OK && code != 206) {
                throw IllegalStateException("HTTP $code")
            }
            val buf = ByteArray(8192)
            val deadline = start + PROBE_DEADLINE_MS
            conn.inputStream.use { input ->
                while (read < PROBE_BYTES) {
                    ensureActive(isCancelled)
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) break
                    conn.readTimeout = minOf(TIMEOUT.toLong(), maxOf(300L, left)).toInt()
                    val want = minOf(buf.size, (PROBE_BYTES - read).toInt())
                    val n = input.read(buf, 0, want)
                    if (n <= 0) break
                    read += n
                }
            }
            c.speed = read * 1000L / maxOf(1L, System.currentTimeMillis() - start)
            c.probed = read > 0
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "测速失败（${c.host}）: ${t.message}")
        } finally {
            closeConnection(conn)
        }
    }

    // —— 单源下载 ——

    private fun downloadFrom(
        context: Context,
        candidate: Candidate,
        expectedSha256: String,
        isCancelled: () -> Boolean,
        listener: ((Progress) -> Unit)?,
        index: Int,
        count: Int
    ): File {
        val dir = targetDir(context)
        val part = File(dir, "$FILE_NAME.part")
        val dest = downloadedFile(context)
        // 不做续传：残留半截文件一律丢弃重下（截断写入即使 delete 失败也能丢弃旧内容）
        if (part.exists() && !part.delete()) Log.w(TAG, "删除残留 .part 失败（改用截断写入）: $part")

        ensureActive(isCancelled)
        val conn = open(candidate.url)
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IllegalStateException("HTTP $code")
            val total = conn.contentLengthLong
            if (total > MAX_DOWNLOAD_BYTES) {
                throw IllegalStateException("响应体积异常: $total 字节")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReport = 0L
            var lastBytes = 0L
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(part).use { output ->
                        val buf = ByteArray(8192)
                        while (true) {
                            ensureActive(isCancelled)
                            val n = input.read(buf)
                            if (n <= 0) break
                            downloaded += n
                            if (downloaded > MAX_DOWNLOAD_BYTES) {
                                throw IllegalStateException("下载体积超过上限 $MAX_DOWNLOAD_BYTES 字节")
                            }
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            val now = System.currentTimeMillis()
                            if (listener != null && now - lastReport >= PROGRESS_INTERVAL_MS) {
                                val speed = if (now > lastReport) {
                                    (downloaded - lastBytes) * 1000 / (now - lastReport)
                                } else 0L
                                listener(Progress(downloaded, total, speed, index, count))
                                lastReport = now
                                lastBytes = downloaded
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                deleteQuietly(part)
                throw t
            }
            if (downloaded <= 0L) throw IllegalStateException("下载内容为空")

            val actual = sha256Hex(digest)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                // 源被污染或下载损坏，绝不安装
                deleteQuietly(part)
                deleteQuietly(dest)
                throw IllegalStateException(
                    "APK SHA-256 校验失败：期望 $expectedSha256，实际 $actual"
                )
            }
            deleteQuietly(dest) // 先删旧的，否则 rename 可能失败
            ensureActive(isCancelled)
            if (!part.renameTo(dest)) throw IllegalStateException("下载完成但重命名失败: $part")
            listener?.invoke(Progress(downloaded, downloaded, 0L, index, count))
            return dest
        } catch (t: Throwable) {
            // 失败时清掉半截文件，避免残留
            deleteQuietly(part)
            if (t is Exception) throw t
            throw IllegalStateException(t.message ?: t.toString())
        } finally {
            closeConnection(conn)
        }
    }

    private fun ensureActive(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("下载已取消")
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT
        conn.readTimeout = TIMEOUT
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "OpenWithOtherBrowser-Update")
        ACTIVE_CONNECTIONS.add(conn)
        return conn
    }

    private fun closeConnection(conn: HttpURLConnection?) {
        if (conn == null) return
        ACTIVE_CONNECTIONS.remove(conn)
        runCatching { conn.disconnect() }
    }

    // —— 上次最优主机 ——

    private fun preferredHost(context: Context): String? = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_BEST_HOST, null)
    } catch (t: Throwable) {
        null
    }

    private fun rememberBestHost(context: Context, host: String) {
        if (host.isEmpty()) return
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_BEST_HOST, host).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "记录最优主机失败", t)
        }
    }

    private fun hostOf(url: String): String = try {
        URL(url).host?.lowercase(Locale.ROOT).orEmpty()
    } catch (t: Throwable) {
        ""
    }

    // —— 安装 ——

    /**
     * 拉起系统安装器。
     *
     * @return true 已拉起；false 表示缺少「安装未知应用」授权（已跳系统设置页，需授权后重试）。
     */
    fun install(context: Context, file: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            Log.w(TAG, "缺少安装未知应用授权，跳转设置页")
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "跳转安装授权页失败", t)
            }
            return false
        }
        return try {
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            context.startActivity(
                Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "拉起安装失败", t)
            false
        }
    }

    fun looksValid(file: File?): Boolean = try {
        file != null && file.isFile && file.length() > 0L
    } catch (t: Throwable) {
        false
    }

    /**
     * 校验已下载文件的整体 SHA-256。用于「复用上次已下载但没装上的 APK」前的确认，
     * 防止把陈旧/损坏的旧包装出去；期望值为 null 时返回 false（宁可不复用）。
     */
    fun sha256Matches(file: File?, expectedSha256: String?): Boolean {
        if (file == null || !file.isFile || expectedSha256 == null) return false
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            sha256Hex(digest).equals(expectedSha256, ignoreCase = true)
        } catch (t: Throwable) {
            Log.w(TAG, "SHA-256 校验异常: $file", t)
            false
        }
    }

    private fun sha256Hex(digest: MessageDigest): String = buildString(64) {
        for (b in digest.digest()) append("%02x".format(b))
    }

    private fun deleteQuietly(file: File?) {
        if (file != null && file.exists() && !file.delete()) Log.w(TAG, "删除失败: $file")
    }
}
