package com.elleng.openwithotherbrowser.update

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.widget.Toast
import androidx.preference.Preference
import com.elleng.openwithotherbrowser.BuildConfig
import com.elleng.openwithotherbrowser.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * 自动 / 手动更新检查的编排（移植自 adbSwitch 的 UpdateCheckDelegate）。
 *
 * 设置页已接线：关于弹窗「检查更新」常驻调用 [manualCheck]；[checkOnStart] 在
 * 设置页初始化时调用。当前通道未激活（UpdateConfig.ENABLED=false），两者都不发请求。
 *
 * 关键约束：
 * - 后台只用 application context，不持 Activity 强引用跑网络；
 * - 回主线程前校验 Activity 存活；inFlight/Job 去重，避免连点叠出多个弹窗；
 * - 自动检查在主线程空闲时才发起，弱提示（一次性 Toast + 关于行「可更新」）；
 * - 检查失败不写节流时间戳，下次启动重试。
 */
class UpdateCheckDelegate(activity: Activity) {
    private val app = activity.applicationContext
    private val activityRef = WeakReference(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    /** 设置页「关于」行；未绑定时摘要刷新静默跳过。 */
    private var aboutPref: Preference? = null

    fun bindAboutPref(pref: Preference?) {
        aboutPref = pref
    }

    /** 启动后自动检测（3 天节流，最低优先级）。未激活时直接返回。 */
    fun checkOnStart() {
        if (!UpdateChecker.isActive() || !UpdateChecker.shouldCheck(app)) return
        Looper.getMainLooper().queue.addIdleHandler {
            checkInternal(auto = true)
            false // 一次性，不常驻
        }
    }

    /** 关于弹窗里的手动检查入口；功能未激活时仍提示「尚未配置」。 */
    fun manualCheck() {
        if (!UpdateChecker.isActive()) {
            Toast.makeText(app, R.string.update_not_configured, Toast.LENGTH_SHORT).show()
            return
        }
        checkInternal(auto = false)
    }

    private fun checkInternal(auto: Boolean) {
        if (job?.isActive == true) return // 上一次检查还在跑，不叠加线程与弹窗
        if (!auto) Toast.makeText(app, R.string.update_checking, Toast.LENGTH_SHORT).show()
        job = scope.launch {
            val info = runCatching {
                UpdateChecker.check(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)
            }.getOrNull()
            // 宿主销毁 / release() 取消协程后，网络结果也不能再提示或弹窗
            if (!isActive) return@launch

            if (info != null) {
                // 只有成功拿到结果才写节流时间戳
                UpdateChecker.markChecked(app)
                if (info.hasUpdate) {
                    UpdateChecker.saveLatestKnown(app, info.versionCode, info.versionName)
                    // 同一版本只提示一次
                    if (info.versionCode != UpdateChecker.toastedVersion(app)) {
                        Toast.makeText(
                            app,
                            app.getString(R.string.update_toast_new, info.versionName),
                            Toast.LENGTH_LONG
                        ).show()
                        UpdateChecker.markToasted(app, info.versionCode)
                    }
                }
            }
            refreshAboutSummary()

            if (auto) return@launch // 自动检查只做弱提示，绝不弹窗
            val host = activityRef.get() ?: return@launch
            if (host.isDestroyed) return@launch
            when {
                info == null -> Toast.makeText(
                    host, R.string.update_check_failed, Toast.LENGTH_SHORT
                ).show()
                !info.hasUpdate -> Toast.makeText(
                    host, R.string.update_already_latest, Toast.LENGTH_SHORT
                ).show()
                else -> UpdateDialog.show(host, info, object : UpdateDialog.Listener {
                    override fun onOpenUrl(url: String) = openExternalUrl(host, url)
                })
            }
        }
    }

    /** 关于行默认显示当前版本；已知有新版时追加「可更新」。 */
    fun refreshAboutSummary() {
        val pref = aboutPref ?: return
        val current = BuildConfig.VERSION_NAME
        pref.summary = if (UpdateChecker.hasKnownUpdate(app, BuildConfig.VERSION_CODE)) {
            val latest = UpdateChecker.getLatestVersionName(app).ifBlank {
                UpdateChecker.getLatestVersionCode(app).toString()
            }
            app.getString(R.string.about_summary_update, current, latest)
        } else {
            current
        }
    }

    private fun openExternalUrl(host: Activity, url: String) {
        if (url.isBlank()) return
        try {
            host.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            Toast.makeText(host, R.string.update_check_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** 宿主销毁时释放协程，避免残留任务。 */
    fun release() {
        scope.cancel()
    }
}
