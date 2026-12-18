package com.elleng.openwithotherbrowser.data

import android.content.Context
import androidx.preference.PreferenceManager
import java.util.Locale

/**
 * 偏好存储。
 *
 * 键名与 chenmc v2.7 完全一致，便于日后做数据迁移；读写的都是默认
 * SharedPreferences 实例，与 chenmc 的 c1.d.d(Context) 行为一致。
 */
object Prefs {

    const val KEY_DEFAULT_WEB_BROWSER = "default_web_browser"
    /** 自动跳转总开关：关闭=纯选择器（不自动打开任何链接）；开启=按默认浏览器/规则自动打开 */
    const val KEY_AUTO_JUMP = "auto_jump"
    const val KEY_COUNT_DOWN = "default_browser_count_down"
    const val KEY_HIDDEN_LIST = "browser_not_show_list"
    const val KEY_STICK_APPS = "stick_apps"
    const val KEY_LAYOUT_MODE = "layout_mode"
    const val LAYOUT_LIST = "list"
    const val LAYOUT_GRID = "grid"
    /** 双栏：每行两个、每项为带边框的卡片（图标在左、名称/包名在右） */
    const val LAYOUT_DUAL = "dual"
    const val KEY_ENABLE_DOWNLOADER = "enable_downloader"
    const val KEY_ALWAYS_SHOW_PACKAGE = "always_show_package_name"

    /** 链接分词总开关：关闭=链接按原文处理；开启=提供分词编辑能力 */
    const val KEY_ENABLE_TOKENIZER = "enable_tokenizer"
    /** 默认进入分词态：仅当总开关开启时生效；开启后链接一进入即为分词态 */
    const val KEY_TOKENIZER_AUTO_ENTER = "tokenizer_auto_enter"

    /** 使用统计（用于弹窗按使用频率 / 最近使用排序） */
    private const val USAGE_COUNT_PREFIX = "usage_count_"
    private const val USAGE_LAST_PREFIX = "usage_last_"

    /**
     * 倒计时步数上限：0..50，每步 0.1 秒，合计 0~5.0 秒。
     * 存储单位从旧版「0.5 秒/步（0..10）」改为「0.1 秒/步（0..50）」，见 getCountDownSteps 的迁移。
     */
    const val COUNT_DOWN_MAX = 50
    const val MILLIS_PER_STEP = 100L // 1 步 = 0.1 秒

    private const val DEFAULT_COUNT_DOWN_STEPS = 30 // 3.0 秒，见 preference_main.xml
    const val KEY_COUNT_DOWN_MIGRATED = "count_down_migrated_v2"

    /** 默认 SharedPreferences 入口；备份还原按白名单直接读写原始键值，故对 data 包内开放 */
    internal fun sp(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)

    // ---- 默认浏览器 ----

    fun getDefaultBrowser(context: Context): String =
        sp(context).getString(KEY_DEFAULT_WEB_BROWSER, "") ?: ""

    fun setDefaultBrowser(context: Context, packageName: String) {
        sp(context).edit().putString(KEY_DEFAULT_WEB_BROWSER, packageName).apply()
    }

    // ---- 自动跳转总开关 ----

    fun isAutoJump(context: Context): Boolean =
        sp(context).getBoolean(KEY_AUTO_JUMP, false)

    fun setAutoJump(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_AUTO_JUMP, value).apply()

    // ---- 倒计时 ----

    /**
     * 读取倒计时步数，并做一次单位迁移：
     * 旧版以「0.5 秒/步、范围 0..10」存储；现改为「0.1 秒/步、范围 0..50」。
     * 首读时用迁移标记写回新值（旧值 v → v*5），之后直接返回已迁移值。
     *
     * 原子性（审查 #25）：迁移标记与新值合并在**同一次** edit().apply() 里 ——
     * 之前是两次独立 apply，中途被杀会把已迁移值当旧值再次 ×5；
     * 读写全程持锁，避免并发重复迁移。
     */
    private val migrationLock = Any()

    fun getCountDownSteps(context: Context): Int {
        val sp = sp(context)
        synchronized(migrationLock) {
            if (!sp.getBoolean(KEY_COUNT_DOWN_MIGRATED, false)) {
                val raw = sp.getInt(KEY_COUNT_DOWN, DEFAULT_COUNT_DOWN_STEPS)
                val migrated = if (raw in 1..10) raw * 5 else raw.coerceIn(0, COUNT_DOWN_MAX)
                sp.edit()
                    .putInt(KEY_COUNT_DOWN, migrated)
                    .putBoolean(KEY_COUNT_DOWN_MIGRATED, true)
                    .apply()
                return migrated
            }
            return sp.getInt(KEY_COUNT_DOWN, DEFAULT_COUNT_DOWN_STEPS)
        }
    }

