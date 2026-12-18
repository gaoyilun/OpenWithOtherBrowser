package com.elleng.openwithotherbrowser.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.elleng.openwithotherbrowser.data.AppInfo

/**
 * 候选 App 查询（对应 chenmc 的 b1.a）。
 */
object AppResolver {

    private const val DEFAULT_BROWSER_PROBE = "http://"

    /** 浏览器 http(s) filter 最常见的 MIME 约束，逐个探测以覆盖 Via/Quetta 这类浏览器 */
    private val PROBE_MIME_TYPES = listOf(
        "text/html",
        "text/plain",
        "application/xhtml+xml",
        "application/vnd.wap.xhtml+xml",
        "multipart/related"
    )

    /**
     * 查询能处理该 Intent 的全部 App。
     *
     * 与 chenmc 一致：使用 MATCH_DEFAULT_ONLY，只保留 exported 的 Activity，
     * 且排除自身（chenmc 的 z2=false 分支）。
     */
    fun resolve(
        context: Context,
        intent: Intent,
        includeSelf: Boolean = false,
        /** 是否解码应用图标。仅探测"有没有候选 App"时传 false，避免无意义的 loadIcon 开销（审查 P1#3） */
        loadGraphics: Boolean = true
    ): List<AppInfo> {
        val pm = context.packageManager
        val self = context.packageName
        // 按包名去重（同一 App 可能被多个变体命中），保留首次命中的变体
        val result = LinkedHashMap<String, AppInfo>()

        fun runQuery(i: Intent) {
            @Suppress("DEPRECATION")
            // 【关键】必须用 MATCH_ALL(0x20000=131072)，不能用 MATCH_DEFAULT_ONLY(0x10000=65536)。
            // chenmc 反编译里写死的 131072 就是 MATCH_ALL（其 d() 中 "SDK_INT>=23 ? 131072 : 0"
            // 正是 MATCH_ALL 的经典写法）。Android M(23) 起 flags=0 等价于 DEFAULT_ONLY，
            // 要拿到全部匹配项（含未声明 CATEGORY_DEFAULT 的浏览器）必须显式传 MATCH_ALL。
            // 之前误用 MATCH_DEFAULT_ONLY 导致只能看到极少数 App（实测 2 vs chenmc 12）。
            val candidates = if (android.os.Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(
                    i,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                pm.queryIntentActivities(i, PackageManager.MATCH_ALL)
            }

            for (info in candidates) {
                val activity = info.activityInfo ?: continue
                if (!activity.exported) continue
                if (!includeSelf && activity.packageName == self) continue
                if (result.containsKey(activity.packageName)) continue
                result[activity.packageName] = AppInfo(
                    packageName = activity.packageName,
                    label = info.loadLabel(pm).toString(),
                    icon = if (loadGraphics) info.loadIcon(pm) else null,
                    mimeType = i.type
                )
            }
        }

        // 1) 纯 URI 查询：命中 Chrome/Edge/LinkSheet 这类不带 MIME 约束的 filter
        runQuery(intent)

        // 2) 带 MIME 的查询：命中 Via/Quetta 这类「http(s) filter 带 text/html 约束」的浏览器。
        //    IntentFilter 规则：filter 声明了 type 时，Intent 必须给出匹配的 type，否则不匹配。
        //    仅对 http/https 探测（审查 P2）：ftp / 自定义 scheme 没有浏览器按 MIME
        //    过滤网页，5 次探测查询全是空转。
        val uri = intent.data
        val scheme = uri?.scheme
        val isWebLink = uri != null && intent.type == null &&
            (scheme == null || scheme.equals("http", true) || scheme.equals("https", true))
        if (isWebLink) {
            for (type in PROBE_MIME_TYPES) {
                runQuery(Intent(intent).setDataAndType(uri, type))
            }
        }

        return result.values.toList()
    }

    /** 列出所有浏览器（用于设置页的默认浏览器选择） */
    fun browsers(context: Context, includeSelf: Boolean = false): List<AppInfo> =
        resolve(context, Intent(Intent.ACTION_VIEW, Uri.parse(DEFAULT_BROWSER_PROBE)), includeSelf)

    /**
     * 全部「能处理链接」的 App（对标微信「在浏览器中打开」的候选全集）：
     * 浏览器 + 酷安 / 知乎这类**非浏览器深链 App**。
     *
     * 枚举策略（规避 Android 15 对 @hide 字段 `intentFilters` 的反射封锁）：
     * - (a) VIEW + BROWSABLE + http/https **空 host** 查询（MATCH_ALL）：覆盖浏览器与少数带
     *      catch-all http filter 的 App。注意空 host 查询「只命中无 host 约束的 filter」，
     *      所以酷安这种把 host 钉死成 `coolapk.com` 的 App 在这里捞不到。
     * - (b) API 34+：把「系统已验证 / 用户已选中域名」的包也纳入（见
     *      [VerifiedHandlers.verifiedHandlerPackages]）。酷安就在这里被补回来——
     *      它的 coolapk.com 域是系统 VERIFIED 的，因此算作链接处理程序。
     *
     * 用于：规则目标选择页、已验证导入页的候选池。
     */
    fun linkHandlers(context: Context): List<AppInfo> {
        val pm = context.packageManager
        val self = context.packageName
        val result = LinkedHashMap<String, AppInfo>()

        // (a) catch-all 候选（浏览器 + 少量 catch-all 深链 App）
        for (scheme in arrayOf("http", "https")) {
            val intent = Intent(Intent.ACTION_VIEW)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setData(Uri.parse("$scheme://"))
            val candidates = if (android.os.Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            }
            for (info in candidates) {
                val activity = info.activityInfo ?: continue
                if (!activity.exported) continue
                if (activity.packageName == self) continue
                if (result.containsKey(activity.packageName)) continue
                result[activity.packageName] = AppInfo(
                    packageName = activity.packageName,
                    label = info.loadLabel(pm).toString(),
                    icon = info.loadIcon(pm)
                )
            }
        }

        // (b) 已验证 / 已选中域名的包（API 34+，含酷安这类 host 钉死型深链 App）
        for (pkg in VerifiedHandlers.verifiedHandlerPackages(context)) {
            if (pkg == self || result.containsKey(pkg)) continue
            byPackage(context, pkg)?.let { result[pkg] = it }
        }

        return result.values.sortedBy { it.label.lowercase() }.toList()
    }

    /**
     * 只取应用名称（不加载图标）。用于「更多应用」里的隐藏应用排序 / 已卸载过滤：
     * 逐个 `loadIcon` 太贵，而这里只需要名字；包名解析不到（已卸载）时返回 null。
     */
    fun labelOf(context: Context, packageName: String): String? = try {
        val pm = context.packageManager
        val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, 0)
        }
        pm.getApplicationLabel(info).toString()
    } catch (e: Exception) {
        null
    }

    /** 按包名查询单个 App 信息，用于展示已配置的规则目标 App */
    fun byPackage(context: Context, packageName: String): AppInfo? {
        if (packageName.isEmpty()) return null
        return try {
            @Suppress("DEPRECATION")
            val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                context.packageManager.getPackageInfo(packageName, 0)
            }
            val appInfo = info.applicationInfo ?: return null
            AppInfo(
                packageName = packageName,
                label = appInfo.loadLabel(context.packageManager).toString(),
                icon = appInfo.loadIcon(context.packageManager)
            )
        } catch (e: PackageManager.NameNotFoundException) {
            // 包对本 UID 不可见（Android 11+ 可见性过滤，或被系统「隐藏应用」屏蔽）时，
            // 调用方只能退回显示包名 —— 规则页因此可能只看到 com.xxx 而不是应用名。
            null
        }
    }

    /** 该包能否处理这个 URL（chenmc 用它做首选 App 的最后一道校验） */
    fun canHandle(context: Context, packageName: String, url: String): Boolean {
        if (packageName.isEmpty()) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(packageName)
        // 只需判断"有无候选"，跳过图标解码（审查 P1#3）
        return resolve(context, intent, includeSelf = true, loadGraphics = false).isNotEmpty()
    }
}
