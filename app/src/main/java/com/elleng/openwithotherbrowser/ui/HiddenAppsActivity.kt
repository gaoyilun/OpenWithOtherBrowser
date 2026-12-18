package com.elleng.openwithotherbrowser.ui

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.databinding.ActivityListBinding
import com.elleng.openwithotherbrowser.ui.base.SystemBars
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用管理（隐藏 + 置顶合并页，设置页「列表与排序」分组进入）。
 *
 * 顶部 TabLayout 两个分区，同一份候选应用列表、同一行样式（AppToggleAdapter）：
 * - **隐藏**：开关打开 = 该应用不再出现在链接弹窗列表中（右下角更多菜单可开启
 *   「在折叠菜单显示隐藏应用」，让它们收进弹窗底部的「更多应用」二级入口）；
 * - **置顶**：开关打开 = 该应用在链接列表中始终排在最前（仅次于默认浏览器）。
 *
 * 弹窗长按应用的「不再显示 / 置顶」与此处双向同步（同一份 Prefs 存储）。
 */
class HiddenAppsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityListBinding
    private lateinit var adapter: AppToggleAdapter

    /** 分区装载任务：切 Tab 时取消上一次，只渲染最新分区（审查 P1-8） */
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.browser_not_show_list)
        binding.toolbar.setNavigationOnClickListener { finish() }

        // edge-to-edge：对根布局整体内缩（Toolbar 高度固定，不能直接给它加 padding）
        SystemBars.enableEdgeToEdge(this)
        SystemBars.applySystemBarInsets(binding.root)

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.fab.hide()

        setupTabs()
        showTab(currentTab())
    }

    // ------------------------------------------------------------ 更多菜单

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_app_manage, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.menu_show_hidden_in_more)?.isChecked = Prefs.isShowHiddenInMore(this)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_show_hidden_in_more -> {
                val next = !Prefs.isShowHiddenInMore(this)
                Prefs.setShowHiddenInMore(this, next)
                Toast.makeText(
                    this,
                    if (next) R.string.show_hidden_in_more_on else R.string.show_hidden_in_more_off,
                    Toast.LENGTH_SHORT
                ).show()
                invalidateOptionsMenu()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    // ------------------------------------------------------------ 分区

    private fun currentTab(): Int = Prefs.getAppManageTab(this)
    /** 两个分区切换（上次所在分区持久化，回到本页保持） */
    private fun setupTabs() {
        val tabs = binding.viewTabs
        tabs.visibility = View.VISIBLE
        tabs.addTab(tabs.newTab().setText(R.string.app_tab_hidden))
        tabs.addTab(tabs.newTab().setText(R.string.app_tab_stick))
        tabs.getTabAt(currentTab())?.select()
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                Prefs.setAppManageTab(this@HiddenAppsActivity, tab.position)
                showTab(tab.position)
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    /** 展示指定分区：0 = 隐藏；1 = 置顶。包解析 / 图标解码在后台线程（审查 P1-8） */
    private fun showTab(position: Int) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch(Dispatchers.IO) {
            val rawItems = buildItems(position)
            // 置顶分区不显示已隐藏的应用（隐藏与置顶互斥）：被隐藏的应用既不在置顶名单、
            // 也不应出现在置顶设置列表里。
            val items = if (position == 1) {
                rawItems.filter { it.app.packageName !in Prefs.getHiddenSet(this@HiddenAppsActivity) }.toMutableList()
            } else {
                rawItems
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                adapter = AppToggleAdapter(items) { app, on ->
                    if (position == 1) {
                        Prefs.setStickSet(
                            this@HiddenAppsActivity,
                            if (on) Prefs.getStickSet(this@HiddenAppsActivity) + app.packageName
                            else Prefs.getStickSet(this@HiddenAppsActivity) - app.packageName
                        )
                    } else {
                        if (on) {
                            Prefs.addHidden(this@HiddenAppsActivity, app.packageName)
                        } else {
                            Prefs.removeHidden(this@HiddenAppsActivity, app.packageName)
                        }
                    }
                    adapter.setChecked(app.packageName, on)
                    updateEmpty(items)
                }
                binding.recyclerView.adapter = adapter
                updateEmpty(items)
            }
        }
    }

    /**
     * 全部候选应用（可打开的）+ 已在名单里但当前已无法解析的应用（确保能恢复），
     * 按「已启用优先、再按名称」排序。position：0 = 隐藏名单；1 = 置顶名单。
     */
    private fun buildItems(position: Int): MutableList<AppToggleItem> {
        val checkedSet = if (position == 1) {
            Prefs.getStickSet(this)
        } else {
            Prefs.getHiddenSet(this)
        }
        val map = LinkedHashMap<String, AppInfo>()
        AppResolver.browsers(this).forEach { map[it.packageName] = it }
        checkedSet.forEach { pkg ->
            if (pkg !in map) AppResolver.byPackage(this, pkg)?.let { map[pkg] = it }
        }
        return map.values
            .map { AppToggleItem(it, it.packageName in checkedSet) }
            .sortedWith(
                compareByDescending<AppToggleItem> { it.checked }
                    .thenBy { it.app.label.lowercase() }
            )
            .toMutableList()
    }

    private fun updateEmpty(items: List<AppToggleItem>) {
        if (items.isEmpty()) {
            // 两个分区分别用各自的空态文案（审查 P2：之前共用一条，置顶分区也显示「隐藏名单」文案）
            binding.emptyText.setText(
                if (currentTab() == 1) R.string.stick_apps_empty else R.string.hidden_apps_empty
            )
            binding.emptyText.visibility = View.VISIBLE
        } else {
            binding.emptyText.visibility = View.GONE
        }
    }
}
