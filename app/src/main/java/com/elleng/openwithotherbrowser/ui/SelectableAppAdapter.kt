package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.databinding.ListItemAppBinding
import com.elleng.openwithotherbrowser.ui.base.Md3
import com.elleng.openwithotherbrowser.ui.base.ThemeAttr

/** 隐藏名单里用的可选中 App 列表（长按进入多选） */
class SelectableAppAdapter(
    private val onLongClick: (Int) -> Unit
) : RecyclerView.Adapter<SelectableAppAdapter.Holder>() {

    private val items = mutableListOf<AppInfo>()
    private val selected = mutableSetOf<Int>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ListItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], position in selected)
        holder.itemView.setOnLongClickListener {
            onLongClick(holder.bindingAdapterPosition)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    fun submit(list: List<AppInfo>) {
        items.clear()
        items.addAll(list)
        clearSelection()
        // 显式整体刷新（审查 P3）：之前依赖 clearSelection 的副作用触发 notifyDataSetChanged
        notifyDataSetChanged()
    }

    fun toggle(position: Int) {
        if (position < 0) return
        if (position in selected) selected.remove(position) else selected.add(position)
        notifyItemChanged(position)
    }

    fun selectAll(value: Boolean) {
        selected.clear()
        if (value) items.indices.forEach { selected.add(it) }
        notifyDataSetChanged()
    }

    fun invertSelection() {
        val next = mutableSetOf<Int>()
        items.indices.forEach { if (it !in selected) next.add(it) }
        selected.clear()
        selected.addAll(next)
        notifyDataSetChanged()
    }

    fun clearSelection() {
        selected.clear()
        notifyDataSetChanged()
    }

    fun selectedCount(): Int = selected.size

    /** 数据源被 submit 缩短后，残留的 position 可能越界，访问前先过滤（审查 P0#3） */
    fun selectedPackages(): Set<String> =
        selected.filter { it in items.indices }.map { items[it].packageName }.toSet()

    class Holder(private val binding: ListItemAppBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(app: AppInfo, isSelected: Boolean) {
            binding.itemAppText.text = app.label
            binding.itemAppIcon.setImageDrawable(app.icon)
            // MD3：选中态用 secondaryContainer，未选中恢复 selectableItemBackground（保留水波纹）
            if (isSelected) {
                binding.root.setBackgroundColor(
                    ThemeAttr.color(binding.root, Md3.SECONDARY_CONTAINER)
                )
            } else {
                binding.root.background =
                    ThemeAttr.drawable(binding.root, android.R.attr.selectableItemBackground)
            }
            binding.itemAppText.setTextColor(
                ThemeAttr.color(binding.root, Md3.ON_SURFACE)
            )
        }
    }
}
