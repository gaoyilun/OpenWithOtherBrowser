package com.elleng.openwithotherbrowser.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 域名规则的公共视图：用户自定义规则（[DomainRule]）与系统已验证规则（[VerifiedRule]）
 * 共用同一套「按应用分组」列表 UI 与长按多选交互，故抽出 id / 域名 / 目标应用三个字段。
 */
interface DomainRuleLike {
    val id: Long
    val domain: String
    val packageName: String
    /** 该条是否启用（用户自定义规则恒为 true；已验证规则由 verified_rules.Enabled 决定） */
    val enabled: Boolean
}

data class DomainRule(
    override val id: Long,
    override val domain: String,
    override val packageName: String
) : DomainRuleLike {
    /** 用户自定义规则没有启用/停用概念，恒为启用 */
    override val enabled: Boolean get() = true
}

/**
 * 系统已验证域名规则（[DomainRulesActivity] 的「系统已验证」Tab 用）。
 *
 * 与 [DomainRule] / table1（用户自定义规则）分开存储：
 * - table1 保持与 chenmc 完全一致的表结构，便于日后迁移；
 * - verified_rules 只存「系统 App Links 已验证域名」的启用态与用户改写的目标 App，
 *   不影响 chenmc 兼容，也把「自动采用已验证应用」的状态隔离在一张独立表里。
 */
data class VerifiedRule(
    override val id: Long,
    override val domain: String,
    override val packageName: String,
    override val enabled: Boolean
) : DomainRuleLike

/**
 * 域名 → 浏览器 规则库。
 *
 * 表结构与 chenmc 完全一致（table1 / _id / DomainName / PackageName），
 * 便于日后迁移 chenmc 的数据库文件。
 */