    /** NumberPicker 的步数 → 毫秒（1 步 = 0.1 秒） */
    fun getCountDownMillis(context: Context): Long =
        getCountDownSteps(context) * MILLIS_PER_STEP

    fun setCountDownSteps(context: Context, steps: Int) {
        sp(context).edit().putInt(KEY_COUNT_DOWN, steps.coerceIn(0, COUNT_DOWN_MAX)).apply()
    }

    /** 把毫秒时长渲染成 NumberPicker 的显示值，如 3000ms → "3.0" */
    fun formatSeconds(millis: Long): String =
        String.format(Locale.US, "%.1f", millis / 1000.0)

    // ---- 链接分词 ----

    fun isTokenizerEnabled(context: Context): Boolean =
        sp(context).getBoolean(KEY_ENABLE_TOKENIZER, false)

    fun setTokenizerEnabled(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_ENABLE_TOKENIZER, value).apply()

    fun isTokenizerAutoEnter(context: Context): Boolean =
        sp(context).getBoolean(KEY_TOKENIZER_AUTO_ENTER, false)

    // ---- 隐藏名单 / 置顶 ----

    fun getHiddenSet(context: Context): Set<String> =
        sp(context).getStringSet(KEY_HIDDEN_LIST, emptySet()) ?: emptySet()

    fun setHiddenSet(context: Context, value: Set<String>) {
        sp(context).edit().putStringSet(KEY_HIDDEN_LIST, value).apply()
    }

    fun getStickSet(context: Context): Set<String> =
        sp(context).getStringSet(KEY_STICK_APPS, emptySet()) ?: emptySet()

    fun setStickSet(context: Context, value: Set<String>) {
        sp(context).edit().putStringSet(KEY_STICK_APPS, value).apply()
    }

    // 名单类键的读-改-写锁（审查 P2：连点丢失条目）。
    // SharedPreferences 单键写是原子的，但「读集合 → 加一项 → 写回」三步之间
    // 没有锁时，两次快速点击会互相覆盖，最后一次写回丢掉前一次新增的条目。
    private val setLock = Any()

    fun addHidden(context: Context, packageName: String) {
        synchronized(setLock) {
            setHiddenSet(context, getHiddenSet(context) + packageName)
            // 隐藏与置顶互斥：一旦隐藏，立即从置顶名单移除（该应用也不再出现在置顶设置列表）
            val stick = getStickSet(context)
            if (packageName in stick) setStickSet(context, stick - packageName)
        }
    }

    /** 应用管理页（隐藏/置顶合并）上次所在分区：0 = 隐藏；1 = 置顶 */
    const val KEY_APP_MANAGE_TAB = "app_manage_tab"

    fun getAppManageTab(context: Context): Int =
        sp(context).getInt(KEY_APP_MANAGE_TAB, 0)

    fun setAppManageTab(context: Context, value: Int) {
        sp(context).edit().putInt(KEY_APP_MANAGE_TAB, value).apply()
    }

    // ---- 「更多应用」折叠菜单 ----

    /**
     * 「更多应用」里是否列出**用户主动隐藏**的应用（默认 false）。
     *
     * 隐藏的应用默认完全不出现在候选列表里；开启后它们被收进「更多应用」二级入口，
     * 想临时用一次时仍能选中（不用先去应用管理里取消隐藏）。
     */
    const val KEY_SHOW_HIDDEN_IN_MORE = "show_hidden_in_more_apps"

    fun isShowHiddenInMore(context: Context): Boolean =
        sp(context).getBoolean(KEY_SHOW_HIDDEN_IN_MORE, false)

