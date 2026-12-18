package app.linksheet.service

import android.content.ComponentName
import android.content.Context
import fe.linksheet.interconnect.IDomainSelectionResultCallback
import fe.linksheet.interconnect.ILinkSheetService
import fe.linksheet.interconnect.ISelectedDomainsCallback
import fe.linksheet.interconnect.StringParceledListSlice

interface InterconnectHandler {
    fun verifyCaller(packageName: String)
    fun getSelectedDomains(packageName: String): StringParceledListSlice
    fun startDomainSelection(
        packageName: String,
        componentName: ComponentName,
        domains: StringParceledListSlice,
        callback: IDomainSelectionResultCallback?
    )
}

/**
 * LinkSheet Interconnect 的 AIDL 实现，方法签名与 LinkSheet 官方实现一致：
 *   getSelectedDomainsAsync / selectDomains / selectDomainsWithCallback
 */
class InterconnectImpl(
    private val context: Context,
    private val handler: InterconnectHandler
) : ILinkSheetService.Stub() {

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun getSelectedDomainsAsync(packageName: String, callback: ISelectedDomainsCallback) {
        handler.verifyCaller(packageName)
        val domains = handler.getSelectedDomains(packageName)
        mainHandler.post {
            runCatching { callback.onSelectedDomainsRetrieved(domains) }
        }
    }

    override fun selectDomains(
        packageName: String,
        domains: StringParceledListSlice,
        componentName: ComponentName
    ) {
        handler.verifyCaller(packageName)
        // componentName 的宿主包也必须属于调用方 uid（审查 #30）：
        // 只校验 packageName 时，恶意调用方可传任意第三方组件，
        // 诱使确认页把「该第三方 App 名下」的规则展示/写库替它完成。
        componentName?.let { handler.verifyCaller(it.packageName) }
        handler.startDomainSelection(packageName, componentName, domains, null)
    }

    override fun selectDomainsWithCallback(
        packageName: String,
        domains: StringParceledListSlice,
        componentName: ComponentName,
        callback: IDomainSelectionResultCallback
    ) {
        handler.verifyCaller(packageName)
        componentName?.let { handler.verifyCaller(it.packageName) }
        handler.startDomainSelection(packageName, componentName, domains, callback)
    }
}
