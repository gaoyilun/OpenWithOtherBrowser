package com.elleng.openwithotherbrowser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.ui.base.Md3
import com.elleng.openwithotherbrowser.ui.base.ThemeAttr
import com.google.android.material.card.MaterialCardView

/**
 * 候选列表项的两种类型：
 * - [App]：普通候选应用（由 [AppResolver] 解析出的可处理本链接的 App）。
 * - [MoreApps]：列表末尾的「更多应用」入口（被用户隐藏的应用折叠在这里），
 *   渲染方式与普通应用完全一致（网格 / 双栏 / 列表三种布局共用同一套 id），
 *   只是图标换成 more_horiz、文案为「更多应用」，点击展开二级弹窗。
 */
sealed class ResolveEntry {
    data class App(val appInfo: AppInfo) : ResolveEntry()
    object MoreApps : ResolveEntry()
}

/**
 * 候选 App 列表 / 网格（对位 chenmc 的 a1.g$c）。
 *
 * 排序在外部完成（首选 → 置顶 → 名称），这里只负责渲染与「首选项高亮」。
 * 通过 [layoutMode] 在三套布局间切换（列表项 / 网格项 / 双栏卡片项），
 * 它们共用 `icon` / `text` / `packageText` / `countdownText` 这几个 id。
 * 「更多应用」入口复用与 App 完全相同的布局，因此天然跟随网格 / 双栏 / 列表切换。
 *
 * ⚠️ 刻意用普通 RecyclerView.Adapter 而不是 ListAdapter：
 * ListAdapter 的 submitList 走 AsyncListDiffer，**异步**在后台算完 diff 才 apply，
 * 于是 getItemCount() 在接下来若干次布局里拿到的还是旧列表长度。
 * 而 BaseResolveActivity 要按候选项个数推算面板高度，慢一拍就会造成
 * 「面板先按旧高度弹起来、数据到位后又缩回去」的跳一下。
 * 改成同步提交后，当帧算出来的高度就是最终高度。
 */
