package com.elleng.openwithotherbrowser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.databinding.ActivityManualSortBinding
import com.elleng.openwithotherbrowser.ui.base.SystemBars
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 手动排序页：默认浏览器固定在列表顶部、不可拖动，并用「默认」标签标注；
 * 其余应用长按拖动调整顺序，退出时把顺序持久化到 Prefs。
 *
 * 早期版本把默认浏览器直接过滤掉（因为弹窗里它本来就始终置顶），但用户在本页
 * 看不到它会误以为「默认浏览器没显示出来 / 丢失了」，故改为显式固定展示。
 */
class ManualSortActivity : AppCompatActivity() {

    private lateinit var binding: ActivityManualSortBinding
    private lateinit var adapter: ManualSortAdapter

    /** 固定在顶部、不参与拖动也不写入手动顺序的默认浏览器包名（未设置时为空） */
    private var pinnedPackage: String = ""

    /** 候选是否已装载完成：未完成时退出不能落盘，否则会把已存顺序清空（审查 P1-8） */
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityManualSortBinding.inflate(layoutInflater)
        setContentView(binding.root)

        SystemBars.enableEdgeToEdge(this)
        SystemBars.applySystemBarInsets(binding.root)

        val defaultPkg = Prefs.getDefaultBrowser(this)
        val hidden = Prefs.getHiddenSet(this)
        val manualOrder = Prefs.getManualOrder(this)

        // 先挂空列表，候选解析（多次 PM 查询 + 图标解码）移到后台线程（审查 P1-8）
        adapter = ManualSortAdapter(mutableListOf(), pinnedPackage) { /* 顺序变化即已保存在内存，退出时落盘 */ }
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        ItemTouchHelper(ManualSortTouchCallback(adapter))
            .attachToRecyclerView(binding.recyclerView)

        lifecycleScope.launch(Dispatchers.IO) {
            // 候选应用（与弹窗一致），排除隐藏项与默认浏览器（默认浏览器单独固定在顶部）
            val base = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).setPackage(null)
            val all = AppResolver.resolve(this@ManualSortActivity, base)
                .filter { it.packageName !in hidden && it.packageName != defaultPkg }

            // 默认浏览器即使被隐藏也要固定显示（它就是默认，此时更不该「消失」）；
            // 已卸载 / 解析不到时自然退化为不显示固定项。
            val pinned = if (defaultPkg.isEmpty()) null
            else AppResolver.byPackage(this@ManualSortActivity, defaultPkg)

            // 初始顺序：已存的手动顺序优先，其余按名称收尾
            val rank = manualOrder.withIndex().associate { it.value to it.index }
            val ordered = all.sortedWith(
                compareBy<AppInfo> { rank[it.packageName] ?: Int.MAX_VALUE }
                    .thenBy { it.label.lowercase() }
            ).toMutableList()
            pinned?.let { ordered.add(0, it) }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                pinnedPackage = pinned?.packageName ?: ""
                adapter.pinnedPackage = pinnedPackage
                adapter.items.addAll(ordered)
                adapter.notifyDataSetChanged()
                loaded = true
            }
        }

        // 统一顶栏：左侧返回、右侧对勾「完成」（menu/manual_sort_menu.xml）
        binding.toolbar.setNavigationOnClickListener { finishWithSave() }
        binding.toolbar.inflateMenu(R.menu.manual_sort_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_done) {
                finishWithSave()
                true
            } else {
                false
            }
        }

        // 预测性返回手势（enableOnBackInvokedCallback=true）下，过时的 onBackPressed()
        // 不再被系统调用；改用 OnBackPressedCallback 接管返回键，确保返回时仍落盘排序。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finishWithSave()
        })
    }

    /** 退出前的统一出口：落盘顺序再结束，返回键 / 返回箭头 / 完成 三者行为一致 */
    private fun finishWithSave() {
        saveOrder()
        finish()
    }

    override fun onStop() {
        // 审查 #9：顺序此前只在退出时落盘，拖动中途转屏 / 被回收即丢失 ——
        // stop 时同步保存一次（幂等操作，重复保存无害）
        saveOrder()
        super.onStop()
    }

    private fun saveOrder() {
        // 候选尚未装载完成就退出：此时列表为空，落盘会清掉用户已存的顺序
        if (!loaded) return
        // 固定项不写入手动顺序：弹窗排序里首选应用本来就单独置顶，
        // 写进去只会与「默认浏览器」重复，且会干扰手动顺序的语义。
        Prefs.setManualOrder(
            this,
            adapter.items.filter { it.packageName != pinnedPackage }.map { it.packageName }
        )
    }
}
