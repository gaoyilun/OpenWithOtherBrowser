package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「默认下载器」偏好：行右侧显示当前选中项图标（对标「默认浏览器」行）。
 *
 * - 未设置 → 不显示图标；
 * - 内置下载器 → 不显示图标（内置即本应用，右侧无需再画图标）；
 * - 选中某个外部应用 → 显示该应用图标。
 *
 * 点击弹出选择弹窗的逻辑仍在 SettingsActivity 里注册（setOnPreferenceClickListener），
 * 本类只负责右侧图标的绑定；选择后由外部调用 notifyChanged() 触发重绑。
 */
class DownloaderSelectPreference(context: Context, attrs: AttributeSet?) :
    Preference(context, attrs) {

    /** 选择变化后触发重新绑定，刷新右侧图标（notifyChanged 在父类里是 protected）。 */
    fun refreshIcon() = notifyChanged()

    /**
     * 包名 → 应用信息缓存（审查 P1-8）：null 值也缓存（已卸载 / 不可见），
     * 避免「解析不到 → 重绑 → 再解析」的死循环。只在主线程读写。
     */
    private val infoCache = mutableMapOf<String, AppInfo?>()

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val icon = holder.findViewById(R.id.browser_widget_icon) as? android.widget.ImageView
            ?: return
        // 先清空再按状态回填：holder 复用时上一行的应用图标会残留在 INVISIBLE 的槽位里（审查 P2）
        icon.setImageDrawable(null)
        when (val def = Prefs.getDefaultDownloader(context)) {
            // 未设置
            "" -> icon.visibility = View.INVISIBLE
            // 内置下载器：不显示右侧图标（只有外部下载器才展示应用图标）
            BaseResolveActivity.OUR_DOWNLOADER -> icon.visibility = View.INVISIBLE
            else -> {
                if (!infoCache.containsKey(def)) {
                    // 绑定路径不做 PM 查询 / 图标解码：异步解析，完成后重绑走缓存（审查 P1-8）
                    icon.visibility = View.INVISIBLE
                    (context as LifecycleOwner).lifecycleScope.launch(Dispatchers.IO) {
                        val info = AppResolver.byPackage(context, def)
                        withContext(Dispatchers.Main) {
                            infoCache[def] = info
                            // 选择已变化时不重绑，避免把旧图标刷到新选择上
                            if (Prefs.getDefaultDownloader(context) == def) notifyChanged()
                        }
                    }
                } else {
                    val info = infoCache[def]
                    icon.setImageDrawable(info?.icon)
                    icon.visibility = if (info != null) View.VISIBLE else View.INVISIBLE
                }
            }
        }
    }
}
