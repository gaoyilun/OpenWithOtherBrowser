package com.elleng.openwithotherbrowser.core

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process

/**
 * 系统使用情况统计（对位 LinkSheet 的 usage stats 排序）。
 *
 * 需要「使用情况访问」权限（PACKAGE_USAGE_STATS，属于 appop 特殊权限，
 * 安装时不自动授予，须用户在 设置 → 特殊应用权限 → 使用情况访问 里手动打开）。
 * 未授权时各方法安全降级：hasPermission=false、query 返回空，调用方回退到本地记录。
 */
object UsageStatsHelper {

    /** lastUsed：最近一次使用时间；foregroundTime：窗口内前台累计时长（用作「频率」） */
    data class Stat(val lastUsed: Long, val foregroundTime: Long)

    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        return try {
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 查询最近 [days] 天各包的使用情况，按包名聚合成 Map。
     * 无权限 / 查询失败时返回空 Map（调用方据此回退）。
     *
     * 窗口边缘的「整日桶」会把窗口外的前台时长也计入（INTERVAL_DAILY 按天分桶，
     * 首尾桶常不完整），按「桶与窗口的重叠比例」加权折算，避免窗口边缘高估（审查 P2）。
     */
    fun query(context: Context, days: Int = 30): Map<String, Stat> {
        if (!hasPermission(context)) return emptyMap()
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return emptyMap()
        val end = System.currentTimeMillis()
        val begin = end - days * 24L * 60L * 60L * 1000L
        val stats = runCatching {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, begin, end)
        }.getOrNull() ?: return emptyMap()

        val map = HashMap<String, Stat>()
        for (s in stats) {
            val pkg = s.packageName?.takeIf { it.isNotEmpty() } ?: continue
            val prev = map[pkg]
            map[pkg] = Stat(
                lastUsed = maxOf(prev?.lastUsed ?: 0L, s.lastTimeUsed),
                foregroundTime = (prev?.foregroundTime ?: 0L) + scaledForegroundTime(s, begin, end)
            )
        }
        return map
    }

    /** 桶与窗口的重叠比例折算前台时长：完整在窗口内的桶不折算，边缘桶按比例缩 */
    private fun scaledForegroundTime(
        s: android.app.usage.UsageStats, begin: Long, end: Long
    ): Long {
        val bucketStart = s.firstTimeStamp
        val bucketEnd = s.lastTimeStamp
        if (bucketStart >= begin && bucketEnd <= end) return s.totalTimeInForeground
        val bucketSpan = bucketEnd - bucketStart
        if (bucketSpan <= 0) return s.totalTimeInForeground
        val overlap = (minOf(bucketEnd, end) - maxOf(bucketStart, begin)).coerceIn(0, bucketSpan)
        return (s.totalTimeInForeground * overlap / bucketSpan)
    }
}
