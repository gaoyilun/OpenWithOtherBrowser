package com.elleng.openwithotherbrowser.ui

import android.content.pm.PackageManager
import com.elleng.openwithotherbrowser.core.LinkParser
import android.os.Build
import android.os.Bundle
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.View.MeasureSpec
import android.widget.BaseAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.core.AppResolver
import com.elleng.openwithotherbrowser.core.VerifiedHandlers
import com.elleng.openwithotherbrowser.data.AppInfo
import com.elleng.openwithotherbrowser.data.DomainRule
import com.elleng.openwithotherbrowser.data.DomainRuleLike
import com.elleng.openwithotherbrowser.data.Prefs
import com.elleng.openwithotherbrowser.data.RuleStore
import com.elleng.openwithotherbrowser.data.VerifiedRule
import com.elleng.openwithotherbrowser.databinding.ActivityDomainRulesBinding
import com.elleng.openwithotherbrowser.databinding.DialogAddDomainRuleBinding
import com.elleng.openwithotherbrowser.databinding.ItemAppDomainAddBinding
import com.elleng.openwithotherbrowser.databinding.ItemAppDomainRowBinding
import com.elleng.openwithotherbrowser.databinding.ItemAppGroupHeaderBinding
import com.elleng.openwithotherbrowser.databinding.ItemVerifiedMasterBinding
import com.elleng.openwithotherbrowser.ui.base.Md3
import com.elleng.openwithotherbrowser.ui.base.SafeDialogs
import com.elleng.openwithotherbrowser.ui.base.SystemBars
import com.elleng.openwithotherbrowser.ui.base.ThemeAttr
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 域名规则（一级页）：**单页双 Tab**，两页共用同一套「按应用分组」列表与多选交互。
 *
 * - 「用户自定义」：用户手写的「域名 → 应用」规则；域名可改名、可新增。
 * - 「系统已验证」：系统 App Links 已通过的「域名 → 应用」；域名来自系统、
 *   不可改名，但**点击域名可更换目标应用**；顶部另有总开关决定是否整体自动采用。
 *
 * 两页结构完全一致：应用为可折叠分组 → 展开后逐条域名 → 点击域名编辑 →
 * 行尾垃圾桶删除 → 长按进入多选（可全选 / 反选 / 批量删除）。
 *
 * 解析优先级：用户自定义规则 > 系统已验证规则 > 全局默认浏览器
 * （见 [com.elleng.openwithotherbrowser.core.PreferredResolver]）。
 */
class DomainRulesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDomainRulesBinding
    private lateinit var store: RuleStore

    /** 多选顶栏（两页共用；刷新 / 切换 Tab 时 finish） */
    private var actionMode: ActionMode? = null

    /** 当前 Tab 依附的分组适配器（两页都复用 [AppGroupAdapter]） */
    private var groupAdapter: AppGroupAdapter? = null

    /** 用户自定义页已展开的分组（包名） */
    private var userExpanded: Set<String> = emptySet()

    /**
     * 用户是否手动展开/收起过分组（审查 P1-9）：与集合内容解耦——
     * 全部收起后集合也为空，不能据此误判「从未交互」而重新全部展开。
     */
    private var userToggledExpansion = false

    /** 系统已验证页已展开的分组（包名） */
    private var verifiedExpanded: Set<String> = emptySet()

    /** 新增域名后要滚动到的分组（应用包名），在列表重建时消费一次 */
    private var pendingScrollPackage: String? = null

    /** 已验证页：规则 id → 域名（多选批量删除时需要域名来写排除集） */
    private var verifiedDomainById: Map<Long, String> = emptyMap()

    /** 当前 Tab：0 = 用户自定义；1 = 系统已验证 */
    private var currentTab = TAB_USER

    /** 已验证页的渐进加载任务：切 Tab / 重新加载时取消，避免旧任务往新列表里塞数据 */
    private var verifiedLoadJob: Job? = null

    /** 加载代号：每次重新加载递增，协程据此判断自己是否已过期 */
    private var verifiedGeneration = 0L

    /** 用户自定义页加载代号（审查 #7：与已验证页对称，切 Tab 后旧协程的回填作废） */
    private var userGeneration = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDomainRulesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        SystemBars.enableEdgeToEdge(this)
        SystemBars.applySystemBarInsets(binding.root)

        store = RuleStore(this)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        // 展开 / 收起分组时的行增删与位移动画：略快于默认值，跟着手指走不显拖沓
        binding.recyclerView.itemAnimator = DefaultItemAnimator().apply {
            addDuration = 180L
            removeDuration = 150L
            moveDuration = 200L
            changeDuration = 160L
        }

        currentTab = savedInstanceState?.getInt(KEY_TAB) ?: TAB_USER
        // 审查 #7：两个页的分组折叠集合随转屏保存，否则旋转后全部收起
        savedInstanceState?.getStringArrayList(KEY_USER_EXPANDED)?.let {
            userExpanded = it.toSet()
        }
        userToggledExpansion = savedInstanceState?.getBoolean(KEY_USER_TOGGLED) ?: false
        savedInstanceState?.getStringArrayList(KEY_VERIFIED_EXPANDED)?.let {
            verifiedExpanded = it.toSet()
        }
        setupTabs()

        binding.fab.setOnClickListener { showAddRuleDialog() }
        // 已验证页多选的批量开关：悬浮按钮直接执行，不再进「更多」菜单
        binding.fabEnableSelected.setOnClickListener { applyBatchEnabled(true) }
        binding.fabDisableSelected.setOnClickListener { applyBatchEnabled(false) }
        // 数据加载统一放在 onResume（onCreate 后必走）
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
        outState.putStringArrayList(KEY_USER_EXPANDED, ArrayList(userExpanded))
        outState.putBoolean(KEY_USER_TOGGLED, userToggledExpansion)
        outState.putStringArrayList(KEY_VERIFIED_EXPANDED, ArrayList(verifiedExpanded))
    }

    // ================================================================ Tab

    private fun setupTabs() {
        binding.tabLayout.addTab(binding.tabLayout.newTab().setText(R.string.tab_user_rules))
        binding.tabLayout.addTab(binding.tabLayout.newTab().setText(R.string.tab_verified_rules))
        // 先选中（此时尚未挂监听，不会触发重复 load），再挂监听
        binding.tabLayout.getTabAt(currentTab.coerceIn(TAB_USER, TAB_VERIFIED))?.select()
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (tab.position == currentTab) return
                currentTab = tab.position
                actionMode?.finish()
                applyTabUi()
                load()
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        applyTabUi()
    }

    /** 按当前 Tab 切换底部按钮与工具栏菜单（页首总开关已并入列表，随列表滚动） */
    private fun applyTabUi() {
        updateFabVisibility()
        invalidateOptionsMenu()
    }

    /**
     * 底部悬浮按钮的显隐：
     * - 「新增域名」只在用户自定义页、且不在多选态时出现；
     * - 「批量打开 / 关闭」只在已验证页的多选态出现（用户页该场景是批量删除，留在顶栏）。
     */
    private fun updateFabVisibility() {
        val selecting = actionMode != null
        val verified = currentTab == TAB_VERIFIED
        binding.fab.visibility = if (!selecting && !verified) View.VISIBLE else View.GONE
        binding.batchActions.visibility = if (selecting && verified) View.VISIBLE else View.GONE
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_domain_rules, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.menu_reset_verified)?.isVisible = currentTab == TAB_VERIFIED
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_reset_verified) {
            confirmResetVerified()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    // ================================================================ 加载

    private fun load() {
        if (currentTab == TAB_VERIFIED) {
            // 切到已验证页：立即让用户页的加载失效，避免旧协程把用户规则
            // 覆盖到已验证页的列表上（审查 #7 的加载竞态）
            userGeneration++
            loadVerified()
        } else {
            // 切到用户页：立即让已验证页的渐进加载失效，避免旧协程继续占用/刷新数据
            verifiedLoadJob?.cancel()
            verifiedGeneration++
            loadUserRules()
        }
    }

    // ---------------------------------------------------------------- 用户自定义

    private fun loadUserRules() {
        // 刷新会重建适配器，存活的选中态随之失效
        actionMode?.finish()
        binding.emptyText.visibility = View.GONE
        val gen = ++userGeneration
        lifecycleScope.launch(Dispatchers.IO) {
            val rules = store.all()
            // 分组构建含逐包 getPackageInfo + 图标解码（重活），一并留在后台线程（审查 #13）
            val groups = if (rules.isEmpty()) emptyList() else buildUserGroups(rules)
            withContext(Dispatchers.Main) {
                // 代际 + 当前 Tab 双重校验：切走后回来的旧协程不再写列表（审查 #7）
                if (gen != userGeneration || currentTab != TAB_USER) return@withContext
                populateByApp(groups)
            }
        }
    }

    /** 用户规则按应用分组（含图标解码，须在后台线程调用） */
    private fun buildUserGroups(rules: List<DomainRule>): List<AppGroup> {
        val cache = HashMap<String, AppInfo?>()
        return rules.groupBy { it.packageName }
            .map { (pkg, pkgRules) ->
                val info = cache.getOrPut(pkg) { AppResolver.byPackage(this, pkg) }
                AppGroup(
                    packageName = pkg,
                    label = info?.label ?: pkg,
                    icon = info?.icon,
                    // 组内域名按字母序，展开后逐条展示
                    rules = pkgRules.sortedBy { it.domain }
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun populateByApp(groups: List<AppGroup>) {
        if (groups.isEmpty()) {
            groupAdapter = null
            binding.recyclerView.adapter = null
            binding.emptyText.setText(R.string.app_rules_empty)
            binding.emptyText.visibility = View.VISIBLE
            return
        }
        binding.emptyText.visibility = View.GONE

        // 首次进入（用户尚未手动折叠过任何分组）时默认全部展开；
        // 一旦用户有过折叠/展开操作（含全部收起），则尊重其选择（审查 P1-9）。
        val initialExpanded = if (!userToggledExpansion) {
            groups.map { it.packageName }.toSet()
        } else {
            userExpanded
        }

        val adapter = AppGroupAdapter(
            initialGroups = groups,
            initialExpanded = initialExpanded,
            onEditRule = ::showEditRuleDialog,
            onDeleteRule = ::confirmDeleteDomain,
            onAddDomain = { group ->
                // 多选态里点「添加域名」：先收起多选顶栏再进输入框，语义上已离开选择上下文
                actionMode?.finish()
                showAddRuleDialog(
                    preselected = AppInfo(group.packageName, group.label, group.icon)
                )
            },
            onExpandedChanged = {
                userExpanded = it
                userToggledExpansion = true
            },
            onLongClick = ::onGroupLongClickAt,
            isSelecting = { actionMode != null },
            onSelectionChanged = { updateActionModeTitle() }
        )
        groupAdapter = adapter
        binding.recyclerView.adapter = adapter

        // 新增域名后，把该应用的分组滚到顶部，用户能立刻看到刚添加的条目
        pendingScrollPackage?.let { pkg ->
            pendingScrollPackage = null
            val index = adapter.headerPosition(pkg)
            if (index >= 0) {
                (binding.recyclerView.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(index, 0)
            }
        }
    }

    // ---------------------------------------------------------------- 系统已验证

    /**
     * 已验证页渐进加载（不再「全部加载完才统一显示」）：
     * ① 立刻挂一个只有页首总开关行的空适配器 + 加载提示，切过去马上就有响应；
     * ② 本地库已有内容逐组追加显示——每解析完一个应用就 append 一行；
     * ③ 后台再与系统对齐（已跳过图标加载），完成后按差异补齐或重建。
     *
     * [verifiedGeneration] + [verifiedLoadJob] 保证切 Tab / 重新加载时旧协程不会污染新列表。
     */
    private fun loadVerified() {
        verifiedLoadJob?.cancel()
        val gen = ++verifiedGeneration
        actionMode?.finish()
        binding.emptyText.visibility = View.GONE

        if (!VerifiedHandlers.isSupported()) {
            groupAdapter = null
            binding.recyclerView.adapter = null
            binding.emptyText.setText(R.string.not_supported_verified)
            binding.emptyText.visibility = View.VISIBLE
            return
        }
        // 主开关关闭：不读系统也不读库，但页首总开关行必须保留（否则关掉就再也打不开）
        if (!Prefs.isVerifiedEnabled(this)) {
            populateVerifiedGroups(emptyList(), hintRes = R.string.verified_disabled_hint)
            return
        }

        // ① 立即挂空列表，页面马上可见
        populateVerifiedGroups(emptyList(), hintRes = R.string.verified_loading)
        val adapter = groupAdapter ?: return

        verifiedLoadJob = lifecycleScope.launch(Dispatchers.IO) {
            // ② 本地库先出内容，逐条显示，无需等待耗时的系统枚举
            val local = store.allVerified()
            emitVerifiedProgressively(local, gen, adapter)
            if (gen != verifiedGeneration) return@launch

            // ③ 与系统对齐：新增补进来、失效的删掉，用户改过的目标应用/启用态由 syncVerified 保留。
            //    runCatching：启动同步与本页同步可能同时写库（SQLITE_BUSY），失败时沿用已有库。
            runCatching {
                val entries = VerifiedHandlers.getVerifiedEntries(this@DomainRulesActivity)
                store.syncVerified(entries)
            }
            if (gen != verifiedGeneration) return@launch

            val fresh = store.allVerified()
            when {
                fresh == local -> withContext(Dispatchers.Main) {
                    finishVerifiedLoading(gen, adapter)
                }
                // 首次进入（本地库为空）：同步结果同样逐条显示
                local.isEmpty() -> emitVerifiedProgressively(fresh, gen, adapter)
                // 库有增删且用户已在看内容：整体重建一次
                else -> {
                    val groups = buildVerifiedGroups(fresh)
                    withContext(Dispatchers.Main) {
                        if (gen == verifiedGeneration) populateVerifiedGroups(groups)
                    }
                }
            }
        }
    }

    /**
     * 逐组构建并追加：每解析完一个应用（含图标）就切主线程 append 一行，
     * 用户看到的是「加载一条显示一条」，而不是全部完成后一次性出现。
     *
     * 展示顺序仍按应用名称排序：先用轻量的 getApplicationLabel 预取名称（不加载图标），
     * 排好序后再逐组加载图标，避免为了排序而预先解码所有图标。
     */
    private suspend fun emitVerifiedProgressively(
        rules: List<VerifiedRule>, gen: Long, adapter: AppGroupAdapter
    ) {
        val byPkg = rules.groupBy { it.packageName }
        val ordered = byPkg.keys.sortedBy { lightLabel(it).lowercase() }
        for (pkg in ordered) {
            if (gen != verifiedGeneration) return
            val info = if (pkg.isEmpty()) null else AppResolver.byPackage(this, pkg)
            val group = AppGroup(
                packageName = pkg,
                label = info?.label ?: lightLabel(pkg),
                icon = info?.icon,
                rules = byPkg.getValue(pkg).sortedBy { it.domain }
            )
            withContext(Dispatchers.Main) {
                if (gen != verifiedGeneration || groupAdapter !== adapter) return@withContext
                adapter.addGroup(group)
                // 批量开关需要 id → 域名映射，随追加同步补充
                verifiedDomainById = verifiedDomainById +
                    group.rules.associate { it.id to it.domain }
                binding.emptyText.visibility = View.GONE
            }
        }
        withContext(Dispatchers.Main) { finishVerifiedLoading(gen, adapter) }
    }

    /** 加载收尾：确属空列表才显示「未发现」，否则隐藏加载提示 */
    private fun finishVerifiedLoading(gen: Long, adapter: AppGroupAdapter) {
        if (gen != verifiedGeneration || groupAdapter !== adapter) return
        if (adapter.itemCount <= 1) { // 只剩页首总开关行
            binding.emptyText.setText(R.string.no_verified_handlers)
            binding.emptyText.visibility = View.VISIBLE
        } else {
            binding.emptyText.visibility = View.GONE
        }
    }

    /** 轻量取应用名（不加载图标），仅用于渐进加载前确定展示顺序 */
    private fun lightLabel(pkg: String): String {
        if (pkg.isEmpty()) return getString(R.string.verified_unknown_app)
        return runCatching {
            val pm = packageManager
            val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
    }

    /** 已验证规则按应用分组（同一应用多域名合并为一个可折叠分组） */
    private fun buildVerifiedGroups(rules: List<VerifiedRule>): List<AppGroup> {
        // 同一应用通常对应多个域名，按包名缓存避免重复 getPackageInfo
        val cache = HashMap<String, AppInfo?>()
        return rules.groupBy { it.packageName }
            .map { (pkg, pkgRules) ->
                val info = cache.getOrPut(pkg) {
                    if (pkg.isEmpty()) null else AppResolver.byPackage(this, pkg)
                }
                AppGroup(
                    packageName = pkg,
                    label = info?.label ?: pkg.ifEmpty { getString(R.string.verified_unknown_app) },
                    icon = info?.icon,
                    rules = pkgRules.sortedBy { it.domain }
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * 渲染已验证页列表。
     *
     * 列表首行恒为「自动采用已验证的应用」总开关（随列表滚动），
     * 因此即使没有任何分组（总开关关闭 / 一个都没同步到）也要挂上适配器，
     * 否则开关会跟着列表一起消失。
     *
     * @param hintRes 非 0 时空列表下方显示该提示文案
     */
    private fun populateVerifiedGroups(groups: List<AppGroup>, hintRes: Int = 0) {
        // 批量开关需要把选中 id 还原成域名
        verifiedDomainById = groups.flatMap { group -> group.rules }
            .associate { it.id to it.domain }

        val adapter = AppGroupAdapter(
            initialGroups = groups,
            // 已验证页应用数量多，默认折叠，便于按应用快速定位；用户展开后记住其选择
            initialExpanded = verifiedExpanded,
            onEditRule = ::showChangeVerifiedApp,
            // 已验证页不删除，只启用 / 停用：不传 onDeleteRule，改传开关回调
            onDeleteRule = null,
            showSwitches = true,
            onToggleRule = ::toggleVerifiedRule,
            onToggleGroup = ::toggleVerifiedGroup,
            // 已验证域名来自系统，不支持手动新增
            onAddDomain = null,
            onExpandedChanged = { verifiedExpanded = it },
            onLongClick = ::onGroupLongClickAt,
            isSelecting = { actionMode != null },
            onSelectionChanged = { updateActionModeTitle() },
            showMasterRow = true,
            masterChecked = { Prefs.isVerifiedEnabled(this) },
            onMasterToggled = { checked ->
                Prefs.setVerifiedEnabled(this, checked)
                load()
            }
        )
        groupAdapter = adapter
        binding.recyclerView.adapter = adapter

        if (hintRes != 0) {
            binding.emptyText.setText(hintRes)
            binding.emptyText.visibility = View.VISIBLE
        } else if (groups.isEmpty()) {
            binding.emptyText.setText(R.string.no_verified_handlers)
            binding.emptyText.visibility = View.VISIBLE
        } else {
            binding.emptyText.visibility = View.GONE
        }
    }

    /** 只重读本地库（不重新与系统同步），用于改目标应用 / 批量开关后的轻量刷新；同样逐条显示 */
    private fun reloadVerifiedFromDb() {
        verifiedLoadJob?.cancel()
        val gen = ++verifiedGeneration
        actionMode?.finish()
        populateVerifiedGroups(emptyList(), hintRes = R.string.verified_loading)
        val adapter = groupAdapter ?: return
        verifiedLoadJob = lifecycleScope.launch(Dispatchers.IO) {
            emitVerifiedProgressively(store.allVerified(), gen, adapter)
        }
    }

    /** 更改某已验证域名的目标应用（在候选应用里选一个，落库为「用户改写」） */
    private fun showChangeVerifiedApp(rule: DomainRuleLike) {
        lifecycleScope.launch {
            // buildConfiguredApps 是全量 PM 枚举 + 图标解码（审查 #13），放后台线程
            val candidates = withContext(Dispatchers.IO) { buildConfiguredApps() }.toMutableList()
            // 当前目标若不在候选池（例如系统应用），补进来，避免选中项丢失
            if (rule.packageName.isNotEmpty() &&
                candidates.none { it.packageName == rule.packageName }
            ) {
                withContext(Dispatchers.IO) {
                    AppResolver.byPackage(this@DomainRulesActivity, rule.packageName)?.let {
                        candidates.add(it)
                        candidates.sortBy { app -> app.label.lowercase() }
                    }
                }
            }
            if (candidates.isEmpty()) {
                Toast.makeText(this@DomainRulesActivity, R.string.no_apps_for_domain, Toast.LENGTH_SHORT).show()
                return@launch
            }
            showAppSingleChoiceDialog(
                title = getString(R.string.choose_default_app),
                candidates = candidates,
                selectedIndex = candidates.indexOfFirst { it.packageName == rule.packageName }
            ) { app ->
                lifecycleScope.launch(Dispatchers.IO) {
                    // 保留该条原有的启用态（当前 UI 不再提供单条开关，默认为启用）
                    val enabled = store.verifiedForDomain(rule.domain)?.enabled ?: true
                    store.upsertVerified(rule.domain, app.packageName, enabled)
                    withContext(Dispatchers.Main) { reloadVerifiedFromDb() }
                }
            }
        }
    }

    /** 单条域名开关：落库后同步适配器本地状态（不重建列表，避免滚动跳动） */
    private fun toggleVerifiedRule(rule: DomainRuleLike, enabled: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            store.setVerifiedEnabled(rule.domain, enabled)
            withContext(Dispatchers.Main) { groupAdapter?.setRuleEnabled(rule.id, enabled) }
        }
    }

    /** 整应用开关：一次切换该应用名下全部域名 */
    private fun toggleVerifiedGroup(group: AppGroup, enabled: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            store.setVerifiedEnabledForPackage(group.packageName, enabled)
            withContext(Dispatchers.Main) { groupAdapter?.setGroupEnabled(group.packageName, enabled) }
        }
    }

    /** 重置为系统当前验证结果：清空排除集与本地改动，再按系统重新灌入 */
    private fun confirmResetVerified() {
        SafeDialogs.show(this) {
            MaterialAlertDialogBuilder(this@DomainRulesActivity)
                .setTitle(R.string.reset_verified_title)
                .setMessage(R.string.reset_verified_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.reset_verified_action) { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        store.deleteAllVerified()
                        withContext(Dispatchers.Main) { load() }
                    }
                }
                .create()
        }
    }

    // ================================================================ 新增规则（用户自定义）

    /**
     * 域名规则弹窗（新增 / 编辑共用）。
     *
     * 布局见 `dialog_add_domain_rule.xml`：第一行域名输入，第二行应用卡片；
     * 点击卡片弹出应用单选，选择后把卡片就地更新为「图标 + 应用名 + 包名」。
     *
     * @param preselected 预选应用：从分组「添加域名」进来是该分组应用；
     *                    编辑态是当前规则的目标应用；从 FAB 进来为 null。
     * @param rule 非 null = 编辑已有规则（预填域名 + 预选应用 + 保留删除入口）。
     */
    private fun showRuleDialog(preselected: AppInfo? = null, rule: DomainRuleLike? = null) {
        val dialogBinding = DialogAddDomainRuleBinding.inflate(layoutInflater)
        var picked: AppInfo? = preselected
        rule?.let {
            dialogBinding.domainInput.setText(it.domain)
            dialogBinding.domainInput.setSelection(it.domain.length)
        }

        fun renderPicked(app: AppInfo?) {
            if (app?.icon == null) {
                dialogBinding.appIcon.setImageResource(R.drawable.ic_language_24)
                // 占位矢量自带 ?attr/colorOnSurfaceVariant 着色；这里同步设置 ImageView
                // tint 只为统一旧布局语义，选中真实应用时必须用 Compat 方法彻底清除，
                // 否则 AppCompat 保存的内部 tint 会把彩色应用图标染成单色剪影。
                ImageViewCompat.setImageTintList(
                    dialogBinding.appIcon,
                    android.content.res.ColorStateList.valueOf(
                        ThemeAttr.color(dialogBinding.root, Md3.ON_SURFACE_VARIANT)
                    )
                )
            } else {
                dialogBinding.appIcon.setImageDrawable(app.icon)
                ImageViewCompat.setImageTintList(dialogBinding.appIcon, null)
            }
            dialogBinding.appName.text =
                app?.label?.takeIf { it.isNotEmpty() } ?: getString(R.string.add_rule_app_placeholder)
            dialogBinding.appSummary.text =
                app?.packageName?.takeIf { it.isNotEmpty() } ?: getString(R.string.add_rule_app_placeholder_hint)
        }
        renderPicked(preselected)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (rule == null) R.string.add_rule_domain_title else R.string.edit_domain_name)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.cancel, null)
        if (rule != null) {
            // 沿用原「编辑域名」弹窗的删除能力，避免改动后无处删除单条规则
            builder.setNeutralButton(R.string.menu_delete) { _, _ -> confirmDeleteDomain(rule) }
        }
        val dialog = builder.setPositiveButton(R.string.ok, null).create()

        // 卡片 → 应用单选（点击即选中，不再二次确认）。
        // 候选池构建是全量 PM 枚举（审查 #13），放后台线程，回来再弹选择框
        dialogBinding.appCard.setOnClickListener {
            lifecycleScope.launch {
                val candidates = withContext(Dispatchers.IO) { buildConfiguredApps() }
                withContext(Dispatchers.Main) {
                    if (candidates.isEmpty()) {
                        Toast.makeText(this@DomainRulesActivity, R.string.no_apps_for_domain, Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    showAppSingleChoiceDialog(
                        title = getString(R.string.choose_default_app),
                        candidates = candidates,
                        selectedIndex = candidates.indexOfFirst { it.packageName == picked?.packageName }
                    ) { app ->
                        picked = app
                        renderPicked(app)
                    }
                }
            }
        }

        // 确定按钮自己接管：校验不通过时不关闭弹窗（域名空 / 没选应用）
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val host = extractHost(dialogBinding.domainInput.text?.toString().orEmpty())
                if (host.isEmpty()) {
                    Toast.makeText(this, R.string.can_not_input_empty_char, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val app = picked
                if (app == null) {
                    Toast.makeText(this, R.string.add_rule_app_required, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                if (rule == null) commitRule(host, app) else commitRuleEdit(rule, host, app)
            }
        }
        SafeDialogs.show(this, dialog)
    }

    /** FAB / 分组「添加域名」入口 */
    private fun showAddRuleDialog(preselected: AppInfo? = null) = showRuleDialog(preselected = preselected)

    /** 点击域名行：预填当前域名与目标应用，复用同一个弹窗，用户点应用卡片即可改绑 */
    private fun showEditRuleDialog(rule: DomainRuleLike) {
        lifecycleScope.launch {
            // byPackage 含图标解码，放后台线程；卸载 / 不可见时退回包名占位，仍允许改绑
            val info = withContext(Dispatchers.IO) {
                AppResolver.byPackage(this@DomainRulesActivity, rule.packageName)
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                showRuleDialog(
                    preselected = info ?: AppInfo(rule.packageName, rule.packageName, null),
                    rule = rule
                )
            }
        }
    }

    /** 落库一条「域名 → 应用」：已存在同域名的其他应用时先确认，避免悄悄抢规则 */
    private fun commitRule(host: String, app: AppInfo) {
        lifecycleScope.launch {
            // 库查询放后台线程（审查 #13）
            val existing = withContext(Dispatchers.IO) { store.ruleForDomain(host) }
            when {
                existing == null -> {
                    withContext(Dispatchers.IO) { store.insert(host, app.packageName) }
                    expandAndReload(app.packageName)
                }
                // 同一应用下已有该域名：什么都不用做，只需展开给人看
                existing.packageName == app.packageName -> expandAndReload(app.packageName)
                else -> confirmTakeOver(host, app.packageName, app.label)
            }
        }
    }

    /**
     * 域名已被其他应用占用时，确认改为当前应用打开。
     *
     * @param deletedRuleId 编辑态改名抢占时，原规则仍挂在旧域名下，需一并删除，
     *                      否则改名后会留下两条指向同一应用的重复规则。
     */
    private fun confirmTakeOver(
        domain: String, newPackage: String, newLabel: String, deletedRuleId: Long? = null
    ) {
        SafeDialogs.show(this) {
            MaterialAlertDialogBuilder(this@DomainRulesActivity)
                .setTitle(R.string.domain_exists_confirm_title)
                .setMessage(getString(R.string.domain_exists_confirm_message, domain, newLabel))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok) { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        store.deleteByDomain(domain)
                        if (deletedRuleId != null) store.delete(listOf(deletedRuleId))
                        store.insert(domain, newPackage)
                        withContext(Dispatchers.Main) { expandAndReload(newPackage) }
                    }
                }
                .create()
        }
    }

    // ================================================================ 编辑 / 删除（用户自定义）

    /**
     * 提交编辑：域名可改名、应用可改绑，两者可同时生效。
     *
     * 无冲突时原地 update（保留规则 id）；域名撞到别的规则时走抢占确认，
     * 并删掉旧域名下的原规则，避免改名后遗留一条重复规则。
     */
    private fun commitRuleEdit(rule: DomainRuleLike, host: String, app: AppInfo) {
        lifecycleScope.launch {
            val conflicting = withContext(Dispatchers.IO) {
                store.ruleForDomain(host)?.takeIf { it.id != rule.id }
            }
            if (conflicting != null) {
                confirmTakeOver(host, app.packageName, app.label, deletedRuleId = rule.id)
                return@launch
            }
            withContext(Dispatchers.IO) {
                if (host != rule.domain || app.packageName != rule.packageName) {
                    store.update(rule.id, host, app.packageName)
                }
            }
            // 旧应用分组保持展开（改名/改绑后原分组可能消失），新应用分组滚动到可见处
            userExpanded = userExpanded + rule.packageName + app.packageName
            expandAndReload(app.packageName)
        }
    }

    /** 删除单条域名规则（行尾图标 / 编辑弹窗的「删除」） */
    private fun confirmDeleteDomain(rule: DomainRuleLike) {
        SafeDialogs.show(this) {
            MaterialAlertDialogBuilder(this@DomainRulesActivity)
                .setTitle(R.string.delete_domain_rule_title)
                .setMessage(getString(R.string.delete_domain_rule_message, rule.domain))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.menu_delete) { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        store.delete(listOf(rule.id))
                        withContext(Dispatchers.Main) { load() }
                    }
                }
                .create()
        }
    }

    /** 展开指定应用的分组、把列表滚到它并刷新（保证新加的域名可见） */
    private fun expandAndReload(packageName: String) {
        userExpanded = userExpanded + packageName
        pendingScrollPackage = packageName
        load()
    }

    // ================================================================ 多选顶栏

    /** 长按进入多选：长按分组头 = 选中该应用全部规则，长按域名行 = 选中单条 */
    private fun onGroupLongClickAt(position: Int) {
        groupAdapter?.toggle(position)
        ensureActionMode()
    }

    private fun ensureActionMode() {
        if (actionMode == null) actionMode = startActionMode(actionModeCallback)
        // 进入多选：整体重绑，统一隐藏删除图标，避免首条长按选中的行残留删除图标
        groupAdapter?.refresh()
        updateActionModeTitle()
        // 已验证页此时亮出「打开 / 关闭」悬浮按钮，新增按钮让位
        updateFabVisibility()
    }

    /**
     * 批量启用 / 停用当前选中的已验证规则。
     *
     * 已验证页没有「删除」语义：删掉一条只是本地不再自动采用，与「关闭开关」
     * 完全等价，而关闭还可以随时再打开，因此批量操作只做开 / 关。
     */
    private fun applyBatchEnabled(enabled: Boolean) {
        val ids = groupAdapter?.selectedIds().orEmpty()
        if (ids.isEmpty()) {
            actionMode?.finish()
            return
        }
        val domains = ids.mapNotNull { verifiedDomainById[it] }
        lifecycleScope.launch(Dispatchers.IO) {
            domains.forEach { domain -> store.setVerifiedEnabled(domain, enabled) }
            withContext(Dispatchers.Main) {
                domains.forEach { domain ->
                    // 按域名反查 id（批量开关后逐行就地刷新）
                    groupAdapter?.setRuleEnabledByDomain(domain, enabled)
                }
                actionMode?.finish()
            }
        }
    }

    private fun updateActionModeTitle() {
        val adapter = groupAdapter ?: return
        actionMode?.title = "${adapter.selectedCount()}/${adapter.totalItemCount()}"
    }

    private val actionModeCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            // 已验证页只做批量打开 / 关闭；用户页才是删除
            val menuRes = if (currentTab == TAB_VERIFIED) {
                R.menu.menu_list_action_verified
            } else {
                R.menu.menu_list_action
            }
            mode.menuInflater.inflate(menuRes, menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            return when (item.itemId) {
                R.id.menu_delete -> {
                    // 仅用户自定义页有删除（已验证页改为开关 + 批量打开/关闭）
                    if (currentTab == TAB_USER) {
                        val ids = groupAdapter?.selectedIds().orEmpty()
                        if (ids.isNotEmpty()) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                store.delete(ids)
                                withContext(Dispatchers.Main) {
                                    mode.finish()
                                    load()
                                }
                            }
                        } else {
                            mode.finish()
                        }
                    }
                    true
                }
                R.id.menu_select_all -> {
                    groupAdapter?.selectAll(true)
                    updateActionModeTitle()
                    true
                }
                R.id.menu_invert_select -> {
                    groupAdapter?.invertSelection()
                    updateActionModeTitle()
                    true
                }
                else -> false
            }
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            groupAdapter?.clearSelection()
            // 退出多选：收掉批量按钮，恢复「新增域名」
            updateFabVisibility()
        }
    }

    // ================================================================ 候选应用 / 选择弹窗

    /** 候选 = 已配置规则的应用 ∪ 全部「能处理链接」的 App（浏览器 + 非浏览器深链 App，如酷安） */
    private fun buildConfiguredApps(): List<AppInfo> {
        val map = LinkedHashMap<String, AppInfo>()
        AppResolver.linkHandlers(this).forEach { map[it.packageName] = it }
        store.all().map { it.packageName }.distinct().forEach { pkg ->
            if (pkg !in map) AppResolver.byPackage(this, pkg)?.let { map[it.packageName] = it }
        }
        // 已验证规则改过目标应用后，该应用也应出现在候选里（避免下拉里看不到当前值）
        store.allVerified().map { it.packageName }.distinct().forEach { pkg ->
            if (pkg.isNotEmpty() && pkg !in map) {
                AppResolver.byPackage(this, pkg)?.let { map[it.packageName] = it }
            }
        }
        return map.values.sortedBy { it.label.lowercase() }
    }

    /**
     * 带应用图标的单选弹窗：点击条目立即生效并关闭（无确定/取消按钮）。
     *
     * @param selectedIndex 当前已选中的应用下标（-1 表示无）；弹窗打开后会把该项
     *                  滚动到列表中部，避免列表较长时选中项看不见、用户找不到位置。
     */
    private fun showAppSingleChoiceDialog(
        title: CharSequence,
        candidates: List<AppInfo>,
        selectedIndex: Int,
        showRadio: Boolean = true,
        onPick: (AppInfo) -> Unit
    ) {
        val adapter = AppSingleChoiceAdapter(candidates, selectedIndex, showRadio)
        // 统一走 SafeDialogs 生命周期守护：转屏 / Activity 异常销毁时自动 dismiss，
        // 避免直接 .show() 引发 BadTokenException / 窗口泄漏（审查 P0#4）
        val dialog = SafeDialogs.show(this) {
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setAdapter(adapter) { _, which ->
                    candidates.getOrNull(which)?.let(onPick)
                }
                .create()
        }
        // 把当前已选应用滚到列表中部，长列表时也能直接看到选中位置
        if (showRadio && selectedIndex in candidates.indices) {
            centerSelectedInDialog(dialog, adapter, selectedIndex)
        }
    }

    /** 弹窗列表打开后，将指定下标的条目滚动到可视区中部（避免选中项落在屏幕外） */
    private fun centerSelectedInDialog(
        dialog: androidx.appcompat.app.AlertDialog,
        adapter: BaseAdapter,
        index: Int
    ) {
        val listView = dialog.listView ?: return
        listView.post {
            val sample = adapter.getView(index, null, listView)
            sample.measure(
                MeasureSpec.makeMeasureSpec(listView.width.coerceAtLeast(0), MeasureSpec.AT_MOST),
                MeasureSpec.UNSPECIFIED
            )
            val itemH = sample.measuredHeight
            listView.setSelectionFromTop(index, maxOf(0, (listView.height - itemH) / 2))
        }
    }

    // ================================================================ 输入处理

    /** 从用户输入里提取纯 host（收敛至 LinkParser，审查 P2#5） */
    private fun extractHost(input: String): String = LinkParser.extractHost(input)

    companion object {
        /** 域名管理页的 preset 包名（供 DomainNameActivity 复用） */
        const val EXTRA_RULE_PACKAGE = "RULE_PACKAGE"

        private const val TAB_USER = 0
        private const val TAB_VERIFIED = 1
        private const val KEY_TAB = "domain_rules_tab"
        private const val KEY_USER_EXPANDED = "domain_rules_user_expanded"
        private const val KEY_USER_TOGGLED = "domain_rules_user_toggled"
        private const val KEY_VERIFIED_EXPANDED = "domain_rules_verified_expanded"
    }
}

