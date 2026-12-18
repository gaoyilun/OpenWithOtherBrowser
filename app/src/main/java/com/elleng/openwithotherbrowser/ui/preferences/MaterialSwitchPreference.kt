package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.util.AttributeSet
import androidx.preference.PreferenceViewHolder
import androidx.preference.TwoStatePreference
import com.elleng.openwithotherbrowser.R
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * MD3 开关设置项。
 *
 * 为什么不能直接复用 androidx 的 [androidx.preference.SwitchPreference]：
 * 它的 syncSwitchView() 只对 **android.widget.Switch** 挂 OnCheckedChangeListener
 * （`instanceof Switch`），换成 MaterialSwitch 后只剩下 `setChecked()`，
 * 点击开关不会回写 preference 值。TwoStatePreference 本身不重写 onBindViewHolder，
 * 所以这里自己绑定：状态回显 + 监听 + 使能态 + 摘要（summaryOn/summaryOff）。
 *
 * 点击行为与官方一致：开关本身 clickable=false，点整行由 TwoStatePreference.onClick 翻转。
 */
class MaterialSwitchPreference : TwoStatePreference {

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
        layoutResource = R.layout.preference_md3
        widgetLayoutResource = R.layout.preference_widget_material_switch
    }

    /** 回滚开关视觉态时抑制递归触发（setChecked 会再次回调本监听器） */
    private var reverting = false

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val switch = holder.findViewById(R.id.switchWidget) as? MaterialSwitch ?: return
        // 先摘掉旧监听再赋值，避免 RecyclerView 复用时把上一次的翻转当成本次输入
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = isChecked
        switch.isEnabled = isEnabled
        // callChangeListener 拒绝变更时（审查 P2）：开关的视觉态必须回滚，
        // 否则 UI 显示已打开、preference 实际仍是关闭。
        switch.setOnCheckedChangeListener { button, checked ->
            if (reverting) return@setOnCheckedChangeListener
            if (callChangeListener(checked)) {
                setChecked(checked)
            } else {
                reverting = true
                button.isChecked = !checked
                reverting = false
            }
        }

        syncSummaryView(holder)
    }
}
