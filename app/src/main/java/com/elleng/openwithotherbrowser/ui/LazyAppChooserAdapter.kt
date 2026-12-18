package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.AppInfo

/**
 * 「更多应用」这类**可能较长的**应用选择器：只在行真正显示时才去解析图标 / 名称。
 *
 * 为什么不用 [AppSingleChoiceAdapter]：它要求传入已经解析好的 `List<AppInfo>`，
 * 一次性 `loadIcon` + `loadLabel` 全量解析要把所有图标解码到内存，全部落在主线程上，
 * 名单一长点开对话框就会明显卡一下。
 *
 * 这里改成「按需解析 + 缓存」：一屏只有十几行，实际只付十几行的解析成本。
 */
class LazyAppChooserAdapter(
    packages: List<String>,
    private val resolve: (String) -> AppInfo?
) : BaseAdapter() {

    private var packages: List<String> = packages

    /** position -> 已解析结果（含 null，避免反复解析已确认取不到的应用） */
    private val cache = HashMap<Int, AppInfo?>()

    override fun getCount(): Int = packages.size

    override fun getItem(position: Int): String = packages[position]

    override fun getItemId(position: Int): Long = position.toLong()

    /** 当前某个位置对应的包名（对话框点击回调用） */
    fun packageAt(position: Int): String? = packages.getOrNull(position)

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(parent.context)
            .inflate(R.layout.item_app_single_choice, parent, false)

        val app = if (cache.containsKey(position)) {
            cache[position]
        } else {
            resolve(packages[position]).also { cache[position] = it }
        }

        val iconView = view.findViewById<ImageView>(R.id.appIcon)
        val labelView = view.findViewById<TextView>(R.id.appLabel)
        val packageView = view.findViewById<TextView>(R.id.appPackage)
        // 这里只做「选一个应用」，没有当前选中项，单选钮一律隐藏
        view.findViewById<View>(R.id.appRadio).visibility = View.GONE

        if (app == null) {
            // 应用刚被卸载：退回系统默认图标，名称直接用包名，避免整行空白
            iconView.setImageResource(android.R.drawable.sym_def_app_icon)
            labelView.text = packages[position]
        } else {
            iconView.setImageDrawable(app.icon)
            labelView.text = app.label
        }
        packageView.text = packages[position]
        packageView.visibility = View.VISIBLE
        return view
    }
}