/**
 * 按应用分组的数据：应用 + 名下规则（[DomainRuleLike] 让用户规则与已验证规则共用本结构）。
 */
data class AppGroup(
    val packageName: String,
    val label: String,
    val icon: android.graphics.drawable.Drawable?,
    val rules: List<DomainRuleLike>
)

/** 分组适配器的多选操作（两页共用，供 ActionMode 调用） */
interface SelectableGroupAdapter {
    fun toggle(position: Int)
    fun selectAll(value: Boolean)
    fun invertSelection()
    fun clearSelection()
    fun selectedCount(): Int
    fun totalItemCount(): Int
    fun selectedIds(): List<Long>
    fun headerPosition(packageName: String): Int
    fun refresh()
}

/**
 * 按应用视图：应用为**可折叠分组**，展开后直接在组内管理域名。
 *
 * 用户自定义与系统已验证两页共用本适配器，仅通过回调区分：
 * - 用户页：点击域名 = 改名；组内有「添加域名」行；删除走 table1。
 * - 已验证页：点击域名 = 更换目标应用；无「添加域名」行；删除走 verified_rules + 排除集。
 *
 * 三种行拍平在同一个列表里（只需一个 Adapter，展开后组内行与分组头混排）：
 * - 分组头（[Row.Header]）：点击 = 展开 / 收起；长按 = 多选该组全部规则
 * - 域名行（[Row.RuleRow]）：点击 = 编辑；行尾按钮 = 删除；长按 = 多选单条
 * - 添加行（[Row.AddRow]）：为该应用新增域名，仅展开时出现（已验证页不提供）
 *
 * 多选以「规则 id」为单位：分组头的选中态由组内规则是否全选推导，
 * 长按分组头即整组选中，避免逐条勾选。
 */
