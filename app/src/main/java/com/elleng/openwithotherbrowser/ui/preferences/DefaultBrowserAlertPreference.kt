package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.elleng.openwithotherbrowser.core.DefaultBrowserHelper
import com.elleng.openwithotherbrowser.R

/**
 * 「未设为默认浏览器」提示条（首选项形态）。
 *
 * 作为设置列表的第一项随页面一起滚动（不再固定在标题下方）。
 * 整张卡片与按钮都可点，均拉起系统「默认浏览器」设置。
 */
class DefaultBrowserAlertPreference : Preference {

    constructor(context: Context) : super(context)
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) :
        super(context, attrs, defStyleAttr)
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int, defStyleRes: Int) :
        super(context, attrs, defStyleAttr, defStyleRes)

    init {
        layoutResource = R.layout.pref_default_browser_alert
        isSelectable = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val action = {
            (context as? android.app.Activity)?.let {
                DefaultBrowserHelper.openDefaultBrowserSettings(it)
            }
        }
        (holder.findViewById(R.id.alertCard) as? View)?.setOnClickListener { action() }
        (holder.findViewById(R.id.alertButton) as? View)?.setOnClickListener { action() }
    }
}
