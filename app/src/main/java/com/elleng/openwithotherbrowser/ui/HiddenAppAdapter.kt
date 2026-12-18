package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.databinding.ItemHiddenAppBinding

/**
 * 应用开关行：图标 + 名称 + 右侧开关。
 *
 * 「隐藏应用」与「置顶应用」两个分区共用同一行样式，仅开关语义不同：
 * - 隐藏分区：开 = 隐藏（不出现在链接选择列表）；关 = 恢复显示；
 * - 置顶分区：开 = 置顶（始终排在最前）；关 = 取消置顶。
 * 整行热区可点，主动设置 / 被动取消双向可用。
 */
data class AppToggleItem(val app: AppInfo, val checked: Boolean)

class AppToggleAdapter(
    private val items: MutableList<AppToggleItem>,
    private val onToggle: (AppInfo, Boolean) -> Unit
) : RecyclerView.Adapter<AppToggleAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemHiddenAppBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    /** 就地更新某一项的开关状态（不重排，避免切换时列表跳动） */
    fun setChecked(packageName: String, value: Boolean) {
        val idx = items.indexOfFirst { it.app.packageName == packageName }
        if (idx >= 0) {
            items[idx] = items[idx].copy(checked = value)
            notifyItemChanged(idx)
        }
    }

    inner class Holder(private val binding: ItemHiddenAppBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AppToggleItem) {
            binding.appIcon.setImageDrawable(item.app.icon)
            binding.appLabel.text = item.app.label
            // 第二行：包名（小号、浅一级弱化字重）
            binding.appPackage.text = item.app.packageName
            // 先断开监听再设值，避免 rebind 时触发回调
            binding.hiddenCheck.setOnCheckedChangeListener(null)
            binding.hiddenCheck.isChecked = item.checked
            binding.hiddenCheck.setOnCheckedChangeListener { _, isChecked ->
                onToggle(item.app, isChecked)
            }
            // 整行热区：点击行内任意位置（图标、名称、空隙）都切换开关，
            // 不再要求精准点中右侧开关。toggle() 会触发上面的 listener 走同一回调。
            binding.root.setOnClickListener { binding.hiddenCheck.toggle() }
        }
    }
}
