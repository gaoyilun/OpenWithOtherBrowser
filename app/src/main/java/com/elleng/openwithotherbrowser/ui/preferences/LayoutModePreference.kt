package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.preference.ListPreference
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * 弹窗布局（列表 / 网格 / 双栏）选择项。
 *
 * 与普通 ListPreference 的唯一差别：**选项行带线稿预览图**。
 * 纯文字「列表 / 网格 / 双栏」看不出实际样子，加上极简简笔画后一眼能对比。
 *
 * 交互仍是系统原生单选列表（带单选圆钮、点选即生效并关闭）。
 */
class LayoutModePreference : ListPreference {

    constructor(context: Context) : super(context)
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) :
        super(context, attrs, defStyleAttr)

    constructor(
        context: Context,
        attrs: AttributeSet?,
        defStyleAttr: Int,
        defStyleRes: Int
    ) : super(context, attrs, defStyleAttr, defStyleRes)

    /** 拦下默认的纯文字列表，换成带预览的版本 */
    override fun onClick() {
        val entries = entries ?: return
        val values = entryValues ?: return
        if (entries.size != values.size) {
            // 数据不齐直接返回会让用户以为点击没响应，留一条日志方便定位（审查 P3）
            android.util.Log.w("LayoutModePreference", "entries(${entries.size}) != entryValues(${values.size})")
            return
        }

        val labels = entries.map { it.toString() }
        val modeValues = values.map { it.toString() }
        val checked = modeValues.indexOfFirst { it == (value ?: Prefs.getLayoutMode(context)) }
            .coerceAtLeast(0)

        // SafeDialogs：宿主销毁（转屏 / finish）时统一 dismiss，避免窗口泄漏（审查 #8）
        com.elleng.openwithotherbrowser.ui.base.SafeDialogs.show(context) {
            MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setSingleChoiceItems(
                    LayoutModePreviewAdapter(labels, modeValues, checked),
                    checked
                ) { dialog, which ->
                    val picked = modeValues.getOrNull(which)
                    if (picked != null && callChangeListener(picked)) {
                        value = picked
                        // Prefs 与 Preference 写的是同一份默认 SharedPreferences，
                        // 但显式同步一次，避免弹窗里读到的值滞后一帧。
                        Prefs.setLayoutMode(context, picked)
                    }
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .create()
        }
    }
}

/**
 * 布局选项的列表适配器：每行 = 线稿预览 + 选项名 + 右侧单选圆钮。
 * 预览图固定按 value 映射，不依赖顺序，避免以后调整条目顺序时图文错位。
 * 因 setSingleChoiceItems 传入的是自定义 BaseAdapter，系统不会自动加圆钮，
 * 这里手动把当前选中项（checked）的圆钮设为选中。
 */
private class LayoutModePreviewAdapter(
    private val labels: List<String>,
    private val values: List<String>,
    private val checked: Int
) : BaseAdapter() {

    override fun getCount(): Int = labels.size
    override fun getItem(position: Int): String = labels[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(parent.context)
            .inflate(R.layout.item_layout_mode_choice, parent, false)
        view.findViewById<android.widget.ImageView>(R.id.previewIcon)
            .setImageResource(previewOf(values[position]))
        view.findViewById<android.widget.TextView>(R.id.previewLabel).text = labels[position]
        view.findViewById<com.google.android.material.radiobutton.MaterialRadioButton>(
            R.id.previewRadio
        ).isChecked = position == checked
        return view
    }

    private fun previewOf(value: String): Int = when (value) {
        Prefs.LAYOUT_GRID -> R.drawable.ic_preview_layout_grid
        Prefs.LAYOUT_DUAL -> R.drawable.ic_preview_layout_dual
        else -> R.drawable.ic_preview_layout_list
    }
}
