package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.util.AttributeSet
import androidx.preference.ListPreference
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * 排序方式选择项（对标「弹窗布局」的 MD3 单选弹窗）。
 *
 * 普通 ListPreference 的默认弹窗样式老旧的 AlertDialog；这里用
 * MaterialAlertDialogBuilder 的单选列表（自动带单选圆钮、点选即生效并关闭），
 * 与「弹窗布局」保持一致。
 */
class SortModePreference : ListPreference {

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

    override fun onClick() {
        val entries = entries ?: return
        val values = entryValues ?: return
        val labels = entries.map { it.toString() }.toTypedArray()
        val modeValues = values.map { it.toString() }
        val checked = modeValues.indexOfFirst { it == (value ?: Prefs.getSortMode(context)) }
            .coerceAtLeast(0)

        // SafeDialogs：宿主销毁（转屏 / finish）时统一 dismiss，避免窗口泄漏（审查 #8）
        com.elleng.openwithotherbrowser.ui.base.SafeDialogs.show(context) {
            MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val picked = modeValues.getOrNull(which)
                    if (picked != null && callChangeListener(picked)) {
                        value = picked
                        // Prefs 与 Preference 写的是同一份默认 SharedPreferences，显式同步一次
                        Prefs.setSortMode(context, picked)
                    }
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .create()
        }
    }
}
