package com.elleng.openwithotherbrowser.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.data.RuleStore
import fe.linksheet.interconnect.IDomainSelectionResultCallback
import fe.linksheet.interconnect.StringParceledListSlice
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interconnect selectDomains 拉起的域名确认页。
 *
 * 对位 LinkSheet 的 fe.linksheet.activity.SelectDomainsConfirmationActivity：
 * 第三方 App 通过 ILinkSheetService 请求「让用户确认由我负责哪些域名」，
 * 用户确认后写进本 App 的域名规则库，并通过 AIDL 回调告知结果。
 *
 * 注意：从 Service 启动 Activity 在 Android 10+ 受后台启动限制约束。
 * 本页沿用 LinkSheet 的做法（NEW_TASK + MULTIPLE_TASK），
 * 实际效果需在真机上验证（LinkSheet 自身也走同一路径）。
 */
class SelectDomainsConfirmationActivity : AppCompatActivity() {

    private var messenger: Messenger? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val callingPackage = intent.getStringExtra(EXTRA_CALLING_PACKAGE)
        val domains = intent.parcelable<StringParceledListSlice>(EXTRA_DOMAINS)?.getList().orEmpty()
        val callback = intent.getBundleExtra(EXTRA_CALLBACK)
            ?.getBinder(EXTRA_CALLBACK)
            ?.let { IDomainSelectionResultCallback.Stub.asInterface(it) }
        messenger = intent.parcelable<Messenger>(EXTRA_MESSENGER)

        if (callingPackage.isNullOrEmpty() || domains.isEmpty()) {
            finishWith(callback, null)
            return
        }

        // 只需要名称：用 labelOf 避免主线程图标解码（审查 P1#1）
        val appLabel = AppResolver.labelOf(this, callingPackage) ?: callingPackage
        val checked = BooleanArray(domains.size) { true }

        MaterialAlertDialogBuilder(this)
            .setTitle(appLabel)
            .setMultiChoiceItems(domains.toTypedArray(), checked) { _, _, _ -> Unit }
            .setNegativeButton(R.string.cancel) { _, _ -> finishWith(callback, false) }
            .setPositiveButton(R.string.ok) { _, _ ->
                // 全删全插事务放 IO；写完再回主线程做 AIDL 回调与 finish（审查 P1#2）
                lifecycleScope.launch(Dispatchers.IO) {
                    saveRules(callingPackage, domains, checked)
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        finishWith(callback, true)
                    }
                }
            }
            .setOnCancelListener { finishWith(callback, false) }
            .show()
    }

    private fun saveRules(packageName: String, domains: List<String>, checked: BooleanArray) {
        val store = RuleStore(this)
        val confirmed = domains.filterIndexed { i, _ -> checked[i] }
        // 该包的旧规则整体替换为用户确认后的集合（事务内先删后插，避免半份数据）
        store.replaceForPackage(packageName, confirmed)
    }

    private fun finishWith(callback: IDomainSelectionResultCallback?, confirmed: Boolean?) {
        if (callback != null) {
            runCatching {
                if (confirmed == true) callback.onDomainSelectionConfirmed()
                else callback.onDomainSelectionCancelled()
            }
        }
        finish()
        // 通知前台服务撤掉通知（非常驻，仅在域名选择期间出现）。
        // ⚠️ 必须捕获 RemoteException：对端 Service 已死亡时 send() 会抛
        // RemoteException，finish() 后裸调用即崩溃（审查 P0#4）。
        runCatching {
            messenger?.send(Message.obtain().apply { what = MSG_CHOOSER_FINISHED })
        }
    }

    private inline fun <reified T : android.os.Parcelable> Intent.parcelable(key: String): T? {
        return if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(key, T::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(key) as? T
        }
    }

    companion object {
        const val ACTION_CONFIRM = "com.elleng.openwithotherbrowser.action.CONFIRM_SELECTION"
        const val EXTRA_CALLING_PACKAGE = "calling_package"
        const val EXTRA_CALLING_COMPONENT = "calling_component"
        const val EXTRA_DOMAINS = "domains"
        const val EXTRA_CALLBACK = "callback"
        const val EXTRA_MESSENGER = "messenger"
        const val MSG_CHOOSER_FINISHED = 1

        fun start(
            context: Context,
            callingPackage: String,
            componentName: ComponentName,
            domains: StringParceledListSlice,
            messenger: Messenger,
            callback: IDomainSelectionResultCallback? = null
        ) {
            val intent = Intent(context, SelectDomainsConfirmationActivity::class.java).apply {
                action = ACTION_CONFIRM
                putExtra(EXTRA_CALLING_PACKAGE, callingPackage)
                putExtra(EXTRA_CALLING_COMPONENT, componentName)
                putExtra(EXTRA_DOMAINS, domains)
                putExtra(
                    EXTRA_CALLBACK,
                    Bundle().apply { putBinder(EXTRA_CALLBACK, callback?.asBinder()) }
                )
                putExtra(EXTRA_MESSENGER, messenger)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
            context.startActivity(intent)
        }
    }
}
