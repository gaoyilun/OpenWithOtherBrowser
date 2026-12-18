package com.elleng.openwithotherbrowser.core

import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast

/**
 * 默认浏览器相关：判断本应用是否已被设为系统默认浏览器，并跳转系统设置去设置。
 *
 * 判断口径与系统一致：
 * - Android 10+ 用 RoleManager 的 ROLE_BROWSER（系统「默认浏览器」角色的唯一真相）；
 * - 更早版本没有角色概念，退回「http 链接的默认处理者是不是自己」。
 *
 * 跳转沿用 LinkSheet 的做法：优先直接请求浏览器角色（系统弹出默认浏览器选择弹窗），
 * 拿不到角色时退回应用级「默认打开」设置页，再退回默认应用总入口。
 */
object DefaultBrowserHelper {

    /** 请求角色用的 requestCode（Activity 返回后靠 onResume 刷新即可，无需结果回调） */
    const val REQUEST_BROWSER_ROLE = 1001

    /**
     * 本应用是否为系统默认浏览器。
     *
     * 检测口径以「直接解析 http 链接的默认 VIEW 处理者是不是自己」为主——
     * 这正是用户点开链接时系统实际会交给谁，与 LinkSheet 的
     * `IntentHandler.isSelfDefaultBrowser()` 一致。
     *
     * 辅以 RoleManager 角色校验（审查 #24）：在「唯一候选应用」的设备上，
     * `resolveActivity(MATCH_DEFAULT_ONLY)` 即使从未显式设置默认，也可能
     * 因唯一匹配直接返回本应用，造成误报。API 29+ 且系统提供浏览器角色时，
     * 以 `isRoleHeld(ROLE_BROWSER)` 的结果为准；角色 API 不可用时退回意图解析。
     * 之所以不全依赖 RoleManager：在部分定制 ROM（如 HyperOS）上，
     * 角色持有者与「实际处理 http VIEW 的默认应用」并非同一概念。
     */
    fun isDefaultBrowser(context: Context): Boolean {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_VIEW, Uri.fromParts("http", "", ""))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val resolved = runCatching {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val pkg = resolved?.activityInfo?.packageName
        if (pkg != context.packageName) return false

        // 意图解析命中了自己：再排除「唯一候选被自动选中」的误报
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null &&
                runCatching { roleManager.isRoleAvailable(RoleManager.ROLE_BROWSER) }.getOrDefault(false)
            ) {
                return runCatching { roleManager.isRoleHeld(RoleManager.ROLE_BROWSER) }.getOrDefault(false)
            }
        }
        return true
    }

    /**
     * 打开系统「默认浏览器」设置。
     *
     * 顺序：浏览器角色请求 → 应用级「默认打开」页（LinkSheet 同款）→ 默认应用总入口。
     */
    fun openDefaultBrowserSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = activity.getSystemService(RoleManager::class.java)
            if (roleManager != null &&
                runCatching { roleManager.isRoleAvailable(RoleManager.ROLE_BROWSER) }
                    .getOrDefault(false)
            ) {
                val request = roleManager.createRequestRoleIntent(RoleManager.ROLE_BROWSER)
                if (startQuietly(activity, request, forResult = true)) return
            }
        }
        // 应用级「默认打开」页：能精确落到本应用
        val appDefault = Intent(
            Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
            Uri.parse("package:${activity.packageName}")
        )
        if (startQuietly(activity, appDefault)) return
        // 最后兜底：默认应用总入口
        startQuietly(activity, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
    }

    private fun startQuietly(activity: Activity, intent: Intent, forResult: Boolean = false): Boolean {
        return runCatching {
            if (forResult) {
                activity.startActivityForResult(intent, REQUEST_BROWSER_ROLE)
            } else {
                activity.startActivity(intent)
            }
            true
        }.getOrElse {
            // 某些定制系统没有对应设置页，逐个降级尝试，全部失败才提示
            if (intent.action == Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS) {
                Toast.makeText(
                    activity,
                    activity.getString(com.elleng.openwithotherbrowser.R.string.default_browser_settings_unavailable),
                    Toast.LENGTH_SHORT
                ).show()
            }
            false
        }
    }
}
