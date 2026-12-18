package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.util.AttributeSet
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.elleng.openwithotherbrowser.R

/**
 * 「使用情况访问权限」行：右侧带一个【忽略】文字按钮。
 *
 * 整行只在「未授权」时出现（显隐由 SettingsFragment.updateUsageAccessPref 控制），
 * 行尾挂一个【忽略】，点击后永久隐藏整行（持久化 + 隐藏逻辑在 SettingsFragment 注入的回调里）。
 *
 * 【忽略】是 widget_frame 内可独立点击的 view：点击它不会触发整行 onClick
 * （打开系统授权页），因为 clickable 的子 view 会消费这次点击、不会冒泡到根 itemView。
 */
class UsageAccessPreference : Preference {

    constructor(context: Context) : super(context) { init() }
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs) { init() }
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) :
        super(context, attrs, defStyleAttr) { init() }
    constructor(
        context: Context,
        attrs: AttributeSet?,
        defStyleAttr: Int,
        defStyleRes: Int
    ) : super(context, attrs, defStyleAttr, defStyleRes) { init() }

    private fun init() {
        widgetLayoutResource = R.layout.pref_usage_ignore
    }

    /** 点击【忽略】的回调，由 SettingsFragment 注入（持久化 + 隐藏整行） */
    var onIgnore: (() -> Unit)? = null

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val button = holder.findViewById(R.id.usage_ignore_button) as? TextView
        // 先清空旧监听，避免 RecyclerView 复用时把上一次的回调带过来
        button?.setOnClickListener(null)
        button?.setOnClickListener {
            onIgnore?.invoke()
        }
    }
}