class AppGroupAdapter(
    initialGroups: List<AppGroup>,
    initialExpanded: Set<String>,
    private val onEditRule: (DomainRuleLike) -> Unit,
    /** null = 该页不提供删除（系统已验证页用开关代替删除） */
    private val onDeleteRule: ((DomainRuleLike) -> Unit)? = null,
    /** true = 行尾用开关代替垃圾桶（系统已验证页） */
    private val showSwitches: Boolean = false,
    private val onToggleRule: ((DomainRuleLike, Boolean) -> Unit)? = null,
    private val onToggleGroup: ((AppGroup, Boolean) -> Unit)? = null,
    /** null = 该页不支持「添加域名」（系统已验证页） */
    private val onAddDomain: ((AppGroup) -> Unit)? = null,
    private val onExpandedChanged: (Set<String>) -> Unit = {},
    private val onLongClick: (Int) -> Unit = {},
    private val isSelecting: () -> Boolean = { false },
    private val onSelectionChanged: () -> Unit = {},
    /** true = 列表首行插入「自动采用已验证的应用」总开关（随列表滚动） */
    private val showMasterRow: Boolean = false,
    /** 总开关当前状态（每次绑定都现读，避免外部改动后残留旧值） */
    private val masterChecked: () -> Boolean = { true },
    private val onMasterToggled: ((Boolean) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>(), SelectableGroupAdapter {

    /** 展开的分组包名（由 Activity 传入并在变化时回写，增删后保持展开态） */
    private val expanded = initialExpanded.toMutableSet()

    /** 多选：选中的规则 id */
    private val selected = mutableSetOf<Long>()

    /**
     * 开关的本地即时状态（id → 是否启用）。
     * 切换开关时先改这里再精确刷新对应行，避免整表重建导致滚动跳动 / 闪烁。
     */
    private val enabledById = mutableMapOf<Long, Boolean>()

    /** 读取某条的实际启用态（优先本地覆盖，其次数据源） */
    private fun isRuleEnabled(rule: DomainRuleLike): Boolean =
        enabledById[rule.id] ?: rule.enabled

    /** 分组列表：内部持有可变副本，支持渐进加载时逐组追加 */
    private val groups: MutableList<AppGroup> = initialGroups.toMutableList()

    /** 全部规则 id（全选 / 反选 / 计数用；addGroup 时同步补充） */
    private val allRuleIds: MutableList<Long> =
        groups.flatMap { group -> group.rules.map { it.id } }.toMutableList()

    /** 拍平后的行；折叠状态变化时重建 */
    private var rows: List<Row> = buildRows()

    private sealed class Row {
        /** 页首总开关行（仅已验证页）：随列表滚动，不占固定头部 */
        object Master : Row()
        class Header(val group: AppGroup) : Row()
        class RuleRow(val group: AppGroup, val rule: DomainRuleLike) : Row()
        class AddRow(val group: AppGroup) : Row()
    }

    private fun buildRows(): List<Row> {
        val list = ArrayList<Row>(allRuleIds.size + groups.size + 1)
        if (showMasterRow) list.add(Row.Master)
        groups.forEach { group ->
            list.add(Row.Header(group))
            if (group.packageName in expanded) {
                group.rules.forEach { list.add(Row.RuleRow(group, it)) }
                if (onAddDomain != null) list.add(Row.AddRow(group))
            }
        }
        return list
    }

    /**
     * 渐进加载：在列表末尾追加一个分组，只精确通知新增的那几行，
     * 不整表重绘，用户能一条条看到条目出现。
     */
    fun addGroup(group: AppGroup) {
        val oldSize = rows.size
        groups.add(group)
        allRuleIds.addAll(group.rules.map { it.id })
        rows = buildRows()
        val added = rows.size - oldSize
        if (added > 0) notifyItemRangeInserted(oldSize, added)
    }

    // ------------------------------------------------------------ 折叠

    /**
     * 展开 / 收起指定位置的分组头。
     *
     * 只对变化的那一段发**精确通知**（insert / remove），让 RecyclerView 的
     * ItemAnimator 能跑插入 / 移除 / 后续行位移动画。
     *
     * @return 操作后是否处于展开态（供调用方同步箭头方向）
     */
    fun toggleExpandAt(position: Int): Boolean {
        val header = rows.getOrNull(position) as? Row.Header ?: return false
        val pkg = header.group.packageName
        val expand = pkg !in expanded
        if (expand) expanded.add(pkg) else expanded.remove(pkg)

        // 展开会插入「域名行 × N（+ 添加行）」，收起则整段移除
        val childCount = header.group.rules.size + if (onAddDomain != null) 1 else 0
        rows = buildRows()
        if (childCount > 0) {
            if (expand) {
                notifyItemRangeInserted(position + 1, childCount)
            } else {
                notifyItemRangeRemoved(position + 1, childCount)
            }
        }
        onExpandedChanged(expanded.toSet())
        return expand
    }

    /** 该分组头在拍平列表中的位置（-1 = 未找到），供新增后滚动定位 */
    override fun headerPosition(packageName: String): Int =
        rows.indexOfFirst { it is Row.Header && it.group.packageName == packageName }

    // ------------------------------------------------------------ 列表

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is Row.Master -> TYPE_MASTER
        is Row.Header -> TYPE_HEADER
        is Row.RuleRow -> TYPE_RULE
        is Row.AddRow -> TYPE_ADD
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_MASTER -> MasterHolder(ItemVerifiedMasterBinding.inflate(inflater, parent, false))
            TYPE_HEADER -> HeaderHolder(ItemAppGroupHeaderBinding.inflate(inflater, parent, false))
            TYPE_RULE -> RuleHolder(ItemAppDomainRowBinding.inflate(inflater, parent, false))
            else -> AddHolder(ItemAppDomainAddBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Master -> (holder as MasterHolder).bind()
            is Row.Header -> (holder as HeaderHolder).bind(row.group)
            is Row.RuleRow -> (holder as RuleHolder).bind(row.group, row.rule)
            is Row.AddRow -> (holder as AddHolder).bind(row.group)
        }
    }

    // ------------------------------------------------------------ 多选

    /** 长按 / 多选态点击：分组头 = 整组，域名行 = 单条。
     *  只影响一两行的选中变化用**精确通知**（审查 P2 闪烁）：整表 notifyDataSetChanged
     *  会让所有可见行重绘、列表闪一下。 */
    override fun toggle(position: Int) {
        when (val row = rows.getOrNull(position)) {
            is Row.Header -> {
                val ids = row.group.rules.map { it.id }
                if (ids.isNotEmpty() && ids.all { it in selected }) {
                    selected.removeAll(ids.toSet())
                } else {
                    selected.addAll(ids)
                }
                notifyItemChanged(position)
                // 组内可见的域名行选中态也要同步
                rows.forEachIndexed { idx, r ->
                    if (r is Row.RuleRow && r.group.packageName == row.group.packageName) {
                        notifyItemChanged(idx)
                    }
                }
            }
            is Row.RuleRow -> {
                val id = row.rule.id
                if (!selected.remove(id)) selected.add(id)
                notifyItemChanged(position)
                // 所属分组头的全选推导态同步
                val headerPos = rows.indexOfFirst {
                    it is Row.Header && it.group.packageName == row.group.packageName
                }
                if (headerPos >= 0) notifyItemChanged(headerPos)
            }
            else -> return
        }
        onSelectionChanged()
    }

    override fun selectAll(value: Boolean) {
        selected.clear()
        if (value) selected.addAll(allRuleIds)
        refresh()
        onSelectionChanged()
    }

    override fun invertSelection() {
        val next = allRuleIds.filterNot { it in selected }
        selected.clear()
        selected.addAll(next)
        refresh()
        onSelectionChanged()
    }

    override fun clearSelection() {
        selected.clear()
        refresh()
    }

    override fun selectedCount(): Int = selected.size

    override fun totalItemCount(): Int = allRuleIds.size

    override fun selectedIds(): List<Long> = allRuleIds.filter { it in selected }

    /** 整体重绑（进入 / 退出多选、选中态变化时用） */
    override fun refresh() = notifyDataSetChanged()

    /** 切换单条开关后就地刷新该行与所属分组头（分组头状态取决于组内是否全部启用） */
    fun setRuleEnabled(ruleId: Long, enabled: Boolean) {
        enabledById[ruleId] = enabled
        val rulePos = rows.indexOfFirst { it is Row.RuleRow && it.rule.id == ruleId }
        if (rulePos >= 0) notifyItemChanged(rulePos)
        val headerPos = rows.indexOfFirst {
            it is Row.Header && it.group.rules.any { r -> r.id == ruleId }
        }
        if (headerPos >= 0) notifyItemChanged(headerPos)
    }

    /** 按域名切换单条开关（批量开关时 id 已不在手边，按域名定位） */
    fun setRuleEnabledByDomain(domain: String, enabled: Boolean) {
        val id = rows.firstOrNull { it is Row.RuleRow && it.rule.domain.equals(domain, true) }
            ?.let { (it as Row.RuleRow).rule.id } ?: return
        setRuleEnabled(id, enabled)
    }

    /** 整应用开关：更新组内全部规则的本地状态并刷新该组可见行 */
    fun setGroupEnabled(packageName: String, enabled: Boolean) {
        val group = groups.firstOrNull { it.packageName == packageName } ?: return
        group.rules.forEach { enabledById[it.id] = enabled }
        rows.forEachIndexed { index, row ->
            val inGroup = when (row) {
                is Row.Master -> false
                is Row.Header -> row.group.packageName == packageName
                is Row.RuleRow -> row.group.packageName == packageName
                is Row.AddRow -> row.group.packageName == packageName
            }
            if (inGroup) notifyItemChanged(index)
        }
    }

    // ------------------------------------------------------------ 行绑定

    /** MD3 选中态：secondaryContainer 底色；未选中恢复行本身的点按涟漪 */
    private fun bindSelected(rowView: View, selectedNow: Boolean) {
        if (selectedNow) {
            rowView.setBackgroundColor(ThemeAttr.color(rowView, Md3.SECONDARY_CONTAINER))
        } else {
            rowView.background = ThemeAttr.drawable(
                rowView, android.R.attr.selectableItemBackground
            )
        }
    }

    /** 页首总开关行：标题 + 说明 + 开关同属一行，随列表一起滚动 */
    inner class MasterHolder(private val binding: ItemVerifiedMasterBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind() {
            binding.masterSwitch.setOnCheckedChangeListener(null)
            binding.masterSwitch.isChecked = masterChecked()
            binding.masterSwitch.setOnCheckedChangeListener { _, checked ->
                onMasterToggled?.invoke(checked)
            }
            // 整行点击等同切换开关（多选态下不参与多选，也不做任何事）
            itemView.setOnClickListener {
                if (!isSelecting()) binding.masterSwitch.toggle()
            }
        }
    }

    inner class HeaderHolder(private val binding: ItemAppGroupHeaderBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(group: AppGroup) {
            if (group.icon != null) {
                binding.appIcon.setImageDrawable(group.icon)
            } else {
                // 应用已卸载：退回系统默认图标，行首不留空
                binding.appIcon.setImageResource(android.R.drawable.sym_def_app_icon)
            }
            binding.appText.text = group.label
            // 绑定（含滚动复用）时立即定位箭头，避免复用瞬间从 0° 转过来
            binding.chevron.animate().cancel()
            val isExpanded = group.packageName in expanded
            bindExpandedState(group, isExpanded)
            binding.chevron.rotation = if (isExpanded) 180f else 0f

            // 整应用开关（仅已验证页）：勾选 = 该应用名下全部域名启用
            if (showSwitches) {
                binding.groupSwitch.visibility = View.VISIBLE
                // 多选态保留开关显示（否则看不出这组是开还是关），
                // 但只作状态展示：吃掉点击会让用户误以为能就地切换，
                // 故置为不可点击，触摸落到整行上去做选中 / 取消选中。
                val selecting = isSelecting()
                binding.groupSwitch.isClickable = !selecting
                binding.groupSwitch.isFocusable = !selecting
                binding.groupSwitch.setOnCheckedChangeListener(null)
                binding.groupSwitch.isChecked =
                    group.rules.isNotEmpty() && group.rules.all { isRuleEnabled(it) }
                binding.groupSwitch.setOnCheckedChangeListener { _, checked ->
                    onToggleGroup?.invoke(group, checked)
                }
            } else {
                binding.groupSwitch.visibility = View.GONE
            }

            bindSelected(itemView, group.rules.isNotEmpty() && group.rules.all { it.id in selected })

            // 箭头单独响应展开 / 收起：多选态下整行点击是「选中整组」，
            // 只有走箭头才能把组展开、进而逐条选单个域名（与用户自定义页一致）
            binding.chevron.setOnClickListener { toggleExpandOf(group) }

            itemView.setOnClickListener {
                val position = bindingAdapterPosition
                when {
                    position == RecyclerView.NO_POSITION -> Unit
                    // 多选态：点击 = 选中 / 取消整组
                    isSelecting() -> toggle(position)
                    else -> toggleExpandOf(group)
                }
            }
            itemView.setOnLongClickListener {
                onLongClick(bindingAdapterPosition)
                true
            }
        }

        /** 展开 / 收起该分组（整行与箭头共用；多选态只有箭头会走到这里） */
        private fun toggleExpandOf(group: AppGroup) {
            val position = bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return
            val nowExpanded = toggleExpandAt(position)
            // 头行不会因插入 / 移除而被重新绑定，摘要与箭头就地更新
            bindExpandedState(group, nowExpanded)
            binding.chevron.animate()
                .rotation(if (nowExpanded) 180f else 0f)
                .setDuration(CHEVRON_DURATION_MS)
                .setInterpolator(
                    com.google.android.material.animation.AnimationUtils
                        .FAST_OUT_SLOW_IN_INTERPOLATOR
                )
                .start()
        }

        /** 摘要文案与无障碍描述随折叠态切换（箭头动画由调用方决定是否播放） */
        private fun bindExpandedState(group: AppGroup, isExpanded: Boolean) {
            val ctx = itemView.context
            binding.summaryText.text = if (isExpanded) {
                ctx.getString(R.string.app_group_domain_count, group.rules.size)
            } else {
                // 收起时用域名预览代替计数，不用展开就能看到配了哪些域名
                group.rules.joinToString("、") { it.domain }
            }
            itemView.contentDescription = ctx.getString(
                if (isExpanded) R.string.app_group_collapse else R.string.app_group_expand,
                group.label
            )
        }
    }

    inner class RuleHolder(private val binding: ItemAppDomainRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(group: AppGroup, rule: DomainRuleLike) {
            binding.domainText.text = rule.domain
            bindSelected(itemView, rule.id in selected)
            val selecting = isSelecting()

            // 用户页：行尾垃圾桶删除；已验证页不提供删除
            binding.deleteButton.visibility =
                if (!selecting && onDeleteRule != null) View.VISIBLE else View.GONE
            binding.deleteButton.setOnClickListener { onDeleteRule?.invoke(rule) }

            // 已验证页：行尾开关（多选态保留显示，但只作状态展示、不可点，触摸交给整行选中）
            if (showSwitches) {
                binding.ruleSwitch.visibility = View.VISIBLE
                binding.ruleSwitch.isClickable = !selecting
                binding.ruleSwitch.isFocusable = !selecting
                binding.ruleSwitch.setOnCheckedChangeListener(null)
                binding.ruleSwitch.isChecked = isRuleEnabled(rule)
                binding.ruleSwitch.setOnCheckedChangeListener { _, checked ->
                    onToggleRule?.invoke(rule, checked)
                }
            } else {
                binding.ruleSwitch.visibility = View.GONE
            }

            itemView.setOnClickListener {
                if (isSelecting()) toggle(bindingAdapterPosition) else onEditRule(rule)
            }
            itemView.setOnLongClickListener {
                onLongClick(bindingAdapterPosition)
                true
            }
        }
    }

    inner class AddHolder(binding: ItemAppDomainAddBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(group: AppGroup) {
            // 多选态也保留这一行：点了先退出多选再添加。
            itemView.setOnClickListener { onAddDomain?.invoke(group) }
        }
    }

    companion object {
        private const val TYPE_MASTER = 3
        private const val TYPE_HEADER = 0
        private const val TYPE_RULE = 1
        private const val TYPE_ADD = 2

        /** 折叠箭头翻转时长，与下方列表项的插入 / 移除动画节奏保持一致 */
        private const val CHEVRON_DURATION_MS = 180L
    }
}

/**
 * 选应用弹窗的单选列表：应用图标 + 名称 + 右侧单选圆钮。
 * 配合 MaterialAlertDialogBuilder.setAdapter 使用，点击整行即选中。
 *
 * @param showRadio 是否在右侧显示单选圆钮。false 时仅展示「图标 + 名称」。
 */
class AppSingleChoiceAdapter(
    private val items: List<AppInfo>,
    private val selectedIndex: Int,
    private val showRadio: Boolean = true
) : android.widget.BaseAdapter() {

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): AppInfo = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(parent.context)
            .inflate(R.layout.item_app_single_choice, parent, false)
        val app = getItem(position)
        val iconView = view.findViewById<android.widget.ImageView>(R.id.appIcon)
        // 「无」(空包名) 无应用图标，用圆圈+斜杠的禁止图标占位
        if (app.packageName.isEmpty()) {
            iconView.setImageResource(R.drawable.ic_no_browser)
        } else {
            iconView.setImageDrawable(app.icon)
        }
        view.findViewById<TextView>(R.id.appLabel).text = app.label
        // 第二行：包名（小号、浅一级弱化）。
        // 「无」项无包名、「用本应用下载」（内置下载器伪包名）都不是真实应用，隐藏第二行。
        val pkgView = view.findViewById<TextView>(R.id.appPackage)
        val noRealPackage = app.packageName.isEmpty() ||
            app.packageName == com.elleng.openwithotherbrowser.ui.base.BaseResolveActivity.OUR_DOWNLOADER
        if (noRealPackage) {
            pkgView.visibility = View.GONE
        } else {
            pkgView.visibility = View.VISIBLE
            pkgView.text = app.packageName
        }
        val radio = view.findViewById<com.google.android.material.radiobutton.MaterialRadioButton>(
            R.id.appRadio
        )
        radio.visibility = if (showRadio) View.VISIBLE else View.GONE
        radio.isChecked = showRadio && position == selectedIndex
        return view
    }
}
