package com.elleng.openwithotherbrowser.data

import android.content.Context
import android.net.Uri
import android.os.Build
import com.elleng.openwithotherbrowser.core.VerifiedHandlers
import com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * 配置备份 / 还原。
 *
 * 数据分三类，备份策略各不相同：
 * 1. 设置项（SharedPreferences 白名单）—— 完整备份；
 * 2. 用户自定义域名规则（table1）—— 完整备份；
 * 3. 系统已验证域名规则（verified_rules）—— **不整表备份**。系统每次同步都会重灌这张表，
 *    只把「用户对系统结果做的覆盖」导出：明确关闭的域名集合，以及被改过目标应用的域名。
 *    目标应用是否属于「用户改写」由备份时与系统当前值对比得出，无需改动表结构。
 *
 * 兼容与版本化设计：
 * - 顶层 `version` 为「格式版本」([FORMAT_VERSION])，仅做准入闸门：高于当前版本直接拒绝，
 *   低于当前版本由 [runMigrations] 逐版迁移后再落盘；纯新增可选字段（以 opt* 读取）无需 bump。
 * - `app_version` 记录生产者 versionCode，作为语义变化的诊断依据。
 * - 既有字段的语义变化（单位 / 编码 / 含义）、字段重命名，必须在 [migrations] 登记转换，
 *   不能依赖 opt* 容错——这是版本化设计的硬性要求。
 *
 * 还原为整体覆盖：先清空配置键与两张规则表，再按备份内容重建。
 * 备份中指向当前设备不存在的应用 / 失效的目录 / 系统已不再验证的域名会被自动跳过并计数。
 */
object BackupManager {

    /**
     * 备份格式版本（结构 / 语义版本），与 App versionCode 解耦。
     * - 任何「结构性」或「既有字段语义」变更都必须 +1，并在 [migrations] 登记对应迁移；
     * - 纯新增可选字段（以 opt* 读取、缺失即默认）无需 bump，旧版会忽略、新版能读。
     * 高版本（>FORMAT_VERSION）直接拒绝；低版本走 [runMigrations] 迁移到当前版。
     */
    const val FORMAT_VERSION = 1
    private const val APP_ID = "com.elleng.openwithotherbrowser"

    /** 备份文件字节上限（审查 P2-11）：4MB 足够常规规则/名单，异常大文件在读取阶段即拒绝 */
    const val MAX_BACKUP_BYTES = 4 * 1024 * 1024

    /** 跨存储还原的待恢复标记：prefs 已提交、DB 尚未完成时，下次启动据此重放（审查 P2-11） */
    private const val PENDING_RESTORE_NAME = "pending_restore.json"

    /**
     * 已删除的配置键。还原时一并清除，避免旧备份在设备上留下孤儿 SharedPreferences。
     * 当前为空；日后删除某键时把它加进这里（不要留在 [SCHEMA] 里）。
     */
    private val REMOVED_KEYS: Set<String> = emptySet()

    /**
     * 逐版本迁移表：键 = 起始版本 N，值 = 把「N 版备份」原地改写成「N+1 版」的纯函数。
     * 还原时从备份 version 起，依次 apply 直到 [FORMAT_VERSION]。
     *
     * 登记示例（未来把倒计时再改单位时）：
     * ```
     * const val FORMAT_VERSION = 2
     * migrations = mapOf(1 to { root ->
     *     val prefs = root.optJSONObject("prefs") ?: return@to
     *     if (prefs.has("default_browser_count_down"))
     *         prefs.put("default_browser_count_down",
     *             prefs.optInt("default_browser_count_down") * 5)
     * })
     * ```
     * 字段重命名同理：在此把旧键映射到新键，不要靠 opt* 静默丢弃。
     */
    private val migrations: Map<Int, (JSONObject) -> Unit> = emptyMap()

    /** 把 [fromVersion] 的备份原地迁移到当前 [FORMAT_VERSION]（无历史版本时为 no-op）。 */
    private fun runMigrations(root: JSONObject, fromVersion: Int) {
        var v = fromVersion
        while (v < FORMAT_VERSION) {
            val step = migrations[v] ?: break // 缺失迁移则止步，避免把旧数据按新语义脏写
            step(root)
            v++
        }
    }

