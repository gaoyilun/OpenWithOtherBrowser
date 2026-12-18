package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.data.DomainRule
import com.elleng.openwithotherbrowser.databinding.ListItemTextBinding
import com.elleng.openwithotherbrowser.ui.base.Md3
import com.elleng.openwithotherbrowser.ui.base.ThemeAttr

/** 域名规则列表（点击改，长按进入多选） */
class RuleAdapter(
    private val onClick: (DomainRule) -> Unit,
    private val onLongClick: (Int) -> Unit,
    /** 当前是否处于多选模式（ActionMode 存活期间即使一项都没选也算） */
    private val isSelecting: () -> Boolean = { false },
    /** 选中集合变化时通知（更新多选顶栏计数） */
    private val onSelectionChanged: () -> Unit = {}
) : RecyclerView.Adapter<RuleAdapter.Holder>() {

    private val items = mutableListOf<DomainRule>()
    private val selected = mutableSetOf<Int>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ListItemTextBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val rule = items[position]
        holder.bind(rule, position in selected)
        // 多选模式下单击 = 选择/取消选择；非多选才触发编辑
        holder.itemView.setOnClickListener {
            if (isSelecting()) toggle(holder.bindingAdapterPosition) else onClick(rule)
        }
        holder.itemView.setOnLongClickListener {
            onLongClick(holder.bindingAdapterPosition)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    fun submit(list: List<DomainRule>) {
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
        onSelectionChanged()
    }

    fun selectAll(value: Boolean) {
        selected.clear()
        if (value) items.indices.forEach { selected.add(it) }
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun invertSelection() {
        val next = mutableSetOf<Int>()
        items.indices.forEach { if (it !in selected) next.add(it) }
        selected.clear()
        selected.addAll(next)
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun clearSelection() {
        selected.clear()
        notifyDataSetChanged()
    }

    fun selectedCount(): Int = selected.size

    /** 数据源被 submit 缩短后，残留的 position 可能越界，访问前先过滤（审查 P0#3） */
    fun selectedIds(): List<Long> = selected.filter { it in items.indices }.map { items[it].id }

    class Holder(private val binding: ListItemTextBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(rule: DomainRule, isSelected: Boolean) {
            binding.itemText.text = rule.domain
            // MD3：选中态用 secondaryContainer，未选中恢复 selectableItemBackground（保留水波纹）
            if (isSelected) {
                binding.root.setBackgroundColor(
                    ThemeAttr.color(binding.root, Md3.SECONDARY_CONTAINER)
                )
            } else {
                binding.root.background =
                    ThemeAttr.drawable(binding.root, android.R.attr.selectableItemBackground)
            }
        }
    }
}
