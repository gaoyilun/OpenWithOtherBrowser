package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.databinding.ListItemAppBinding
import com.elleng.openwithotherbrowser.data.AppInfo

/**
 * 设置页里用到的简单 App 列表适配器（图标 + 名称）。
 *
 * @param selectedPackage 需要高亮的包名（如默认浏览器弹窗里的「当前默认」），null 不高亮
 */
class AppListAdapter(
    private val items: List<AppInfo>,
    private val selectedPackage: String? = null
) : BaseAdapter() {

    /** ripple 资源 id 只解析一次（审查 P2：之前每次 getView 都 obtainStyledAttributes） */
    private var rippleRes: Int = 0

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): AppInfo = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val binding = if (convertView == null) {
            ListItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                .also { it.root.tag = it }
        } else {
            convertView.tag as ListItemAppBinding
        }
        val app = getItem(position)
        val selected = app.packageName == selectedPackage
        binding.itemAppText.text = app.label
        binding.itemAppIcon.setImageDrawable(app.icon)

        // 当前选中项：浅色底色（primaryContainer）高亮；
        // 其余保留 XML 里的 selectableItemBackground（ripple）。
        // 复用convertView时必须两侧都重设，防止串色。
        if (rippleRes == 0) {
            rippleRes = binding.root.context.obtainStyledAttributes(
                intArrayOf(android.R.attr.selectableItemBackground)
            ).let { a -> a.getResourceId(0, 0).also { a.recycle() } }
        }
        binding.root.setBackgroundResource(
            if (selected) R.drawable.bg_preferred_app else rippleRes
        )
        return binding.root
    }
}