    /** 生产者 App 的 versionCode，写入备份用于语义变化诊断（与 [FORMAT_VERSION] 解耦）。 */
    @Suppress("DEPRECATION")
    private fun appVersionCode(context: Context): Long = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            pi.longVersionCode else pi.versionCode.toLong()
    }.getOrDefault(0L)

    /** 每个键的语义类型，决定导出格式与还原时的「缺失内容」处理方式 */
    private enum class Kind {
        BOOL, INT, TEXT,
        /** 单个应用引用（默认浏览器 / 默认下载器）；空串与内置下载器哨兵值不算真实包名 */
        PKG_VALUE,
        /** 应用包名集合（隐藏 / 置顶名单） */
        PKG_SET,
        /** 应用包名有序列表（手动排序，库里存逗号分隔字符串） */
        PKG_ORDER,
        /** SAF 目录 URI，持久化授权失效时回落系统默认目录 */
        DIR_URI
    }

    /**
     * 只备份配置键。行为数据（usage_count_* / usage_last_*）、内部迁移标记、
     * UI 临时状态（app_manage_tab）都不进备份文件。
     */
    private val SCHEMA: Map<String, Kind> = linkedMapOf(
        Prefs.KEY_AUTO_JUMP to Kind.BOOL,
        Prefs.KEY_DEFAULT_WEB_BROWSER to Kind.PKG_VALUE,
        Prefs.KEY_COUNT_DOWN to Kind.INT,
        Prefs.KEY_LAYOUT_MODE to Kind.TEXT,
        Prefs.KEY_SORT_MODE to Kind.TEXT,
        Prefs.KEY_ALWAYS_SHOW_PACKAGE to Kind.BOOL,
        Prefs.KEY_SHOW_HIDDEN_IN_MORE to Kind.BOOL,
        Prefs.KEY_HIDDEN_LIST to Kind.PKG_SET,
        Prefs.KEY_STICK_APPS to Kind.PKG_SET,
        Prefs.KEY_MANUAL_ORDER to Kind.PKG_ORDER,
        Prefs.KEY_ENABLE_DOWNLOADER to Kind.BOOL,
        Prefs.KEY_DEFAULT_DOWNLOADER to Kind.PKG_VALUE,
        Prefs.KEY_DOWNLOAD_DIR_URI to Kind.DIR_URI,
        Prefs.KEY_VERIFIED_ENABLED to Kind.BOOL,
        Prefs.KEY_USAGE_ACCESS_DISMISSED to Kind.BOOL,
        // 链接分词两项（审查 P3：此前漏出 SCHEMA，备份不完整）
        Prefs.KEY_ENABLE_TOKENIZER to Kind.BOOL,
        Prefs.KEY_TOKENIZER_AUTO_ENTER to Kind.BOOL
    )

    data class RestoreResult(val skipped: Int)

    fun readJson(input: InputStream): String {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_BACKUP_BYTES) throw IllegalArgumentException("backup file too large")
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
            .removePrefix("\uFEFF")
            .trim()
    }

    private fun validatePrefs(prefs: JSONObject) {
        SCHEMA.forEach { (key, kind) ->
            if (!prefs.has(key)) return@forEach
            val value = prefs.get(key)
            when (kind) {
                Kind.BOOL -> if (value !is Boolean) {
                    throw IllegalArgumentException("prefs.$key must be boolean")
                }
                Kind.INT -> if (value !is Int && value !is Long) {
                    throw IllegalArgumentException("prefs.$key must be integer")
                }
                Kind.TEXT, Kind.PKG_VALUE, Kind.DIR_URI -> if (value !is String) {
                    throw IllegalArgumentException("prefs.$key must be string")
                }
                Kind.PKG_SET, Kind.PKG_ORDER -> {
                    val array = value as? JSONArray
                        ?: throw IllegalArgumentException("prefs.$key must be array")
                    for (index in 0 until array.length()) {
                        if (array.get(index) !is String) {
                            throw IllegalArgumentException("prefs.$key[$index] must be string")
                        }
                    }
                }
            }
        }
        if (prefs.has(Prefs.KEY_COUNT_DOWN_MIGRATED) &&
            prefs.get(Prefs.KEY_COUNT_DOWN_MIGRATED) !is Boolean
        ) {
            throw IllegalArgumentException("prefs.${Prefs.KEY_COUNT_DOWN_MIGRATED} must be boolean")
        }
    }

    private fun validateRuleArrays(root: JSONObject) {
        listOf("domain_rules", "verified_overrides").forEach { key ->
            if (!root.has(key)) return@forEach
            val array = root.get(key) as? JSONArray
                ?: throw IllegalArgumentException("$key must be array")
            for (index in 0 until array.length()) {
                val item = array.get(index) as? JSONObject
                    ?: throw IllegalArgumentException("$key[$index] must be object")
                if (item.opt("domain") !is String || item.opt("packageName") !is String) {
                    throw IllegalArgumentException("$key[$index] has invalid fields")
                }
            }
        }
        if (root.has("verified_disabled")) {
            val array = root.get("verified_disabled") as? JSONArray
                ?: throw IllegalArgumentException("verified_disabled must be array")
            for (index in 0 until array.length()) {
                if (array.get(index) !is String) {
                    throw IllegalArgumentException("verified_disabled[$index] must be string")
                }
            }
        }
        if (root.has("count_down_migrated") && root.get("count_down_migrated") !is Boolean) {
            throw IllegalArgumentException("count_down_migrated must be boolean")
        }
    }

    private fun pendingRestoreFile(context: Context): File =
        File(context.filesDir, PENDING_RESTORE_NAME)

    private fun writePendingRestore(context: Context, json: String) {
        val target = pendingRestoreFile(context)
        val temporary = File(target.parentFile, "$PENDING_RESTORE_NAME.tmp")
        FileOutputStream(temporary).use { stream ->
            stream.write(json.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IOException("cannot save pending restore")
        }
    }

    fun recoverPendingRestore(context: Context): Boolean {
        val pending = pendingRestoreFile(context)
        if (!pending.exists()) return false
        return runCatching { restore(context, pending.readText(Charsets.UTF_8)) }.isSuccess
    }

    /** 选中的文件是否为本应用支持的备份（还原确认弹窗之前先做一次轻量校验）。
     *  关键节点（prefs / domain_rules）存在但类型错误时按非法备份拒绝（审查 #26）。 */
    fun isValidBackup(json: String): Boolean = runCatching {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) return@runCatching false
        val root = JSONObject(json)
        if (root.optString("app") != APP_ID) return@runCatching false
        if (root.optInt("version", 0) !in 1..FORMAT_VERSION) return@runCatching false
        // 节点存在但类型不对（如 prefs 被改成了字符串）→ 非法备份
        if (root.has("prefs") && root.optJSONObject("prefs") == null) return@runCatching false
        if (root.has("domain_rules") && root.optJSONArray("domain_rules") == null) return@runCatching false
        root.optJSONObject("prefs")?.let(::validatePrefs)
        validateRuleArrays(root)
        true
    }.getOrDefault(false)

    /** 当前设备上包名是否可用；空串 / 内置下载器哨兵值视为「未设置」而非缺失应用 */
    private class PackageFilter(private val context: Context) {
        private val cache = HashMap<String, Boolean>()

        fun isRealPackage(pkg: String): Boolean =
            pkg.isNotEmpty() && pkg != BaseResolveActivity.OUR_DOWNLOADER

        fun usable(pkg: String): Boolean {
            if (!isRealPackage(pkg)) return true
            return cache.getOrPut(pkg) {
                runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
            }
        }
    }

    /** 系统当前「已验证域名 → 系统指定应用」，用于识别用户改写与过滤失效域名 */
    private fun systemVerified(context: Context): List<Pair<String, String>> =
        runCatching { VerifiedHandlers.getVerifiedEntries(context) }.getOrDefault(emptyList())

    /** SAF tree URI 的持久化授权是否仍有效（换机 / 重装后通常会失效） */
    private fun dirUsable(context: Context, uriStr: String): Boolean {
        if (uriStr.isEmpty()) return true // 系统默认目录
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false
        return runCatching {
            // Uri.equals 对同一目录的不同编码形式（%xx 转义差异）会误判不等，
            // 改按字符串比对（审查 P3）
            context.contentResolver.persistedUriPermissions.any {
                it.uri.toString() == uri.toString() && it.isWritePermission
            }
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 导出

    fun exportJson(context: Context): String {
        val root = JSONObject()
            .put("app", APP_ID)
            .put("version", FORMAT_VERSION)
            .put("app_version", appVersionCode(context))
            .put("time", System.currentTimeMillis())

        val prefs = JSONObject()
        val source = Prefs.sp(context)
        SCHEMA.forEach { (key, kind) ->
            if (!source.contains(key)) return@forEach
            // 逐键容错读取（审查 P2）：SP 里若有「同键异型」的残留值
            // （历史版本写入的旧类型），typed getter 会抛 ClassCastException，
            // 之前会把整次导出带崩 —— 现在跳过该键，其余照常导出。
            val value: Any? = runCatching {
                when (kind) {
                    Kind.BOOL -> source.getBoolean(key, false)
                    Kind.INT -> source.getInt(key, 0)
                    Kind.TEXT, Kind.PKG_VALUE, Kind.DIR_URI ->
                        source.getString(key, "") ?: ""
                    Kind.PKG_SET -> {
                        val values: List<String> =
                            source.getStringSet(key, emptySet<String>())?.toList() ?: emptyList()
                        JSONArray(values)
                    }
                    Kind.PKG_ORDER -> JSONArray(Prefs.getManualOrder(context))
                }
            }.getOrNull() ?: return@forEach
            prefs.put(key, value)
        }
        root.put("prefs", prefs)

        // 倒计时迁移标记随备份如实携带：生产者是否已换算到新单位（0.1 秒/步）。
        // 还原时据此写回，不再硬编码为 true（避免误放大合法小步数，或旧单位值漏换算）。
        root.put(
            "count_down_migrated",
            Prefs.sp(context).getBoolean(Prefs.KEY_COUNT_DOWN_MIGRATED, false)
        )

        val store = RuleStore(context)

        val rules = JSONArray()
        store.all().forEach { r ->
            rules.put(
                JSONObject()
                    .put("domain", r.domain)
                    .put("packageName", r.packageName)
            )
        }
        root.put("domain_rules", rules)

        // 系统结果的「用户覆盖」：关闭集 + 目标应用改写集
        val sysPkgByHost = systemVerified(context).associate { it.first.lowercase() to it.second }
        val disabled = JSONArray()
        val overrides = JSONArray()
        store.allVerified().forEach { v ->
            val host = v.domain.lowercase()
            if (!v.enabled) disabled.put(host)
            val sysPkg = sysPkgByHost[host]
            // syncVerified 会保留表里非空的目标应用，因此「与系统值不同」即用户改写过
            if (v.packageName.isNotEmpty() && sysPkg != null && v.packageName != sysPkg) {
                overrides.put(
                    JSONObject()
                        .put("domain", host)
                        .put("packageName", v.packageName)
                )
            }
        }
        root.put("verified_disabled", disabled)
        root.put("verified_overrides", overrides)

        return root.toString(2)
    }

    // ---------------------------------------------------------------- 还原

    /** @throws IllegalArgumentException 文件不是本应用的备份、JSON 畸形、类型错误或版本不受支持 */
    fun restore(context: Context, json: String): RestoreResult {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) {
            throw IllegalArgumentException("backup file too large")
        }
        // JSON 畸形（不是对象等）也归一为 IllegalArgumentException，
        // 调用方按「非法文件」提示，与文档一致（审查 P3）
        val root = runCatching { JSONObject(json) }.getOrElse {
            throw IllegalArgumentException("malformed backup json", it)
        }
        if (root.optString("app") != APP_ID) {
            throw IllegalArgumentException("not an OpenWith backup")
        }
        val version = root.optInt("version", 0)
        if (version < 1 || version > FORMAT_VERSION) {
            throw IllegalArgumentException("unsupported backup version: $version")
        }
        // 节点存在但类型错误（审查 #26）：不再静默当空节点继续 ——
        // 否则「配置键已被清空 + 规则表已 deleteAll」而备份内容一条没写回。
        if (root.has("prefs") && root.optJSONObject("prefs") == null) {
            throw IllegalArgumentException("prefs must be an object")
        }
        if (root.has("domain_rules") && root.optJSONArray("domain_rules") == null) {
            throw IllegalArgumentException("domain_rules must be an array")
        }

        // 低版本备份先逐版迁移到当前格式；高版本已在上面拒绝，不会到达此处。
        runMigrations(root, version)
        root.optJSONObject("prefs")?.let(::validatePrefs)
        validateRuleArrays(root)

        val filter = PackageFilter(context)
        var skipped = 0

        // —— 第一步：全部数据先在内存构建好，任何一步失败都不会动到设备上的现存配置 ——
        val prefs = root.optJSONObject("prefs") ?: JSONObject()
        val edit = Prefs.sp(context).edit()
        // 配置键 + 已删除键一并清除，避免旧备份在设备上留下孤儿 SharedPreferences。
        (SCHEMA.keys + REMOVED_KEYS).forEach { edit.remove(it) }
        SCHEMA.forEach { (key, kind) ->
            if (!prefs.has(key)) return@forEach
            when (kind) {
                Kind.BOOL -> edit.putBoolean(key, prefs.optBoolean(key, false))
                Kind.INT ->
                    // 还原的 INT 按运行时上限钳制（审查 #29）：构造
                    // {"prefs":{"default_browser_count_down":999999}} 的备份
                    // 不再能把倒计时改成 ~27 小时
                    edit.putInt(key, prefs.optInt(key, 0).coerceIn(0, Prefs.COUNT_DOWN_MAX))
                Kind.TEXT -> edit.putString(key, prefs.optString(key, ""))
                Kind.PKG_VALUE -> {
                    val pkg = prefs.optString(key, "")
                    if (filter.isRealPackage(pkg) && !filter.usable(pkg)) {
                        // 默认浏览器 / 默认下载器指向已卸载的应用 → 回落「未设置」
                        skipped++
                        edit.putString(key, "")
                    } else {
                        edit.putString(key, pkg)
                    }
                }
                Kind.PKG_SET -> {
                    val arr = prefs.optJSONArray(key) ?: JSONArray()
                    val kept = LinkedHashSet<String>()
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i, "")
                        if (pkg.isEmpty()) continue
                        if (!filter.usable(pkg)) { skipped++; continue }
                        kept.add(pkg)
                    }
                    edit.putStringSet(key, kept)
                }
                Kind.PKG_ORDER -> {
                    val arr = prefs.optJSONArray(key) ?: JSONArray()
                    val kept = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i, "")
                        if (pkg.isEmpty()) continue
                        if (!filter.usable(pkg)) { skipped++; continue }
                        kept.add(pkg)
                    }
                    edit.putString(key, kept.joinToString(","))
                }
                Kind.DIR_URI -> {
                    val uri = prefs.optString(key, "")
                    if (!dirUsable(context, uri)) {
                        if (uri.isNotEmpty()) skipped++
                        edit.putString(key, "")
                    } else {
                        edit.putString(key, uri)
                    }
                }
            }
        }
        // 倒计时迁移标记按备份如实写回（不再硬编码 true）：
        // - 生产者已迁移（新单位）→ true，不重复迁移，避免把合法小步数（如 5）误放大为 25；
        // - 生产者未迁移（旧单位）→ false，运行时 getCountDownSteps 会正确 ×5。
        // 备份缺失该标记时默认 true，等价于「历史上的当前版本」假设，向后兼容旧备份。
        edit.putBoolean(
            Prefs.KEY_COUNT_DOWN_MIGRATED,
            root.optBoolean("count_down_migrated", true)
        )

        val userRules = mutableListOf<Pair<String, String>>()
        val rules = root.optJSONArray("domain_rules") ?: JSONArray()
        for (i in 0 until rules.length()) {
            val item = rules.optJSONObject(i) ?: continue
            val domain = item.optString("domain", "").trim().trim('.').lowercase()
            val pkg = item.optString("packageName", "")
            if (domain.isEmpty() || pkg.isEmpty()) continue
            if (!filter.usable(pkg)) { skipped++; continue }
            userRules.add(domain to pkg)
        }

        val entries = systemVerified(context)
        val sysHosts = entries.map { it.first.lowercase() }.toSet()

        val overrides = mutableListOf<Pair<String, String>>()
        val overridesArr = root.optJSONArray("verified_overrides") ?: JSONArray()
        for (i in 0 until overridesArr.length()) {
            val item = overridesArr.optJSONObject(i) ?: continue
            val host = item.optString("domain", "").lowercase()
            val pkg = item.optString("packageName", "")
            if (host.isEmpty() || pkg.isEmpty() || host !in sysHosts || !filter.usable(pkg)) {
                skipped++
                continue
            }
            overrides.add(host to pkg)
        }

        val disabled = mutableSetOf<String>()
        val disabledArr = root.optJSONArray("verified_disabled") ?: JSONArray()
        for (i in 0 until disabledArr.length()) {
            val host = disabledArr.optString(i, "").lowercase()
            if (host.isEmpty()) continue
            if (host !in sysHosts) { skipped++; continue }
            disabled.add(host)
        }

        // —— 第二步：先落可重放标记，再同步提交 prefs，最后整体重建 DB ——
        // SQLite 与 SharedPreferences 无法共享事务；若进程在两者之间被杀，启动时
        // recoverPendingRestore 会按同一份备份整体重放（整体覆盖式恢复是幂等的）。
        writePendingRestore(context, root.toString())
        if (!edit.commit()) throw IOException("cannot commit restored preferences")

        RuleStore(context).restoreInTransaction(userRules, entries, overrides, disabled)
        if (!pendingRestoreFile(context).delete() && pendingRestoreFile(context).exists()) {
            throw IOException("cannot clear pending restore")
        }

        return RestoreResult(skipped)
    }
}
