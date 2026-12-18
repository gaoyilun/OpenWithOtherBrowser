package com.elleng.openwithotherbrowser

import android.app.Application
import android.os.Looper
import android.util.Log
import com.elleng.openwithotherbrowser.core.VerifiedHandlers
import com.elleng.openwithotherbrowser.data.BackupManager
import com.elleng.openwithotherbrowser.data.RuleStore
import com.elleng.openwithotherbrowser.update.UpdateDownloader
import com.google.android.material.color.DynamicColors

/**
 * Application 入口：注入 Material You 动态取色，并在进程启动时同步一次系统已验证域名。
 *
 * DynamicColors.applyToActivitiesIfAvailable 会在每个 Activity 创建时把系统壁纸
 * 提取的配色（Android 12+）覆盖到 MD3 语义色上；不支持动态取色的设备自动回落
 * 到 Material 3 基线调色板，因此布局里不要再写死颜色值。
 */
class OpenWithApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        syncVerifiedRules()
        scheduleUpdateCleanup()
    }

    /**
     * 更新包清理：主线程空闲后才跑，不占用冷启动路径。
     *
     * 判据在 UpdateDownloader.cleanupStale 里：APK 版本号 ≤ 当前版本说明更新已生效
     * （自更新提交后进程被杀，下次冷启动运行的已经是新版本），删除；仍高于当前版本
     * 说明用户尚未装上，保留。冷启动阶段不可能有下载在进行，.part 可一并清理。
     */
    private fun scheduleUpdateCleanup() {
        Looper.getMainLooper().queue.addIdleHandler {
            Thread {
                runCatching { UpdateDownloader.cleanupStale(this@OpenWithApp) }
                    .onFailure { Log.w("OpenWithApp", "更新包清理失败", it) }
            }.apply {
                name = "update-cleanup"
                isDaemon = true
            }.start()
            false // 一次性，不常驻
        }
    }

    /**
     * 进程启动时把「系统已验证域名」同步进本地库（verified_rules）。
     *
     * 目的：让解析链路（[com.elleng.openwithotherbrowser.core.PreferredResolver]）与
     * 「域名规则」页的「系统已验证」Tab 在用户从没打开过该页时也已有数据。
     *
     * 细节：
     * - 全程在后台线程、静默失败（runCatching），不阻塞也不影响冷启动；
     * - 同步会**保留**用户在 Tab 内做的启用态 / 目标 App 改写（见 RuleStore.syncVerified）。
     */
    private fun syncVerifiedRules() {
        val ctx = this
        Thread {
            // 整个线程体（含 isSupported 判断）都在 runCatching 内：
            // 子线程的未捕获异常会直接杀进程（审查 P3）
            runCatching {
                // 先重放可能中断的备份还原，再同步系统已验证域名，避免两者并发写 verified_rules。
                BackupManager.recoverPendingRestore(ctx)
                if (VerifiedHandlers.isSupported()) {
                    RuleStore(ctx).syncVerified(VerifiedHandlers.getVerifiedEntries(ctx))
                }
            }
        }.apply {
            name = "sync-verified-rules"
            isDaemon = true
        }.start()
    }
}
