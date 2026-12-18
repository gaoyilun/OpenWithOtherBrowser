package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.AppInfo

/**
 * 手动排序列表适配器。
 *
 * [pinnedPackage] 指定的应用（默认浏览器）固定在第 0 位：显示「默认」标签、
 * 隐藏拖动手柄，且不允许被拖动、也不允许其他项被拖到它前面，位置永远不变。
 */
class ManualSortAdapter(
    val items: MutableList<AppInfo>,
    /** 候选异步装载（审查 P1-8）：构造时可能尚未解析出默认浏览器，装载完成后回填 */
    var pinnedPackage: String,
    private val onChanged: () -> Unit
) : RecyclerView.Adapter<ManualSortAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.list_item_manual_sort, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val app = items[position]
        val pinned = isPinned(position)
        holder.icon.setImageDrawable(app.icon)
        holder.text.text = app.label
        holder.badge.visibility = if (pinned) View.VISIBLE else View.GONE
        holder.handle.visibility = if (pinned) View.GONE else View.VISIBLE
    }

    override fun getItemCount(): Int = items.size

    /** 该项是否为固定在顶部的默认浏览器 */
    fun isPinned(position: Int): Boolean =
        pinnedPackage.isNotEmpty() && items.getOrNull(position)?.packageName == pinnedPackage

    /** 拖拽后调整列表顺序并刷新（局部移动动画） */
    fun move(from: Int, to: Int) {
        if (from == to) return
        // 边界防御（审查 P2）：ItemTouchHelper 回调之外的调用方可能传越界下标
        if (from !in items.indices || to !in items.indices) return
        val moved = items.removeAt(from)
        items.add(to, moved)
        notifyItemMoved(from, to)
        onChanged()
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val icon: ImageView = itemView.findViewById(R.id.icon)
        val text: TextView = itemView.findViewById(R.id.text)
        val badge: TextView = itemView.findViewById(R.id.badge)
        val handle: ImageView = itemView.findViewById(R.id.handle)
    }
}

/** 仅允许上下拖拽（无侧滑）；固定项不可拖，也不能被当作拖放目标 */
class ManualSortTouchCallback(
    private val adapter: ManualSortAdapter
) : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {

    /**
     * 直接重写 getMovementFlags（而非 getDragDirs）：SimpleCallback 的
     * getMovementFlags 内部会回调 getDragDirs，在那里再递归调用 super 会死循环。
     * 固定项返回 0 = 完全不可拖动。
     */
    override fun getMovementFlags(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder
    ): Int {
        val pos = viewHolder.bindingAdapterPosition
        if (pos != RecyclerView.NO_POSITION && adapter.isPinned(pos)) return 0
        return ItemTouchHelper.Callback.makeMovementFlags(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        )
    }

    override fun onMove(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder
    ): Boolean {
        val from = viewHolder.bindingAdapterPosition
        val to = target.bindingAdapterPosition
        if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
        // 目标位置是固定项 → 拒绝，保证默认浏览器永远留在第 0 位
        if (adapter.isPinned(to)) return false
        adapter.move(from, to)
        return true
    }

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

    override fun isLongPressDragEnabled(): Boolean = true
}