    fun setShowHiddenInMore(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_SHOW_HIDDEN_IN_MORE, value).apply()
    }

    // ---- 系统已验证域名规则（域名规则页「系统已验证」Tab） ----

    /**
     * 主开关：是否自动采用系统已验证的链接处理程序（默认值 true = 开启）。
     * 关闭后，已验证域名不再自动接管，统一回落到默认浏览器 / 用户自定义规则。
     */
    const val KEY_VERIFIED_ENABLED = "verified_enabled"

    fun isVerifiedEnabled(context: Context): Boolean =
        sp(context).getBoolean(KEY_VERIFIED_ENABLED, true)

    fun setVerifiedEnabled(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_VERIFIED_ENABLED, value).apply()

    // ---- 下载 ----

    /** 自定义下载目录（SAF tree URI）；空 = 系统下载目录（MediaStore Downloads） */
    const val KEY_DOWNLOAD_DIR_URI = "download_dir_uri"

    fun getDownloadDirUri(context: Context): String =
        sp(context).getString(KEY_DOWNLOAD_DIR_URI, "") ?: ""

    fun setDownloadDirUri(context: Context, uri: String) {
        sp(context).edit().putString(KEY_DOWNLOAD_DIR_URI, uri).apply()
    }

    /** 默认下载器："" = 未设置（每次弹窗询问）；"our" = 内置下载器；否则为应用包名 */
    const val KEY_DEFAULT_DOWNLOADER = "default_downloader"

    fun getDefaultDownloader(context: Context): String =
        sp(context).getString(KEY_DEFAULT_DOWNLOADER, "") ?: ""

    fun setDefaultDownloader(context: Context, value: String) {
        sp(context).edit().putString(KEY_DEFAULT_DOWNLOADER, value).apply()
    }

    fun removeHidden(context: Context, packageName: String) {
        synchronized(setLock) {
            setHiddenSet(context, getHiddenSet(context) - packageName)
        }
    }

    fun toggleStick(context: Context, packageName: String): Boolean {
        synchronized(setLock) {
            val set = getStickSet(context).toMutableSet()
            val added = if (packageName in set) {
                set.remove(packageName)
                false
            } else {
                set.add(packageName)
                true
            }
            setStickSet(context, set)
            return added
        }
    }

    // ---- 排序方式（使用情况 / 手动） ----

    const val KEY_SORT_MODE = "sort_mode"
    const val SORT_USAGE = "usage"
    const val SORT_MANUAL = "manual"
    const val KEY_MANUAL_ORDER = "manual_order"

    /** 排序方式：默认按使用情况排序（对齐现有设计逻辑） */
    fun getSortMode(context: Context): String =
        sp(context).getString(KEY_SORT_MODE, SORT_USAGE) ?: SORT_USAGE

    fun setSortMode(context: Context, mode: String) =
        sp(context).edit().putString(KEY_SORT_MODE, mode).apply()

    /** 手动排序的包名顺序（逗号分隔）；空表示尚未初始化 */
    fun getManualOrder(context: Context): List<String> =
        (sp(context).getString(KEY_MANUAL_ORDER, "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }

    fun setManualOrder(context: Context, order: List<String>) =
        sp(context).edit().putString(KEY_MANUAL_ORDER, order.joinToString(",")).apply()

    // ---- 弹窗布局（列表 / 网格） ----

    fun getLayoutMode(context: Context): String =
        sp(context).getString(KEY_LAYOUT_MODE, LAYOUT_LIST) ?: LAYOUT_LIST

    fun setLayoutMode(context: Context, mode: String) =
        sp(context).edit().putString(KEY_LAYOUT_MODE, mode).apply()

    fun isGridMode(context: Context): Boolean = getLayoutMode(context) == LAYOUT_GRID

    // ---- 下载器（对标 LinkSheet 启用下载器） ----

    fun isDownloaderEnabled(context: Context): Boolean =
        sp(context).getBoolean(KEY_ENABLE_DOWNLOADER, false)

    fun setDownloaderEnabled(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_ENABLE_DOWNLOADER, value).apply()

    // ---- 使用统计 / 最近使用（候选排序用，对位 LinkSheet 的 "usage stats & last used"） ----

    /** 记录一次打开：次数 +1，并刷新最近使用时间（读-改-写持锁，连开多个链接不丢计数） */
    fun recordUsage(context: Context, packageName: String) {
        if (packageName.isEmpty()) return
        val sp = sp(context)
        synchronized(setLock) {
            val count = sp.getInt(USAGE_COUNT_PREFIX + packageName, 0) + 1
            sp.edit()
                .putInt(USAGE_COUNT_PREFIX + packageName, count)
                .putLong(USAGE_LAST_PREFIX + packageName, System.currentTimeMillis())
                .apply()
        }
    }

    fun usageCount(context: Context, packageName: String): Int =
        sp(context).getInt(USAGE_COUNT_PREFIX + packageName, 0)

    fun lastUsed(context: Context, packageName: String): Long =
        sp(context).getLong(USAGE_LAST_PREFIX + packageName, 0L)

    // ---- 始终显示包名 ----

    fun isAlwaysShowPackageName(context: Context): Boolean =
        sp(context).getBoolean(KEY_ALWAYS_SHOW_PACKAGE, false)

    fun setAlwaysShowPackageName(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_ALWAYS_SHOW_PACKAGE, value).apply()

    // ---- 使用情况访问权限行「忽略」 ----
    // 用户在未授权时点了行尾的【忽略】，则整行永久隐藏（即使之后撤销授权也不再提示）。

    const val KEY_USAGE_ACCESS_DISMISSED = "usage_access_dismissed"

    fun isUsageAccessDismissed(context: Context): Boolean =
        sp(context).getBoolean(KEY_USAGE_ACCESS_DISMISSED, false)

    fun setUsageAccessDismissed(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_USAGE_ACCESS_DISMISSED, value).apply()
}
