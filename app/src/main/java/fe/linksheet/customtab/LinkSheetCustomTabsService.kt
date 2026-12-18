package fe.linksheet.customtab

import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSessionToken

/**
 * LinkSheet 的 Custom Tabs provider 服务（类名与 LinkSheet 完全一致）。
 *
 * 对位 LinkSheet 的 fe.linksheet.customtab.LinkSheetCustomTabsService。
 *
 * ## 它到底起什么作用（重要，避免误解）
 *
 * 它**不渲染任何页面**。LinkSheet 的原始实现是直接继承 android.app.Service、
 * 自己写 Binder 处理 ICustomTabsService 的各条 transaction（见
 * analysis/linksheet_out/01_get_class_source_fe.linksheet.customtab...txt），
 * 其中 warmup / newSession / mayLaunchUrl 除了打日志之外一律返回成功。
 *
 * 真正的意义在调用链：
 *
 *   1. 第三方 App 用 androidx.browser 的 CustomTabsClient 查询本机是否
 *      存在 Custom Tabs provider（bindService 到
 *      android.support.customtabs.action.CustomTabsService）。
 *   2. 查不到 provider 时，App 通常降级为普通 ACTION_VIEW；
 *      查得到，才会构造 CustomTabsIntent。
 *   3. CustomTabsIntent.launchUrl() 最终 startActivity 的仍是一个
 *      ACTION_VIEW + http(s) scheme + BROWSABLE 的 Intent（未指定 package 时），
 *      于是命中本 App 的 fe.linksheet.intent.ViewIntentHandler。
 *
 * 即：注册这个空壳服务是为了让第三方 App 愿意走 Custom Tabs 路径，
 * 而链接本身依旧由我们的选择页接住。缺少它时部分 App 会走降级分支
 * （降级分支同样能被 ViewIntentHandler 接住，但预热/预取行为会丢失）。
 *
 * 所有方法仅接受调用、不做任何事，一律返回成功，与 LinkSheet 对齐。
 *
 * 参数可空性不是随手写的，是从 browser-1.8.0 的字节码注解逐个读出来的
 * （javap -v 的 RuntimeInvisibleParameterAnnotations）：
 * 标 @NonNull 的必须声明为非空，否则 Kotlin 不承认是 override；
 * 没标注解的一律按可空处理，否则 Kotlin 插入的 Intrinsics 检查
 * 会对框架传来的 null 抛 NPE（例如 extraCommand 的 args 常常就是 null）。
 */
class LinkSheetCustomTabsService : CustomTabsService() {

    override fun warmup(flags: Long): Boolean = true

    override fun newSession(sessionToken: CustomTabsSessionToken): Boolean = true

    override fun mayLaunchUrl(
        sessionToken: CustomTabsSessionToken,
        url: Uri?,
        extras: Bundle?,
        otherLikelyBundles: List<Bundle>?
    ): Boolean = true

    override fun extraCommand(commandName: String, args: Bundle?): Bundle = Bundle()

    override fun updateVisuals(
        sessionToken: CustomTabsSessionToken,
        bundle: Bundle?
    ): Boolean = true

    override fun requestPostMessageChannel(
        sessionToken: CustomTabsSessionToken,
        postMessageOrigin: Uri
    ): Boolean = true

    override fun postMessage(
        sessionToken: CustomTabsSessionToken,
        message: String,
        extras: Bundle?
    ): Int = RESULT_SUCCESS

    override fun validateRelationship(
        sessionToken: CustomTabsSessionToken,
        relation: Int,
        origin: Uri,
        extras: Bundle?
    ): Boolean = true

    override fun receiveFile(
        sessionToken: CustomTabsSessionToken,
        uri: Uri,
        purpose: Int,
        extras: Bundle?
    ): Boolean = true
}
