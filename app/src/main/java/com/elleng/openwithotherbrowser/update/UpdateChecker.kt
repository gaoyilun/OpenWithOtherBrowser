package com.elleng.openwithotherbrowser.update

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 在线检查：GitHub（主）+ 蒲公英（备）双通道并行检测，再按版本合并。
 *
 * 移植自 adbSwitch 的同名实现，改为 Kotlin 协程：两个通道并行请求，避免串行时
 * 一个通道超时把整体拖到 10 秒以上；同版本时元数据互补、两条直链一起交给下载器测速。
 * 两边都失败时抛异常，调用方不写节流，下次启动重试（弱网用户不该被节流 3 天）。
 *
 * 当前 [UpdateConfig.ENABLED] = false，[isActive] 恒为 false，不会发出任何请求。
 */
object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val PREFS = "update_prefs"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_LATEST_CODE = "latest_version_code"
    private const val KEY_LATEST_NAME = "latest_version_name"
    private const val KEY_TOASTED_CODE = "toasted_version_code"

    private const val CONNECT_TIMEOUT = 5000
    private const val READ_TIMEOUT = 8000
    /** 单通道检查上限；正常请求几秒内返回。 */
    private const val CHANNEL_TIMEOUT_MS = 20_000L
    /** 更新元数据响应上限，防止异常响应撑爆内存。 */
    private const val MAX_JSON_CHARS = 256 * 1024

    /** 是否已具备检查条件：总开关打开且至少一条通道配置就绪。 */
    fun isActive(): Boolean =
        UpdateConfig.ENABLED && (githubEnabled() || pgyerEnabled())

    private fun githubEnabled(): Boolean = UpdateConfig.GITHUB_UPDATE_JSON_URL.isNotBlank()

    private fun pgyerEnabled(): Boolean =
        UpdateConfig.PGYER_CHECK_URL.isNotBlank() &&
            UpdateConfig.PGYER_API_KEY.isNotBlank() &&
            UpdateConfig.PGYER_APP_KEY.isNotBlank()

    // —— 节流 ——

    /** 墙钟被回拨（now < last）时按已过期处理，否则会被节流到时钟追上为止。 */
    fun shouldCheck(context: Context): Boolean {
        val last = prefs(context).getLong(KEY_LAST_CHECK, 0L)
        val now = System.currentTimeMillis()
        return now < last || now - last >= UpdateConfig.CHECK_INTERVAL_MS
    }

    /** 只在成功拿到结果时调用；网络失败不写，否则弱网用户 3 天内收不到更新。 */
    fun markChecked(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
    }

    // —— 已知远端版本（关于行离线显示「可更新」）——

    fun saveLatestKnown(context: Context, versionCode: Int, versionName: String?) {
        prefs(context).edit()
            .putInt(KEY_LATEST_CODE, versionCode)
            .putString(KEY_LATEST_NAME, versionName.orEmpty())
            .apply()
    }

    fun getLatestVersionCode(context: Context): Int = prefs(context).getInt(KEY_LATEST_CODE, 0)

    fun getLatestVersionName(context: Context): String =
        prefs(context).getString(KEY_LATEST_NAME, "").orEmpty()

    fun hasKnownUpdate(context: Context, currentCode: Int): Boolean =
        getLatestVersionCode(context) > currentCode

    // —— 自动检查的一次性 toast 去重 ——

    fun markToasted(context: Context, versionCode: Int) {
        prefs(context).edit().putInt(KEY_TOASTED_CODE, versionCode).apply()
    }

    fun toastedVersion(context: Context): Int = prefs(context).getInt(KEY_TOASTED_CODE, 0)

    // —— 检查入口 ——

    /**
     * 两通道并行检查并按版本合并。必须在协程中调用，内部切 Dispatchers.IO。
     *
     * @return 至少一个通道成功确认的结果（hasUpdate 可能为 false）；
     *         两通道都失败时抛异常，调用方不要写节流时间戳。
     */
    suspend fun check(currentVersionCode: Int, currentVersionName: String): UpdateInfo =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val gh: Deferred<UpdateInfo?>? = if (githubEnabled()) {
                    async {
                        // 超时只作废本通道，另一通道的结果照常合并
                        withTimeoutOrNull(CHANNEL_TIMEOUT_MS) {
                            fetchSafely("GitHub") { fetchGitHub(currentVersionCode) }
                        }
                    }
                } else null
                val pg: Deferred<UpdateInfo?>? = if (pgyerEnabled()) {
                    async {
                        withTimeoutOrNull(CHANNEL_TIMEOUT_MS) {
                            fetchSafely("蒲公英") { fetchPgyer(currentVersionName) }
                        }
                    }
                } else null

                val github = awaitChannel(gh, "GitHub")
                val pgyer = awaitChannel(pg, "蒲公英")
                merge(github, pgyer)
            }
        }

    /** 单通道失败只记日志、返回 null；外部取消必须上抛，不能被当成「检查失败」吞掉。 */
    private suspend fun fetchSafely(name: String, fetch: () -> UpdateInfo): UpdateInfo? =
        try {
            fetch()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "$name 更新检查失败", t)
            null
        }

    private suspend fun awaitChannel(deferred: Deferred<UpdateInfo?>?, name: String): UpdateInfo? {
        if (deferred == null) return null
        return try {
            deferred.await()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "$name 更新检查失败", t)
            null
        }
    }

    /** 合并两个通道的结果；只有一边成功时按那一边返回。 */
    private fun merge(gh: UpdateInfo?, pg: UpdateInfo?): UpdateInfo {
        val ghNew = gh?.hasUpdate == true
        val pgNew = pg?.hasUpdate == true
        if (ghNew && pgNew) {
            when {
                pg!!.versionCode > gh!!.versionCode ->
                    // 蒲公英版本更新（先传了包）但通常没有 sha256：只能跳页面，不能直装
                    return withFallback(pg, UpdateConfig.GITHUB_RELEASES_URL)
                gh.versionCode > pg.versionCode ->
                    return withFallback(gh, UpdateConfig.PGYER_PAGE_URL)
                else -> {
                    // 同版本：共享两边的下载直链，说明文字优先用 GitHub 的 update.json
                    val urls = mutableListOf<String>()
                    addTrusted(urls, gh.apkUrls)
                    addTrusted(urls, pg.apkUrls)
                    val notes = gh.notes.ifBlank { pg.notes }
                    val fallback = pg.fallbackUrl ?: UpdateConfig.PGYER_PAGE_URL
                    return UpdateInfo(
                        hasUpdate = true,
                        versionCode = gh.versionCode,
                        versionName = gh.versionName,
                        notes = notes,
                        mandatory = gh.mandatory,
                        apkUrls = urls,
                        fallbackUrl = fallback.ifBlank { null },
                        sha256 = gh.sha256,
                        source = UpdateSource.GITHUB
                    )
                }
            }
        }
        if (ghNew) return withFallback(gh!!, UpdateConfig.PGYER_PAGE_URL)
        if (pgNew) return withFallback(pg!!, UpdateConfig.GITHUB_RELEASES_URL)
        if (gh != null) return gh
        if (pg != null) return pg
        throw IllegalStateException("所有更新通道检查失败")
    }

    private fun addTrusted(out: MutableList<String>, urls: List<String>) {
        for (u in urls) {
            val v = u.trim()
            if (v.isNotEmpty() && isTrustedDirectUrl(v) && v !in out) out.add(v)
        }
    }

    /** 给主通道结果补上备用下载入口；主通道自带 fallbackUrl 优先。 */
    private fun withFallback(info: UpdateInfo, fallbackUrl: String): UpdateInfo {
        val own = info.fallbackUrl?.trim()?.ifEmpty { null }
        val effective = own ?: fallbackUrl.trim().ifEmpty { null }
        return info.copy(fallbackUrl = effective)
    }

    /**
     * GitHub 通道：只认 update.json 的 versionCode；versionName 仅用于展示，不参与比较。
     */
    private fun fetchGitHub(current: Int): UpdateInfo {
        val obj = JSONObject(getString(UpdateConfig.GITHUB_UPDATE_JSON_URL))
        if (!obj.has("versionCode")) {
            // 字段缺失时 optInt 会静默回退成当前值 → 永远判「无更新」，必须留痕
            Log.w(TAG, "update.json 缺少 versionCode 字段，按无更新处理")
        }
        val remoteCode = obj.optInt("versionCode", current)
        val hasUpdate = isNewer(remoteCode, current)
        val apkUrl = if (hasUpdate) obj.optString("apkUrl").trim().ifEmpty { null } else null
        // 备用镜像（Gitee）：仅当前面的直链全部失败才会轮到它，且不参与测速
        val backupUrl = if (hasUpdate) obj.optString("backupApkUrl").trim().ifEmpty { null } else null
        val urls = mutableListOf<String>()
        if (apkUrl != null) {
            if (isTrustedDirectUrl(apkUrl)) {
                urls.add(apkUrl)
            } else {
                // update.json 被篡改/误填时不能把用户引向任意包源：降级为跳页面
                Log.w(TAG, "apkUrl 非可信直链，降级为页面跳转: $apkUrl")
            }
        }
        if (backupUrl != null) {
            if (isTrustedDirectUrl(backupUrl)) {
                urls.add(backupUrl)
            } else {
                Log.w(TAG, "backupApkUrl 非可信直链，已忽略: $backupUrl")
            }
        }
        return UpdateInfo(
            hasUpdate = hasUpdate,
            versionCode = remoteCode,
            versionName = obj.optString("versionName", ""),
            notes = obj.optString("notes", ""),
            mandatory = obj.optBoolean("mandatory", false),
            apkUrls = urls,
            fallbackUrl = obj.optString("fallbackUrl").trim().ifEmpty { null },
            sha256 = obj.optString("sha256").trim().ifEmpty { null }?.lowercase(Locale.ROOT),
            source = if (hasUpdate) UpdateSource.GITHUB else UpdateSource.NONE
        )
    }

    /**
     * 直链只认官方域名的 https 地址：GitHub 资产、蒲公英签名链与本项目 Gitee 镜像。
     *
     * 备用直链从 update.json 的 backupApkUrl 读取，按加入顺序排在最后，仅主源全失败才用到。
     */
    private fun isTrustedDirectUrl(url: String): Boolean = try {
        val u = URL(url)
        if (!u.protocol.equals("https", ignoreCase = true)) {
            false
        } else {
            val host = u.host.lowercase(Locale.ROOT)
            if (host == "gitee.com") {
                // Gitee 是用户内容托管平台，只放行本项目仓库下的路径，
                // 避免 update.json 被篡改后把用户引向任意 Gitee 文件
                u.path.startsWith("/gaoyilun/OpenWithOtherBrowser/")
            } else {
                host == "github.com" || host.endsWith(".githubusercontent.com") ||
                    host == "pgyer.com" || host.endsWith(".pgyer.com")
            }
        }
    } catch (t: Throwable) {
        false
    }

    /**
     * 蒲公英通道：POST apiv2/app/check，由服务端按 buildVersion（传 versionName）判定。
     * 蒲公英 API 不提供强制更新标记，故 mandatory 恒为 false。
     */
    private fun fetchPgyer(currentVersionName: String): UpdateInfo {
        val conn = URL(UpdateConfig.PGYER_CHECK_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = buildString {
                append("_api_key=").append(enc(UpdateConfig.PGYER_API_KEY))
                append("&appKey=").append(enc(UpdateConfig.PGYER_APP_KEY))
                append("&buildVersion=").append(enc(currentVersionName))
            }
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IllegalStateException("HTTP $code")
            // 读完整响应：服务端若美化输出（多行 JSON），readLine 只拿到 "{" 会解析失败
            val obj = JSONObject(readAll(conn))
            if (obj.optInt("code", -1) != 0) {
                throw IllegalStateException(
                    "pgyer code=${obj.optInt("code")} ${obj.optString("message")}"
                )
            }
            val data = obj.optJSONObject("data")
                ?: throw IllegalStateException("pgyer 无 data 字段")
            val hasUpdate = data.optBoolean("buildHaveNewVersion", false)
            val pageUrl = data.optString("appURl").trim().ifEmpty { null } // 官方字段名就是 appURl
            val directUrl = if (hasUpdate) {
                data.optString("downloadURL").trim().ifEmpty { null }
            } else null
            val urls = mutableListOf<String>()
            if (directUrl != null && isTrustedDirectUrl(directUrl)) urls.add(directUrl)
            // 官方文档中 buildVersionNo 是 String 类型，用 optInt 解析会恒返回 0，
            // 导致「关于行可更新提示」与「一次性 Toast 去重」失效，必须按字符串解析。
            return UpdateInfo(
                hasUpdate = hasUpdate,
                versionCode = parseIntSafe(data.optString("buildVersionNo", "0")),
                versionName = data.optString("buildVersion", ""),
                notes = data.optString("buildUpdateDescription", ""),
                mandatory = false,
                apkUrls = urls,
                fallbackUrl = if (hasUpdate) (pageUrl ?: UpdateConfig.PGYER_PAGE_URL) else null,
                sha256 = null,
                source = if (hasUpdate) UpdateSource.PGYER else UpdateSource.NONE
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 版本比较：只比单调递增的 versionCode。 */
    fun isNewer(remoteCode: Int, currentCode: Int): Boolean = remoteCode > currentCode

    private fun getString(urlStr: String): String {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IllegalStateException("HTTP $code")
            return readAll(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun readAll(conn: HttpURLConnection): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
            val buf = CharArray(4096)
            while (true) {
                val n = br.read(buf)
                if (n <= 0) break
                if (sb.length + n > MAX_JSON_CHARS) {
                    throw IllegalStateException("更新元数据响应超过 $MAX_JSON_CHARS 字符上限")
                }
                sb.append(buf, 0, n)
            }
        }
        return sb.toString()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun parseIntSafe(s: String?): Int = s?.trim()?.toIntOrNull() ?: 0

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
