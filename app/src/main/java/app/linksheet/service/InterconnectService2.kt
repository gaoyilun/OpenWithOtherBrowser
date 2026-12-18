package app.linksheet.service

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.RuleStore
import com.elleng.openwithotherbrowser.ui.SelectDomainsConfirmationActivity
import fe.linksheet.interconnect.IDomainSelectionResultCallback
import fe.linksheet.interconnect.StringParceledListSlice

/**
 * Interconnect 服务。
 *
 * 类名沿用 LinkSheet 的 app.linksheet.service.InterconnectService2，
 * AIDL 描述符沿用 fe.linksheet.interconnect.ILinkSheetService，
 * 使按 LinkSheet 习惯编写的客户端无需改动即可绑定。
 *
 * 与官方完全对齐：
 *  - 受 com.elleng.openwithotherbrowser.permission.INTERCONNECT 保护（protectionLevel=normal）；
 *  - 前台服务（foregroundServiceType=specialUse）：官方客户端 LinkSheetConnector 用
 *    startForegroundService 启动，必须在 5s 内 startForeground，否则调用方 ANR；
 *  - 通过 EXTRA_MESSENGER 在域名选择对话框结束时 stopForeground，通知仅短暂出现、非常驻。
 */
class InterconnectService2 : Service(), InterconnectHandler {

    private lateinit var store: RuleStore

    private val handler = Handler(Looper.getMainLooper()) { msg: Message ->
        if (msg.what == SelectDomainsConfirmationActivity.MSG_CHOOSER_FINISHED) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            true
        } else {
            false
        }
    }
    private val messenger = Messenger(handler)

    override fun onCreate() {
        super.onCreate()
        store = RuleStore(this)
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_interconnect_description))
            .setSmallIcon(R.drawable.ic_notification)
            .build()
        // API 34+ 要求 specialUse 前台服务在 startForeground 时显式声明类型，
        // 否则会抛异常 / 无法拉起。ServiceCompat 会根据系统版本自动降级。
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun createNotificationChannel() {
        val nm = NotificationManagerCompat.from(this)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(getString(R.string.notification__channel_interconnect_name))
                .setDescription(getString(R.string.notification__channel_interconnect_description))
                .build()
        )
    }

    override fun onBind(intent: Intent): IBinder = InterconnectImpl(this, this)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 显式声明 NOT_STICKY（审查 P2）：服务被意外杀掉后系统不再自动重建，
        // 重建只会带来一个空转的前台通知；下次绑定/启动时由客户端重新拉起。
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // onUnbind 只在最后一个绑定客户端离开时回调；同时清掉 startForegroundService
        // 留下的 started 状态，避免服务在无客户端时继续存活（审查 P2-14）。
        stopSelf()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // ------------------------------------------------------- InterconnectHandler

    override fun verifyCaller(packageName: String) {
        val calling = packageManager.getPackagesForUid(Binder.getCallingUid())
        if (calling == null || !calling.contains(packageName)) {
            throw IllegalAccessException("Calling package is not $packageName!")
        }
    }

    override fun getSelectedDomains(packageName: String): StringParceledListSlice {
        return StringParceledListSlice(store.byPackage(packageName).map { it.domain })
    }

    override fun startDomainSelection(
        packageName: String,
        componentName: ComponentName,
        domains: StringParceledListSlice,
        callback: IDomainSelectionResultCallback?
    ) {
        // 后台起 Activity 在部分 ROM 受限会抛异常（审查 P2）：runCatching 兜底，
        // 至少不因启动失败把 binder 调用方带回崩溃
        runCatching {
            SelectDomainsConfirmationActivity.start(
                this, packageName, componentName, domains, messenger, callback
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "foreground_service"
        private const val NOTIF_ID = 100
    }
}
