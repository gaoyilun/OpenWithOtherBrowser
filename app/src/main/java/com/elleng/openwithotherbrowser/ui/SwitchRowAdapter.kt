package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.databinding.ItemSwitchRowBinding

/**
 * 单行功能开关（MD3 行样式），用于列表页顶部的独立功能开关。
 * 整行可点：点击切换开关状态。
 */
class SwitchRowAdapter(
    private val iconRes: Int,
    private val titleRes: Int,
    private val summaryRes: Int,
    initialChecked: Boolean,
    private val onCheckedChange: (Boolean) -> Unit
) : RecyclerView.Adapter<SwitchRowAdapter.Holder>() {

    private var checked = initialChecked

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemSwitchRowBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind()

    override fun getItemCount(): Int = 1

    inner class Holder(private val binding: ItemSwitchRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind() {
            val context = binding.root.context
            binding.rowIcon.setImageResource(iconRes)
            binding.rowTitle.setText(titleRes)
            binding.rowSummary.setText(summaryRes)

            binding.rowSwitch.setOnCheckedChangeListener(null)
            binding.rowSwitch.isChecked = checked
            binding.rowSwitch.setOnCheckedChangeListener { _, isChecked ->
                checked = isChecked
                onCheckedChange(isChecked)
            }
            // 整行可点切换
            binding.root.setOnClickListener { binding.rowSwitch.toggle() }
        }
    }
}
