package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.content.res.TypedArray
import android.util.AttributeSet
import android.view.View
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.preference.DialogPreference
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.ui.AppSingleChoiceAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 默认浏览器选择项。
 *
 * 对位 chenmc 的 WebBrowserSelectPreference：列表首项是「无」（空包名）。
 * 弹窗用 MaterialAlertDialogBuilder 的单选列表（MD3 风格，与「弹窗布局」一致）：
 * 点击某项即立即切换并落盘、关闭弹窗，无需「确定」二次确认。
 */
class WebBrowserSelectPreference : DialogPreference {

    var selected: String = ""
        private set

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

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any = a.getString(index) ?: ""

    override fun onSetInitialValue(restorePersistedValue: Boolean, defaultValue: Any?) {
        val value = if (restorePersistedValue) {
            getPersistedString("")
        } else {
            (defaultValue as? String) ?: ""
        }
        setSelected(value, persist = false)
    }

    fun setSelected(packageName: String, persist: Boolean = true) {
        // 首帧就要拿到最终的应用名与图标，否则冷启动时摘要先用包名（长，常占两行），
        // 异步解析后换成应用名（短，一行）→ 本行高度收缩，带动下方「等待时间」及所有
        // 元素整体上移，notifyChanged 的 item 动画使位移肉眼可见（主设置页回归）。
        //
        // 这里只做「单个包」解析并缓存，发生在初始化 / 用户主动切换时各一次；
        // 不在 bind 路径、也不遍历全部应用——P1-8 针对的卡顿根源正是遍历 + 逐应用解码，
        // 一次单包查询开销可忽略。缓存后 iconInfoFor 无需再异步重绑，闪烁一并消除。
        if (packageName.isNotEmpty() && !infoCache.containsKey(packageName)) {
            infoCache[packageName] = AppResolver.byPackage(context, packageName)
        }
        // 应用已卸载 / 对当前 UID 不可见：直接退回「无」，摘要不会从包名跳到固定文案
        val effective = if (packageName.isNotEmpty() && infoCache[packageName] == null) {
            ""
        } else {
            packageName
        }
        selected = effective
        applySummary()
        Prefs.setDefaultBrowser(context, selected)
        if (persist) {
            persistString(selected)
            notifyChanged()
        }
    }

    /** 摘要：用缓存中的应用名（[setSelected] 已同步解析好），未设置时用固定文案 */
    private fun applySummary() {
        summary = if (selected.isEmpty()) {
            context.getString(R.string.default_web_browser_none)
        } else {
            context.getString(
                R.string.default_web_browser_selected,
                infoCache[selected]?.label ?: selected
            )
        }
    }

    /** 候选列表：全部浏览器，首项为「无」，且排除自身。含多次 PM 查询，须在后台线程调用 */
    fun list(): List<AppInfo> {
        val items = AppResolver.browsers(context)
            .filter { it.packageName != context.packageName }
            .toMutableList()
        items.add(0, AppInfo("", context.getString(R.string.none), null))
        return items
    }

    /**
     * 按包名缓存解析出的 AppInfo（审查 P3 / P1-8）：扩充为包名 → 信息映射，
     * 标签与图标共用；null 值也缓存（已卸载 / 不可见），避免反复查询与重绑死循环。
     * 只在主线程读写。
     */
    private val infoCache = mutableMapOf<String, AppInfo?>()

    /** 后台解析单个包，完成后回主线程写缓存并回调（审查 P1-8） */
    private fun resolveInfo(pkg: String, onResolved: (AppInfo?) -> Unit) {
        (context as LifecycleOwner).lifecycleScope.launch(Dispatchers.IO) {
            val info = AppResolver.byPackage(context, pkg)
            withContext(Dispatchers.Main) {
                infoCache[pkg] = info
                onResolved(info)
            }
        }
    }

    private fun iconInfoFor(pkg: String): AppInfo? {
        if (!infoCache.containsKey(pkg)) {
            // 绑定路径不做 PM 查询 / 图标解码：异步解析，完成后重绑走缓存（审查 P1-8）
            resolveInfo(pkg) { notifyChanged() }
            return null
        }
        return infoCache[pkg]
    }

    /** 行右侧 widget：显示当前选中的应用图标（用户要求的「图标放到该行右侧」）。
     *  选中「无」时显示圆圈 + 斜杠的禁止图标占位。 */
    override fun onBindViewHolder(holder: androidx.preference.PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val icon = holder.findViewById(R.id.browser_widget_icon) as? android.widget.ImageView
            ?: return
        // 先清空再回填：holder 复用时上一行的应用图标会残留在 INVISIBLE 槽位（审查 P2）
        icon.setImageDrawable(null)
        if (selected.isEmpty()) {
            icon.setImageResource(R.drawable.ic_no_browser)
            icon.visibility = View.VISIBLE
        } else {
            val info = iconInfoFor(selected)
            icon.setImageDrawable(info?.icon)
            icon.visibility = if (info != null) View.VISIBLE else View.INVISIBLE
        }
    }

    override fun onClick() {
        // 候选解析（多次 PM 查询 + 图标解码）在后台做，回主线程再弹窗（审查 P1-8）
        (context as LifecycleOwner).lifecycleScope.launch(Dispatchers.IO) {
            val items = list()
            withContext(Dispatchers.Main) {
                // 当前默认浏览器下标（-1 表示尚未设置，不勾选任何项）
                val selectedIndex = items.indexOfFirst { it.packageName == selected }
                // SafeDialogs：宿主销毁（转屏 / finish）时统一 dismiss，避免窗口泄漏（审查 #8）
                com.elleng.openwithotherbrowser.ui.base.SafeDialogs.show(context) {
                    MaterialAlertDialogBuilder(context)
                        .setTitle(title)
                        .setSingleChoiceItems(
                            AppSingleChoiceAdapter(items, selectedIndex),
                            selectedIndex
                        ) { dialog, which ->
                            // 点击即切换：直接持久化并关闭，不走「确定」确认
                            setSelected(items[which].packageName)
                            dialog.dismiss()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .create()
                }
            }
        }
    }
}
