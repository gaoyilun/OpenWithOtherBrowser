package com.elleng.openwithotherbrowser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.core.LinkParser
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.DomainRule
import com.elleng.openwithotherbrowser.data.RuleStore
import com.elleng.openwithotherbrowser.databinding.ActivityListBinding
import com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity
import com.elleng.openwithotherbrowser.ui.base.SafeDialogs
import com.elleng.openwithotherbrowser.ui.base.SystemBars
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 域名 → 浏览器 规则管理。
 *
 * 对位 chenmc 的 DomainNamePreferenceActivity：
 * 先选浏览器，再管理该浏览器负责的域名列表（增 / 改 / 删）。
 */
class DomainNameActivity : AppCompatActivity() {

    private lateinit var binding: ActivityListBinding
    private lateinit var store: RuleStore

    /** null = 正在显示浏览器列表；非 null = 正在显示该浏览器的域名列表 */
    private var currentPackage: String? = null

    /** 是否由外部带着 preset 应用进入（规则页 / 弹窗长按）：back 直接退出本页 */
    private var enteredWithPreset = false

    private var actionMode: ActionMode? = null
    private lateinit var ruleAdapter: RuleAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        store = RuleStore(this)

        // edge-to-edge：对根布局整体内缩（Toolbar 高度固定，不能直接给它加 padding）
        SystemBars.enableEdgeToEdge(this)
        SystemBars.applySystemBarInsets(binding.root)