class ResolveAdapter(
    private val layoutMode: String,
    showPackage: Boolean = false,
    private val onItemClick: (ResolveEntry) -> Unit,
    private val onItemLongClick: (ResolveEntry, View) -> Unit
) : RecyclerView.Adapter<ResolveAdapter.Holder>() {

    private var items: List<ResolveEntry> = emptyList()
    private var preferredPackage: String = ""
    private var showPackage: Boolean = showPackage
    /** 倒计时进行中：非默认应用整体半透明 */
    private var countdownActive = false
    /** 默认应用行上显示的剩余秒数文本（空串表示不显示） */
    private var countdownText: String = ""

    fun setCountdownActive(active: Boolean) {
        if (countdownActive == active) return
        countdownActive = active
        notifyDataSetChanged()
    }

    /** 更新默认应用行的倒计时文本；仅刷新默认项所在位置，避免整列表重绘 */
    fun setCountdownText(text: String) {
        countdownText = text
        val pos = items.indexOfFirst { it is ResolveEntry.App && it.appInfo.packageName == preferredPackage }
        if (pos >= 0) notifyItemChanged(pos)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = when (layoutMode) {
            Prefs.LAYOUT_GRID -> R.layout.list_item_app_grid
            Prefs.LAYOUT_DUAL -> R.layout.list_item_app_dual
            else -> R.layout.list_resolve
        }
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val entry = items[position]
        when (entry) {
            is ResolveEntry.App -> {
                holder.bind(
                    entry.appInfo,
                    entry.appInfo.packageName == preferredPackage,
                    showPackage,
                    countdownActive
                )
                holder.itemView.setOnClickListener { onItemClick(entry) }
                holder.itemView.setOnLongClickListener {
                    onItemLongClick(entry, it)
                    true
                }
            }
            ResolveEntry.MoreApps -> {
                holder.bindMoreApps()
                holder.itemView.setOnClickListener { onItemClick(entry) }
                // 列表内的「更多应用」入口长按不弹菜单（弹窗内的长按菜单另在 dialog 里实现），
                // 但显式消费长按，避免触发系统默认的长按文本选择等干扰。
                holder.itemView.setOnLongClickListener {
                    onItemLongClick(entry, it)
                    true
                }
            }
        }
    }

    override fun getItemCount(): Int = items.size

    /** 同步提交：返回后 getItemCount() 立刻是新值 */
    fun submitList(list: List<ResolveEntry>) {
        items = list
        notifyDataSetChanged()
    }

    fun setPreferredPackage(packageName: String) {
        if (preferredPackage == packageName) return
        preferredPackage = packageName
        notifyDataSetChanged()
    }

    /** 「始终显示包名」开关变化时刷新（设置页返回后会调用） */
    fun setShowPackage(value: Boolean) {
        if (showPackage == value) return
        showPackage = value
        notifyDataSetChanged()
    }

    inner class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {

        private val icon: ImageView = itemView.findViewById(R.id.icon)
        private val text: TextView = itemView.findViewById(R.id.text)
        private val packageText: TextView? = itemView.findViewById(R.id.packageText)
        private val countdownText: TextView? = itemView.findViewById(R.id.countdownText)

        /** 双栏模式的卡片容器（其余两种布局直接给 itemView 设背景） */
        private val card = itemView as? MaterialCardView

        fun bind(app: AppInfo, isPreferred: Boolean, showPackage: Boolean, countdownActive: Boolean) {
            icon.setImageDrawable(app.icon)
            text.text = app.label

            // 高亮与半透明都由「倒计时是否进行中」驱动，二者同步在同一逻辑里：
            //  - 倒计时进行中 → 默认应用高亮（primaryContainer 底色 + primary 文字），
            //    其余应用 50% 透明度，引导用户先停表；
            //  - 倒计时停止 → 高亮与半透明同时消失，恢复默认态。
            val highlight = countdownActive && isPreferred
            text.setTextColor(
                ThemeAttr.color(itemView, if (highlight) Md3.PRIMARY else Md3.ON_SURFACE)
            )
            if (card != null) {
                // 卡片自带圆角背景，不能整体换 background（会把圆角/描边冲掉），
                // 改为只换底色与描边色。
                card.setCardBackgroundColor(
                    ThemeAttr.color(
                        itemView,
                        if (highlight) Md3.PRIMARY_CONTAINER else Md3.SURFACE_CONTAINER_LOW
                    )
                )
                card.strokeColor = ThemeAttr.color(
                    itemView,
                    if (highlight) Md3.PRIMARY else Md3.OUTLINE_VARIANT
                )
            } else {
                itemView.setBackgroundResource(
                    if (highlight) R.drawable.bg_preferred_app else android.R.color.transparent
                )
            }
            itemView.alpha = if (countdownActive && !isPreferred) 0.5f else 1.0f

            packageText?.let { pt ->
                if (showPackage) {
                    pt.text = app.packageName
                    pt.visibility = View.VISIBLE
                } else {
                    pt.visibility = View.GONE
                }
            }
            countdownText?.let { ct ->
                val txt = this@ResolveAdapter.countdownText
                if (isPreferred && txt.isNotEmpty()) {
                    ct.text = txt
                    ct.visibility = View.VISIBLE
                } else {
                    ct.visibility = View.GONE
                }
            }
        }

        /** 列表末尾「更多应用」入口：复用同一套布局，仅填入静态内容（more_horiz 图标 + 文案） */
        fun bindMoreApps() {
            icon.setImageResource(R.drawable.ic_more_horiz_24)
            text.setText(R.string.more_apps)
            text.setTextColor(ThemeAttr.color(itemView, Md3.ON_SURFACE))
            if (card != null) {
                card.setCardBackgroundColor(ThemeAttr.color(itemView, Md3.SURFACE_CONTAINER_LOW))
                card.strokeColor = ThemeAttr.color(itemView, Md3.OUTLINE_VARIANT)
            } else {
                itemView.setBackgroundResource(android.R.color.transparent)
            }
            itemView.alpha = 1.0f
            packageText?.visibility = View.GONE
            countdownText?.visibility = View.GONE
        }
    }
}
