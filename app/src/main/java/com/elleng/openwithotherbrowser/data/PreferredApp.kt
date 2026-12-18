package com.elleng.openwithotherbrowser.data

/**
 * 解析出的「首选 App」（对应 chenmc 的 v0.a）。
 *
 * @param packageName 首选包名；空串表示没有首选
 * @param type        匹配来源
 */
data class PreferredApp(
    val packageName: String,
    val type: Int
) {
    /** 是否存在可用的首选 App */
    fun isValid(): Boolean = packageName.isNotEmpty()

    companion object {
        /** 默认浏览器 */
        const val TYPE_DEFAULT = 0
        /** 该 App 在隐藏名单里 */
        const val TYPE_HIDDEN = 1
        /** 命中了域名自定义规则 */
        const val TYPE_CUSTOM = 2
        /** 命中了系统已验证域名规则（App Links 验证，且主开关开启、该条启用） */
        const val TYPE_VERIFIED = 3
    }
}
