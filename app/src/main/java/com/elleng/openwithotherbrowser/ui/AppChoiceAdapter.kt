package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.databinding.ListItemAppBinding

/** 设置页「选一个 App」用的列表 */
class AppChoiceAdapter(
    private val onClick: (AppInfo) -> Unit
) : ListAdapter<AppInfo, AppChoiceAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ListItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val app = getItem(position)
        holder.bind(app)
        holder.itemView.setOnClickListener { onClick(app) }
    }

    class Holder(private val binding: ListItemAppBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(app: AppInfo) {
            binding.itemAppText.text = app.label
            binding.itemAppIcon.setImageDrawable(app.icon)
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<AppInfo>() {
            override fun areItemsTheSame(old: AppInfo, new: AppInfo) =
                old.packageName == new.packageName

            override fun areContentsTheSame(old: AppInfo, new: AppInfo) =
                old.packageName == new.packageName && old.label == new.label &&
                    // 图标也纳入内容比较（审查 P3）：用 constantState 判等，
                    // 同源图标相等、应用更新换图标后能触发重绘
                    old.icon?.constantState == new.icon?.constantState
        }
    }
}