        binding.recyclerView.layoutManager = LinearLayoutManager(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    // 外部带 preset 进入：没有"应用选择"层可回，直接退出
                    enteredWithPreset -> finish()
                    currentPackage == null -> finish()
                    // 应用列表 → 域名列表是本页内部导航（chenmc 两层模型），back 回上一层
                    else -> showAppList()
                }
            }
        })

        // 审查 #6：转屏走销毁重建，两层导航位置与 preset 入口标记都要存取，
        // 否则旋转后总是退回应用列表、preset 弹窗还会重弹
        if (savedInstanceState != null) {
            currentPackage = savedInstanceState.getString(KEY_CURRENT_PACKAGE)
            enteredWithPreset = savedInstanceState.getBoolean(KEY_ENTERED_WITH_PRESET)
        }

        if (currentPackage != null) {
            // 恢复到域名列表层
            showRuleList(currentPackage!!)
        } else {
            // 兼容两个入口：规则页（RULE_PACKAGE）/ 弹窗长按编辑（PACKAGE_NAME）
            val preset = intent.getStringExtra(DomainRulesActivity.EXTRA_RULE_PACKAGE)
                ?: intent.getStringExtra(BaseResolveActivity.EXTRA_PACKAGE_NAME)
            val targetUrl = intent.getStringExtra(BaseResolveActivity.EXTRA_TARGET_URL)

            if (!preset.isNullOrEmpty()) {
                enteredWithPreset = true
                showRuleList(preset)
                // 从弹窗长按进入：用当前链接的域名预填「添加域名规则」弹窗。
                // ⚠️ 仅首次进入时弹（savedInstanceState == null）：转屏重建后不再重弹。
                val presetDomain = domainFromUrl(targetUrl)
                if (presetDomain != null && savedInstanceState == null) {
                    binding.root.post { showEditDialog(null, presetDomain) }
                }
            } else {
                showAppList(targetUrl)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_PACKAGE, currentPackage)
        outState.putBoolean(KEY_ENTERED_WITH_PRESET, enteredWithPreset)
    }

    // ------------------------------------------------------------ 浏览器列表

    private fun showAppList(targetUrl: String? = null) {
        currentPackage = null
        supportActionBar?.title = getString(R.string.domain_name_preference)

        // 有 URL 就只列能打开它的 App，否则列出全部浏览器（chenmc 的 t() 逻辑）。
        // resolve 是 6 次 PM 查询 + 逐个图标解码的重活，放后台线程（审查 P2）。
        lifecycleScope.launch(Dispatchers.IO) {
            val apps = (if (targetUrl.isNullOrEmpty()) {
                AppResolver.browsers(this@DomainNameActivity)
            } else {
                AppResolver.resolve(
                    this@DomainNameActivity,
                    Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                )
            }).toMutableList()

            // chenmc：已经配了规则的包名即使不在候选里也要补进来
            val known = store.all().map { it.packageName }.toSet()
            known.filterNot { pkg -> apps.any { it.packageName == pkg } }
                .mapNotNull { AppResolver.byPackage(this@DomainNameActivity, it) }
                .forEach { apps.add(it) }

            apps.sortBy { it.label.lowercase() }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val appAdapter = AppChoiceAdapter { app -> showRuleList(app.packageName) }
                binding.recyclerView.adapter = appAdapter
                appAdapter.submitList(apps)
                binding.fab.hide()
            }
        }
    }

    // ------------------------------------------------------------ 域名列表

    private fun showRuleList(packageName: String) {
        currentPackage = packageName
        // 只需要标题文字：用 labelOf 避免 byPackage 附带的主线程图标解码（审查 P1#1）
        supportActionBar?.title = AppResolver.labelOf(this, packageName) ?: packageName

        ruleAdapter = RuleAdapter(
            onClick = { rule -> showEditDialog(rule) },
            onLongClick = { position ->
                ruleAdapter.toggle(position)
                if (actionMode == null) actionMode = startActionMode(callback)
                updateActionModeTitle()
            },
            isSelecting = { actionMode != null },
            onSelectionChanged = { updateActionModeTitle() }
        )
        binding.recyclerView.adapter = ruleAdapter
        refreshRules()

        binding.fab.show()
        binding.fab.setOnClickListener { showEditDialog(null) }
    }

    private fun refreshRules() {
        val pkg = currentPackage ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val rules = store.byPackage(pkg)
            withContext(Dispatchers.Main) {
                // 切走应用 / Activity 销毁后丢弃过期结果，避免旧列表覆盖新列表（审查 P1#2）
                if (isFinishing || isDestroyed || currentPackage != pkg) return@withContext
                ruleAdapter.submit(rules)
                updateActionModeTitle()
            }
        }
    }

    private fun updateActionModeTitle() {
        actionMode?.title = "${ruleAdapter.selectedCount()}/${ruleAdapter.itemCount}"
    }

    // ------------------------------------------------------------ 增 / 改

    private fun showEditDialog(rule: DomainRule? = null, presetDomain: String? = null) {
        val pkg = currentPackage ?: return
        val initial = rule?.domain ?: presetDomain ?: ""
        val input = android.widget.EditText(this).apply {
            setText(initial)
            setSelection(text.length)
            setSingleLine(true)
        }

        SafeDialogs.show(this) {
            MaterialAlertDialogBuilder(this@DomainNameActivity)
                .setTitle(if (rule == null) R.string.add_domain_name else R.string.edit_domain_name)
                .setView(input)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok) { _, _ ->
                    // 入库前先抽纯 host（容忍粘贴完整 URL），与规则页流程一致（审查 P2）
                    val domain = extractHost(input.text.toString())
                    if (domain.isEmpty()) {
                        android.widget.Toast.makeText(
                            this@DomainNameActivity, R.string.can_not_input_empty_char,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        return@setPositiveButton
                    }
                    lifecycleScope.launch(Dispatchers.IO) {
                        val existing = store.ruleForDomain(domain)
                        withContext(Dispatchers.Main) {
                            when {
                                rule == null && existing != null &&
                                    existing.packageName != pkg -> {
                                    // 域名已被其他应用占用：确认后再抢，不静默覆盖
                                    confirmTakeOver(domain, pkg)
                                }
                                rule == null && existing != null -> refreshRules() // 本应用已有：无需新增
                                rule == null -> {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        store.insert(domain, pkg)
                                        withContext(Dispatchers.Main) { refreshRules() }
                                    }
                                }
                                else -> {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        store.update(rule.id, domain, pkg)
                                        withContext(Dispatchers.Main) { refreshRules() }
                                    }
                                }
                            }
                        }
                    }
                }
                .create()
        }
    }

    /** 域名已被其他应用占用时，确认改为当前应用打开（对齐规则页的抢占确认） */
    private fun confirmTakeOver(domain: String, newPackage: String) {
        SafeDialogs.show(this) {
            MaterialAlertDialogBuilder(this@DomainNameActivity)
                .setTitle(R.string.domain_exists_confirm_title)
                .setMessage(
                    getString(
                        R.string.domain_exists_confirm_message,
                        domain,
                        AppResolver.labelOf(this@DomainNameActivity, newPackage) ?: newPackage
                    )
                )
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok) { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        store.deleteByDomain(domain)
                        store.insert(domain, newPackage)
                        withContext(Dispatchers.Main) { refreshRules() }
                    }
                }
                .create()
        }
    }

    /** 从用户输入里提取纯 host（收敛至 LinkParser，审查 P2#5） */
    private fun extractHost(input: String): String = LinkParser.extractHost(input)

    /** 从链接地址抽取域名（host，小写），用于预填「添加域名规则」弹窗 */
    private fun domainFromUrl(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        val host = runCatching { Uri.parse(url).host }.getOrNull() ?: return null
        return host.lowercase().takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------ 多选操作

    private val callback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            mode.menuInflater.inflate(R.menu.menu_list_action, menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            return when (item.itemId) {
                R.id.menu_delete -> {
                    // 先在主线程抓取选中 ID（避免 ruleAdapter 被后台刷新并发改动），DB 删放 IO（审查 P1#2）
                    val ids = ruleAdapter.selectedIds()
                    lifecycleScope.launch(Dispatchers.IO) {
                        store.delete(ids)
                        withContext(Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            ruleAdapter.clearSelection()
                            refreshRules()
                            mode.finish()
                        }
                    }
                    true
                }
                R.id.menu_select_all -> {
                    ruleAdapter.selectAll(true)
                    updateActionModeTitle()
                    true
                }
                R.id.menu_invert_select -> {
                    ruleAdapter.invertSelection()
                    updateActionModeTitle()
                    true
                }
                else -> false
            }
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            ruleAdapter.clearSelection()
        }
    }

    companion object {
        /** onSaveInstanceState：当前所在层级（null = 应用列表）与 preset 入口标记 */
        private const val KEY_CURRENT_PACKAGE = "current_package"
        private const val KEY_ENTERED_WITH_PRESET = "entered_with_preset"
    }
}