class RuleStore(context: Context) :
    SQLiteOpenHelper(context, "open_with.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS table1 (" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "DomainName TEXT NOT NULL, " +
                "PackageName TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS verified_rules (" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "DomainName TEXT NOT NULL, " +
                "PackageName TEXT NOT NULL, " +
                "Enabled INTEGER NOT NULL DEFAULT 1)"
        )
        createIndexes(db)
        createUniqueDomainIndex(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 非破坏性升级：绝不 DROP 已有数据。按版本增量迁移，默认只保证表存在即可
        // （CREATE TABLE IF NOT EXISTS 不会动已有数据）。
        if (oldVersion < 2) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS verified_rules (" +
                    "_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "DomainName TEXT NOT NULL, " +
                    "PackageName TEXT NOT NULL, " +
                    "Enabled INTEGER NOT NULL DEFAULT 1)"
            )
        }
        if (oldVersion < 3) {
            // 新增域名索引（审查 P2#3）
            createIndexes(db)
        }
        if (oldVersion < 4) {
            // 历史库允许同域名大小写变体并存；保留最小 id 的一条后加唯一约束（审查 P2#12）。
            db.execSQL(
                "DELETE FROM table1 WHERE _id NOT IN (" +
                    "SELECT MIN(_id) FROM table1 GROUP BY DomainName COLLATE NOCASE)"
            )
            createUniqueDomainIndex(db)
        }
    }

    /**
     * 域名列建索引。索引声明与查询一致的 COLLATE NOCASE —— 这样带 `= ? COLLATE NOCASE`
     * 的查询仍能命中索引，同时兼容历史库里可能存在的大小写混杂数据（无需迁移）。
     * 用 IF NOT EXISTS 保证重复调用幂等。
     */
    private fun createIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_table1_domain ON table1(DomainName COLLATE NOCASE)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_verified_domain ON verified_rules(DomainName COLLATE NOCASE)"
        )
    }

    private fun createUniqueDomainIndex(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_table1_domain_unique " +
                "ON table1(DomainName COLLATE NOCASE)"
        )
    }

    fun all(): List<DomainRule> {
        val result = mutableListOf<DomainRule>()
        readableDatabase.query("table1", null, null, null, null, null, "PackageName").use { c ->
            while (c.moveToNext()) {
                result.add(
                    DomainRule(
                        id = c.getLong(c.getColumnIndexOrThrow("_id")),
                        domain = c.getString(c.getColumnIndexOrThrow("DomainName")),
                        packageName = c.getString(c.getColumnIndexOrThrow("PackageName"))
                    )
                )
            }
        }
        return result
    }

    fun byPackage(packageName: String): List<DomainRule> {
        // SQL WHERE 直查，不再全表加载后内存过滤（审查 P2）
        val result = mutableListOf<DomainRule>()
        readableDatabase.query(
            "table1", null, "PackageName = ?", arrayOf(packageName),
            null, null, "PackageName"
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    DomainRule(
                        id = c.getLong(c.getColumnIndexOrThrow("_id")),
                        domain = c.getString(c.getColumnIndexOrThrow("DomainName")),
                        packageName = c.getString(c.getColumnIndexOrThrow("PackageName"))
                    )
                )
            }
        }
        return result
    }

    /** 查询某域名当前配置的处理包名（精确匹配），无则 null */
    fun ruleForDomain(domain: String): DomainRule? {
        val n = normalizeDomain(domain)
        if (n.isEmpty()) return null
        return readableDatabase.query(
            "table1", null, "DomainName = ? COLLATE NOCASE", arrayOf(n),
            null, null, null, "1"
        ).use { c ->
            if (c.moveToFirst()) {
                DomainRule(
                    id = c.getLong(c.getColumnIndexOrThrow("_id")),
                    domain = c.getString(c.getColumnIndexOrThrow("DomainName")),
                    packageName = c.getString(c.getColumnIndexOrThrow("PackageName"))
                )
            } else null
        }
    }

    /** 删除某域名的全部规则（交由系统默认处理时调用） */
    fun deleteByDomain(domain: String) {
        val n = normalizeDomain(domain)
        if (n.isEmpty()) return
        writableDatabase.delete("table1", "DomainName = ? COLLATE NOCASE", arrayOf(n))
    }

    /**
     * 域名入库归一（审查 #28 / #34）：小写 + 去首尾点。
     * 之前写入原样存、查询忽略大小写，同一个域名的两种大小写并存成两行，
     * 最长匹配打平时结果取决于 ORDER BY 的偶然顺序。
     */
    private fun normalizeDomain(domain: String): String =
        domain.trim().trim('.').lowercase()

    private fun ruleValues(domain: String, packageName: String) = ContentValues(2).apply {
        put("DomainName", normalizeDomain(domain))
        put("PackageName", packageName)
    }

    private fun upsertUserRaw(db: SQLiteDatabase, domain: String, packageName: String) {
        val normalized = normalizeDomain(domain)
        val values = ruleValues(normalized, packageName)
        val updated = db.update(
            "table1", values, "DomainName = ? COLLATE NOCASE", arrayOf(normalized)
        )
        if (updated == 0) db.insert("table1", null, values)
    }

    /** 按域名幂等写入；同域名改绑时保留原行 id（审查 P2-12）。 */
    fun insert(domain: String, packageName: String): Long {
        val normalized = normalizeDomain(domain)
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertUserRaw(db, normalized, packageName)
            val id = db.query(
                "table1", arrayOf("_id"), "DomainName = ? COLLATE NOCASE",
                arrayOf(normalized), null, null, "1"
            ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun update(id: Long, domain: String, packageName: String): Int {
        val normalized = normalizeDomain(domain)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = db.query(
                "table1", arrayOf("_id"), "DomainName = ? COLLATE NOCASE",
                arrayOf(normalized), null, null, "1"
            ).use { if (it.moveToFirst()) it.getLong(0) else null }
            if (existing != null && existing != id) {
                db.delete("table1", "_id = ?", arrayOf(id.toString()))
                db.update(
                    "table1", ruleValues(normalized, packageName),
                    "_id = ?", arrayOf(existing.toString())
                )
                db.setTransactionSuccessful()
                return 1
            }
            val count = db.update(
                "table1", ruleValues(normalized, packageName),
                "_id = ?", arrayOf(id.toString())
            )
            db.setTransactionSuccessful()
            return count
        } finally {
            db.endTransaction()
        }
    }

    fun delete(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        // 单条 IN 语句替代逐条删除（审查 P2）
        val placeholders = ids.joinToString(",") { "?" }
        writableDatabase.delete(
            "table1",
            "_id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray()
        )
    }

    /** 清空全部用户自定义域名规则（整体还原备份时用） */
    fun deleteAll() {
        writableDatabase.delete("table1", null, null)
    }

    /**
     * 将某包名的全部规则整体替换为 [domains]（事务内先删后插，要么全成功要么全失败，
     * 不会出现「旧规则已删、新规则没写进去」的半份数据）。
     * 供 Interconnect 域名确认页的「该包旧规则整体替换」使用。
     */
    fun replaceForPackage(packageName: String, domains: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("table1", "PackageName = ?", arrayOf(packageName))
            domains.forEach { domain ->
                upsertUserRaw(db, domain, packageName)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ================================================================ verified_rules

    fun allVerified(): List<VerifiedRule> {
        val result = mutableListOf<VerifiedRule>()
        readableDatabase.query("verified_rules", null, null, null, null, null, null).use { c ->
            while (c.moveToNext()) {
                result.add(
                    VerifiedRule(
                        id = c.getLong(c.getColumnIndexOrThrow("_id")),
                        domain = c.getString(c.getColumnIndexOrThrow("DomainName")),
                        packageName = c.getString(c.getColumnIndexOrThrow("PackageName")),
                        enabled = c.getInt(c.getColumnIndexOrThrow("Enabled")) != 0
                    )
                )
            }
        }
        return result
    }

    /** 查询某域名当前已验证规则（精确匹配，忽略大小写），无则 null */
    fun verifiedForDomain(domain: String): VerifiedRule? {
        val n = normalizeDomain(domain)
        if (n.isEmpty()) return null
        return readableDatabase.query(
            "verified_rules", null, "DomainName = ? COLLATE NOCASE", arrayOf(n),
            null, null, null, "1"
        ).use { c ->
            if (c.moveToFirst()) {
                VerifiedRule(
                    id = c.getLong(c.getColumnIndexOrThrow("_id")),
                    domain = c.getString(c.getColumnIndexOrThrow("DomainName")),
                    packageName = c.getString(c.getColumnIndexOrThrow("PackageName")),
                    enabled = c.getInt(c.getColumnIndexOrThrow("Enabled")) != 0
                )
            } else null
        }
    }

    /**
     * 写入 / 更新一条已验证规则（按域名幂等）。[enabled] 决定该域名是否自动采用。
     * check-then-act 包进事务（审查 P2）：并发 upsert 同一域名时不再插出重复脏行。
     */
    fun upsertVerified(domain: String, packageName: String, enabled: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = verifiedForDomain(domain)
            upsertVerifiedRaw(db, normalizeDomain(domain), packageName, enabled, existing?.id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 仅切换某域名的启用态（保留已存储的目标 App）；不存在则按禁用插入 */
    fun setVerifiedEnabled(domain: String, enabled: Boolean) {
        val existing = verifiedForDomain(domain)
        if (existing == null) {
            upsertVerified(domain, "", enabled)
        } else {
            upsertVerified(domain, existing.packageName, enabled)
        }
    }

    /** 批量切换某应用名下全部已验证域名的启用态（整应用开关） */
    fun setVerifiedEnabledForPackage(packageName: String, enabled: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(
                "verified_rules",
                ContentValues(1).apply { put("Enabled", if (enabled) 1 else 0) },
                "PackageName = ?", arrayOf(packageName)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun deleteVerifiedIds(ids: Collection<Long>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.delete("verified_rules", "_id = ?", arrayOf(it.toString())) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 清空全部已验证规则（「重置为系统默认」时用，随后由 syncVerified 从系统重新灌入） */
    fun deleteAllVerified() {
        writableDatabase.delete("verified_rules", null, null)
    }

    /**
     * 用系统当前已验证集合刷新 verified_rules：
     * - 出现在 [entries]（host → 系统验证应用）中的域名：写回系统应用，
     *   但保留用户已改写的启用态 / 目标 App（不覆盖用户选择）；
     * - 不再出现在 [entries] 的域名（如应用已卸载）：直接删除，避免脏数据。
     * 解析链路只读这张表，因此即便本 App 没打开过验证页，已同步过的 state 仍然有效。
     */
    fun syncVerified(entries: List<Pair<String, String>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val incoming = entries.associate { it.first.lowercase() to it.second }
            val existing = allVerified().associate { it.domain.lowercase() to it }

            incoming.forEach { (host, sysPkg) ->
                val ex = existing[host]
                val enabled = ex?.enabled ?: true
                val pkg = if (!ex?.packageName.isNullOrEmpty()) ex.packageName else sysPkg
                // 直接复用上面 existing 里查到的 id，避免 upsert 内部再全表扫一遍（O(N²)）
                upsertVerifiedRaw(db, host, pkg, enabled, ex?.id)
            }
            val stale = existing.keys.filter { it !in incoming }.mapNotNull { existing[it]?.id }
            if (stale.isNotEmpty()) deleteVerifiedIds(stale)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 查已验证域名的行 id；还原时用它把 INSERT 改成 UPDATE，避免同域名重复行（审查 P0#1）。 */
    private fun verifiedId(db: SQLiteDatabase, domain: String): Long? {
        val n = normalizeDomain(domain)
        if (n.isEmpty()) return null
        return db.query(
            "verified_rules", arrayOf("_id"), "DomainName = ?", arrayOf(n),
            null, null, "1"
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
    }

    private fun upsertVerifiedRaw(
        db: SQLiteDatabase, domain: String, packageName: String, enabled: Boolean,
        existingId: Long? = null
    ) {
        val values = ContentValues(3).apply {
            put("DomainName", normalizeDomain(domain))
            put("PackageName", packageName)
            put("Enabled", if (enabled) 1 else 0)
        }
        if (existingId == null) {
            db.insert("verified_rules", null, values)
        } else {
            db.update("verified_rules", values, "_id = ?", arrayOf(existingId.toString()))
        }
    }

    /**
     * 整体还原（备份恢复用，审查 #27）：用户规则重建 + 已验证规则重建 + 用户覆盖
     * 全部包进**单个事务**，要么全成功要么全回滚 —— 不会出现「配置已清、规则删一半」
     * 的半成品状态。调用方应在事务成功后再写 SharedPreferences。
     *
     * @param userRules       用户自定义规则（domain → packageName）
     * @param verifiedEntries 系统当前已验证集合（host → 系统指定应用）
     * @param overrides       用户改写过目标应用的已验证域名（host → 用户指定应用）
     * @param disabled        用户明确关闭的已验证域名
     */
    fun restoreInTransaction(
        userRules: List<Pair<String, String>>,
        verifiedEntries: List<Pair<String, String>>,
        overrides: List<Pair<String, String>>,
        disabled: Set<String>
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // 1) 用户自定义规则：清空后按备份重建
            db.delete("table1", null, null)
            userRules.forEach { (domain, pkg) ->
                upsertUserRaw(db, domain, pkg)
            }

            // 2) 已验证规则：按系统当前集合重建（还原时先清表，无需保留旧改写）
            db.delete("verified_rules", null, null)
            verifiedEntries.forEach { (host, sysPkg) ->
                upsertVerifiedRaw(db, host, sysPkg, true, verifiedId(db, host))
            }
            overrides.forEach { (host, pkg) ->
                upsertVerifiedRaw(db, host, pkg, true, verifiedId(db, host))
            }
            disabled.forEach { host ->
                upsertVerifiedRaw(db, host, "", false, verifiedId(db, host))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
