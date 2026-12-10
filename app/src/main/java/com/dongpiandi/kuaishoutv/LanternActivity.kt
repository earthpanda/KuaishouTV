package com.dongpiandi.kuaishoutv

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Toast
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.leanback.widget.ViewHolderTask
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.dongpiandi.kuaishoutv.databinding.ActivityLanternBinding
import com.dongpiandi.kuaishoutv.databinding.ItemVideoCardBinding
import com.dongpiandi.kuaishoutv.databinding.ItemAccountVideoBinding
import kotlinx.coroutines.launch
import com.dongpiandi.kuaishoutv.network.KuaishouSession
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveCategory
import com.dongpiandi.kuaishoutv.HomeSection as Section

internal data class CardItem(val id: String, val title: String, val author: String, val cover: String?, val url: String,
    val video: ShortVideo? = null, val liveRoom: LiveRoom? = null, val live: Boolean = false)
internal object PlaybackQueue {
    var items = emptyList<CardItem>()
    var index = 0
    var homeFeed: HomeViewModel? = null
}

class LanternActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityLanternBinding
    private lateinit var loadingIndicator: PageLoadingIndicator
    private val homeViewModel by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer { HomeViewModel((application as KuaishouTvApplication).content) }
        })[HomeViewModel::class.java]
    }
    private var accountSelected = false
    private var openingRecommendations = false
    private var returningFromRecommendations = false
    private var pendingShortcutPlayback: Section? = null
    private var pendingAccountWatchFocus: Section? = null
    private var nextAutoLoadMs = 0L
    private var nextRecommendationAutoLoadMs = 0L
    private var pendingRecommendationGridEntry = false
    private var recommendationFirstId: String? = null
    private var recommendationFocusId: String? = null
    private var recommendationFooterTailId: String? = null
    private var recommendationRestoreId: String? = null
    private var recommendationPlayerOpen = false
    private var awaitedRecommendationRefresh: Long? = null
    private var retryExplicitRecommendationRefresh = false
    private var recommendationOkTarget: View? = null
    private var recommendationLongPress = false
    private val recommendationLongOk = Runnable {
        if (!recommendationLongPress && recommendationOkTarget?.hasFocus() == true) {
            recommendationLongPress = true
            refreshRecommendations()
        }
    }
    private val recommendationScrollIdle = Runnable {
        val grid = binding.list
        if (recommendationSelected && grid.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
            requestMoreFromList(lastVisibleRow(grid))
        }
    }
    private val adapter = HomeRowAdapter(::playCard)
    private val liveAdapter = HomeRowAdapter(::playCard)
    private val accountAdapter = HomeRowAdapter(::playCard)
    private val navigationImagePause by lazy { NavigationImagePause(this) }
    private val listEntryAnchors = mutableMapOf<Section, View>()
    private var lastSearchKeyword = ""
    private val searchEnabled get() = resources.getBoolean(R.bool.lantern_search_enabled)
    private val searchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(SearchActivity.EXTRA_KEYWORD)?.let { lastSearchKeyword = it }
    }
    private val login get() = (application as KuaishouTvApplication).login
    private var loginInProgress = false
    private val loginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        loginInProgress = false
        if (result.resultCode == RESULT_OK) {
            homeViewModel.onSessionChanged(refreshRecommendations = true)
            if (accountSelected) refreshAccount() else load()
        } else {
            renderPage(homeViewModel.state.value)
        }
    }
    private val activeGrid get() = if (!accountSelected && section == Section.LIVE) binding.liveList else binding.list
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized) {
            if (dispatchLiveCategoryDirection(event)) return true
            if (dispatchRecommendationKey(event)) return true
            val grid = activeGrid
            grid.onContentGridKey(event)
            if (event.action == KeyEvent.ACTION_UP) {
                (if (grid === binding.list) binding.liveList else binding.list).onContentGridKey(event)
            }
            navigationImagePause.onKeyEvent(event, grid)
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                showAccountTabs && binding.mine.hasFocus()
            ) {
                if (event.repeatCount > 0) return true
                if (binding.accountSignIn.isShown && binding.accountSignIn.requestFocus()) return true
                if (focusAccountSection() || binding.accountLogout.requestFocus()) return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                event.repeatCount == 0 && showAccountTabs && tabForSection(section).hasFocus() &&
                focusAccountWatch()
            ) return true
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (binding.accountWatch.hasFocus() && focusAccountSection()) return true
                val focused = grid.findFocus()
                if (focused != null && grid.findContainingViewHolder(focused)?.bindingAdapterPosition == 0) {
                    // A held Up stops at the first row. A fresh press returns to the list's entry control.
                    if (event.repeatCount > 0) return true
                    if (returnFocusAboveList()) {
                        grid.cancelContentGridKey()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private val recommendationSelected get() = !accountSelected && section == Section.RECOMMEND

    private fun dispatchRecommendationKey(event: KeyEvent): Boolean {
        if (!recommendationSelected) return false
        val page = homeViewModel.state.value
        val focus = currentFocus
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            focus === binding.recommend && page.loading && page.cards.isEmpty()
        ) {
            pendingRecommendationGridEntry = true
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && binding.recommendationFooter.isShown) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && focus === binding.recommendationAction) {
                val tail = page.cards.indexOfLast { it.id == recommendationFooterTailId }
                val next = if (tail >= 0) page.cards.getOrNull(tail + 1) else null
                if (next != null) {
                    restoreRecommendationPosition(page, next.id)
                } else {
                    requestMoreFromList(page.cards.lastIndex / VIDEO_GRID_COLUMNS)
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && focus === binding.recommendationAction) {
                val id = recommendationFocusId ?: page.cards.lastOrNull()?.id
                if (id != null) restoreRecommendationPosition(page, id)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && binding.list.hasFocus()) {
                val row = focus?.let(binding.list::findContainingViewHolder)?.bindingAdapterPosition
                val lastRow = page.cards.lastIndex / VIDEO_GRID_COLUMNS
                if (row == lastRow) {
                    requestMoreFromList(lastRow)
                    if (binding.recommendationAction.requestFocus()) {
                        recommendationFooterTailId = page.cards.lastOrNull()?.id
                        return true
                    }
                }
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) refreshRecommendations()
            return true
        }
        if (event.keyCode !in recommendationOkKeys) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (focus == null || !focus.isClickable ||
                (focus !== binding.recommend && focus !== binding.feedRetry &&
                    focus !== binding.recommendationAction && !binding.list.hasFocus())
            ) return false
            recommendationOkTarget = focus
            recommendationLongPress = false
            binding.root.postDelayed(recommendationLongOk, ViewConfiguration.getLongPressTimeout().toLong())
        } else if (event.action == KeyEvent.ACTION_DOWN && event.isLongPress) {
            recommendationLongOk.run()
        } else if (event.action == KeyEvent.ACTION_UP) {
            val target = recommendationOkTarget ?: return false
            recommendationOkTarget = null
            binding.root.removeCallbacks(recommendationLongOk)
            if (!recommendationLongPress && !event.isCanceled && target.hasFocus()) {
                if (page.error != null && binding.list.hasFocus()) binding.recommendationAction.performClick()
                else target.performClick()
            }
            return true
        }
        return recommendationOkTarget != null
    }

    private fun refreshRecommendations() {
        if (!recommendationSelected) return
        val before = homeViewModel.state.value.recommendationRefreshId
        if (homeViewModel.refreshRecommendations()) awaitedRecommendationRefresh = before
    }

    private fun dispatchLiveCategoryDirection(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || !binding.liveCategoryStrip.isShown) return false
        val focused = currentFocus
        val row = binding.liveCategoryItems
        if (focused === binding.live && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            return focusLiveCategory()
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && binding.feedRetry.hasFocus()) {
            return focusLiveCategory()
        }
        if (focused !is TextView || focused.parent !== row) return false
        val target = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> row.findViewById<View>(focused.nextFocusLeftId)
            KeyEvent.KEYCODE_DPAD_RIGHT -> row.findViewById<View>(focused.nextFocusRightId)
            KeyEvent.KEYCODE_DPAD_UP -> binding.live
            KeyEvent.KEYCODE_DPAD_DOWN -> if (binding.feedRetry.isShown) binding.feedRetry else binding.liveList
            else -> return false
        }
        // HorizontalScrollView can otherwise run its own arrow-key focus search.
        if (target != null && target !== focused && target.requestFocus()) {
            if (target.parent === row) target.performClick()
            logLiveCategoryFocus(focused, target)
        }
        return true
    }

    private fun focusLiveCategory(): Boolean {
        val preferred = liveCategoryChips[liveCategoryId]
        val fallback = liveCategoryChips.values.firstOrNull()
        val previous = currentFocus
        val target = when {
            preferred?.requestFocus() == true -> preferred
            fallback !== preferred && fallback?.requestFocus() == true -> fallback
            else -> return false
        }
        logLiveCategoryFocus(previous, target)
        return true
    }

    private fun logLiveCategoryFocus(from: View?, to: View) {
        val source = (from as? TextView)?.text ?: "房间列表"
        val destination = (to as? TextView)?.text ?: "房间列表"
        android.util.Log.d("LanternCategoryFocus", "$source -> $destination")
    }

    private fun returnFocusAboveList(): Boolean {
        if (showAccountTabs) return focusAccountSection() || binding.mine.requestFocus()
        if (section == Section.LIVE && binding.liveCategoryStrip.isShown) {
            if (focusLiveCategory()) return true
        }
        val anchor = listEntryAnchors[section]
        if (anchor != null && anchor.isShown && anchor.requestFocus()) return true
        return tabForSection(section).requestFocus() || (accountSelected && binding.mine.requestFocus())
    }

    private fun focusAccountSection(): Boolean {
        val tab = tabForSection(accountSection)
        return binding.accountSections.isShown && tab.isShown && tab.requestFocus()
    }

    private fun focusAccountWatch(): Boolean {
        if (binding.accountWatch.isShown) return binding.accountWatch.requestFocus()
        val page = homeViewModel.state.value
        if (page.section != section || !page.loading || page.cards.isNotEmpty()) return false
        pendingAccountWatchFocus = section
        return true
    }

    private fun tabForSection(section: Section): View =
        when (section) {
            Section.RECOMMEND -> binding.recommend
            Section.LIVE -> binding.live
            Section.SEARCH -> binding.search
            Section.WORKS -> binding.works
            Section.LIKED -> binding.liked
            Section.FAVORITES -> binding.favorites
            Section.HISTORY -> binding.history
        }
    private fun playCard(index: Int) {
        val page = homeViewModel.state.value
        if (page.section != section || page.cards.getOrNull(index) == null) return
        openPlayer(page, index)
    }

    private fun openPlayer(page: HomePageState, index: Int) {
        if (recommendationSelected && page.section == Section.RECOMMEND) {
            recommendationPlayerOpen = true
            recommendationFocusId = page.cards[index].id
        }
        PlaybackQueue.items = page.cards
        PlaybackQueue.index = index
        PlaybackQueue.homeFeed = homeViewModel.takeIf { page.section.continuesInPlayer }
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastSearchKeyword = savedInstanceState?.getString(SearchActivity.EXTRA_KEYWORD).orEmpty()
        binding = ActivityLanternBinding.inflate(layoutInflater)
        binding.search.isVisible = searchEnabled
        binding.live.isVisible = true   // 上游默认关掉直播入口，这里打开以便实测快手直播链路
        binding.accountLogout.isVisible = false
        setContentView(binding.root)
        KuaishouSession.warmup(this) {
            if (!isDestroyed && !accountSelected && section == Section.RECOMMEND) homeViewModel.retryRecommendationAfterWarmup()
        }
        binding.root.post { if (!isFinishing && !isDestroyed) PlaybackBootstrap.prepare(applicationContext, lifecycleScope) }
        loadingIndicator = PageLoadingIndicator(this, binding.status, followStatusLoading = false)
        binding.list.configureContentGrid(rows = true)
        binding.liveList.configureContentGrid(rows = true)
        binding.list.adapter = adapter
        binding.liveList.adapter = liveAdapter
        val entryControls = setOf(binding.live, binding.recommend, binding.follow, binding.mine, binding.search,
            binding.works, binding.liked, binding.favorites, binding.history, binding.accountLogout)
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
            if (oldFocus != null && oldFocus in entryControls && newFocus != null &&
                activeGrid.findFocus() === newFocus) {
                listEntryAnchors[section] = oldFocus
            }
            if (recommendationSelected && newFocus != null && binding.list.findFocus() === newFocus) {
                adapter.focusedCardId(binding.list)?.let { recommendationFocusId = it }
                binding.list.findContainingViewHolder(newFocus)?.let { requestMoreFromList(it.bindingAdapterPosition) }
            }
        }
        binding.list.requestCardPrewarm()
        val paginationListener = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (recyclerView === activeGrid && newState == RecyclerView.SCROLL_STATE_IDLE) {
                    navigationImagePause.resumeWhenIdle(recyclerView)
                    if (recommendationSelected) scheduleRecommendationScrollIdle()
                }
            }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (recyclerView !== activeGrid) return
                if (dy > 0) requestMoreFromList(lastVisibleRow(recyclerView))
                if (recommendationSelected && dy != 0) scheduleRecommendationScrollIdle()
            }
        }
        binding.list.addOnScrollListener(paginationListener)
        binding.liveList.addOnScrollListener(paginationListener)
        renderLiveCategories(emptyList())
        // 网页版式自动刷新：推荐页空闲/为空时每 45 秒补一次，接口限流恢复后能自愈出内容
        val refreshTicker = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                if (!accountSelected && section == Section.RECOMMEND && homeViewModel.state.value.cards.isEmpty()) {
                    retryFeed()
                }
                binding.root.postDelayed(this, 45_000L)
            }
        }
        binding.root.postDelayed(refreshTicker, 45_000L)
        binding.recommend.setOnClickListener { selectFeed(Section.RECOMMEND) }
        binding.recommendationAction.setOnClickListener {
            val page = homeViewModel.state.value
            if (page.error != null && !retryExplicitRecommendationRefresh) homeViewModel.retryRecommendationPagination()
            else refreshRecommendations()
        }
        binding.follow.setOnClickListener {
            if (!KuaishouSession.hasWwwLogin()) {
                Toast.makeText(this, "请按快手官网提示登录后查看关注", Toast.LENGTH_SHORT).show()
            }
            startActivity(Intent(this, FollowActivity::class.java))
        }
        binding.feedRetry.setOnClickListener { retryFeed() }
        binding.accountSignIn.setOnClickListener { openLogin() }
        binding.accountSignIn.nextFocusUpId = binding.mine.id
        binding.search.setOnClickListener { showSearch() }
        binding.live.setOnClickListener { selectFeed(Section.LIVE) }
        binding.mine.setOnClickListener {
            if (!accountSelected) selectAccount()
            else refreshAccount()
        }
        binding.accountRetry.setOnClickListener {
            binding.mine.requestFocus()
            if (!login.hasSession() || homeViewModel.profile.value == HomeProfileState.SessionExpired) openLogin()
            else refreshAccount()
        }
        binding.accountWatch.setOnClickListener {
            if (binding.accountWatch.hasFocus()) binding.mine.requestFocus()
            openingRecommendations = true
            binding.accountWatch.isVisible = false
            binding.status.text = "正在加载…"
            homeViewModel.show(Section.RECOMMEND)
            homeViewModel.retryEmptyFeed()
            renderPage(homeViewModel.state.value)
        }
        Section.accountSections.forEach { target ->
            val tab = tabForSection(target)
            tab.nextFocusUpId = binding.mine.id
            tab.setOnClickListener {
                selectAccountSection(target)
                if (showAccountTabs && section == target && !focusAccountWatch() && target == Section.LIKED) {
                    homeViewModel.retryEmptyFeed()
                }
            }
            tab.setOnFocusChangeListener { _, focused ->
                if (focused) selectAccountSection(target)
            }
        }
        binding.accountLogout.setOnClickListener {
            pendingShortcutPlayback = null
            binding.mine.requestFocus()
            binding.accountLogout.isEnabled = false
            lifecycleScope.launch {
                try {
                    login.clear()
                    homeViewModel.onSessionChanged(refreshRecommendations = false)
                    KuaishouSession.warmup(this@LanternActivity)
                    if (accountSelected) {
                        binding.mine.requestFocus()
                        refreshAccount()
                    } else load()
                } finally {
                    binding.accountLogout.isEnabled = true
                }
            }
        }
        binding.recommend.requestFocus()
        binding.live.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(Section.LIVE) }
        binding.recommend.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(Section.RECOMMEND) }
        binding.mine.setOnFocusChangeListener { _, focused -> if (focused && !accountSelected) selectAccount() }
        load()
        val restoredShortcut = savedInstanceState?.getString(HomeShortcut.ACTION_EXTRA)
        handleNavigation(intent, restoredShortcut)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { homeViewModel.state.collect(::renderPage) }
                launch { homeViewModel.profile.collect(::renderAccountProfile) }
                launch { homeViewModel.liveCategories.collect(::renderLiveCategories) }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SearchActivity.EXTRA_KEYWORD, lastSearchKeyword)
        val shortcut = HomeShortcut.entries.firstOrNull { it.section == pendingShortcutPlayback }
        outState.putString(HomeShortcut.ACTION_EXTRA, shortcut?.actionId)
        super.onSaveInstanceState(outState)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavigation(intent)
    }

    private fun handleNavigation(intent: Intent, restoredShortcut: String? = null) {
        val actionId = restoredShortcut ?: intent.takeIf { it.action == Intent.ACTION_VIEW }
            ?.getStringExtra(HomeShortcut.ACTION_EXTRA)
        intent.removeExtra(HomeShortcut.ACTION_EXTRA)
        when (val target = HomeShortcut.entries.firstOrNull { it.actionId == actionId }?.section) {
            Section.RECOMMEND, Section.LIVE -> {
                selectFeed(target)
                tabForSection(target).requestFocus()
                pendingShortcutPlayback = target
                renderPage(homeViewModel.state.value)
                return
            }
            Section.HISTORY -> {
                accountSection = Section.HISTORY
                pendingShortcutPlayback = Section.HISTORY
                if (accountSelected) {
                    homeViewModel.clearProfile()
                    refreshAccount()
                } else {
                    selectAccount()
                }
                binding.mine.requestFocus()
                return
            }
            else -> Unit
        }
        when (intent.getStringExtra("open_tab")) {
            "live" -> Toast.makeText(this, R.string.home_shortcut_live_unavailable, Toast.LENGTH_SHORT).show()
            "search" -> showSearch()
            "mine" -> { selectAccount(); binding.mine.requestFocus() }
            "recommend" -> { selectFeed(Section.RECOMMEND); binding.recommend.requestFocus() }
            "follow" -> { binding.follow.requestFocus(); binding.follow.performClick() }
        }
        intent.removeExtra("open_tab")
    }
    override fun onResume() {
        super.onResume()
        if (returningFromRecommendations) {
            returningFromRecommendations = false
            if (showAccountTabs) load()
        }
        if (recommendationPlayerOpen) {
            recommendationPlayerOpen = false
            recommendationRestoreId = recommendationFocusId
            if (recommendationSelected) renderPage(homeViewModel.state.value)
        }
        activeGrid.requestContentCovers()
    }
    override fun onPause() {
        navigationImagePause.release()
        if (::binding.isInitialized) {
            binding.root.removeCallbacks(recommendationLongOk)
            binding.root.removeCallbacks(recommendationScrollIdle)
            recommendationOkTarget = null
            binding.list.cancelContentGridKey()
            binding.liveList.cancelContentGridKey()
        }
        super.onPause()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::binding.isInitialized) return
        if (hasFocus) {
            activeGrid.requestContentCovers()
        } else {
            navigationImagePause.release()
            binding.list.cancelContentGridKey()
            binding.liveList.cancelContentGridKey()
        }
    }
    private var section = Section.RECOMMEND
    private var liveCategoryId: String? = null
    private val liveCategoryChips = mutableMapOf<String?, TextView>()
    private var accountUid = ""
    private enum class AccountState { CHECKING, SIGN_IN, PROFILE, RETRY }
    private var accountState = AccountState.CHECKING
    private var accountSection = Section.HISTORY
    private var accountSections = emptySet<Section>()
    private val showAccountTabs get() = accountSelected && accountState == AccountState.PROFILE
    private fun showActiveGrid() {
        val emptyAccount = showAccountTabs && accountSections.isEmpty()
        val showList = !accountSelected || (showAccountTabs && !emptyAccount)
        val live = !accountSelected && section == Section.LIVE
        binding.accountTabs.isVisible = showAccountTabs
        binding.liveCategoryStrip.isVisible = live
        binding.recommendationFooter.isVisible = recommendationSelected && homeViewModel.state.value.cards.isNotEmpty()
        binding.feedRetry.isVisible = false
        binding.accountLoading.isVisible = accountSelected && accountState == AccountState.CHECKING
        binding.accountRetry.isVisible = accountSelected && accountState == AccountState.RETRY
        binding.accountEmpty.setText(R.string.account_empty)
        binding.accountEmpty.isVisible = emptyAccount
        binding.list.visibility = if (live || !showList) View.INVISIBLE else View.VISIBLE
        binding.liveList.visibility = if (live) View.VISIBLE else View.INVISIBLE
        if (showList) {
            activeGrid.requestCardPrewarm()
            activeGrid.requestContentCovers()
        }
    }

    private fun selectFeed(target: Section) {
        pendingShortcutPlayback = null
        homeViewModel.clearProfile()
        val changed = section != target || accountSelected
        accountSelected = false
        if (changed) {
            section = target
            load()
        } else {
            retryFeed()
        }
    }

    private fun renderLiveCategories(categories: List<LiveCategory>) {
        val row = binding.liveCategoryItems
        fun addChip(gameId: String?, title: String) {
            if (gameId in liveCategoryChips) return
            val chip = layoutInflater.inflate(R.layout.item_live_category, row, false) as TextView
            chip.id = View.generateViewId()
            chip.text = title
            chip.setOnClickListener {
                homeViewModel.loadLiveCategories()
                if (gameId != liveCategoryId) {
                    liveCategoryId = gameId
                    load()
                    binding.liveList.setSelectedPosition(0)
                } else {
                    homeViewModel.retryEmptyFeed()
                }
            }
            row.addView(chip)
            liveCategoryChips[gameId] = chip
        }
        addChip(null, "热门")
        categories.take(LIVE_CATEGORY_COUNT - 1).forEach { addChip(it.id, it.name) }
        val chips = liveCategoryChips.values.toList()
        chips.forEachIndexed { i, chip ->
            chip.nextFocusLeftId = chips[(i + chips.lastIndex) % chips.size].id
            chip.nextFocusRightId = chips[(i + 1) % chips.size].id
            chip.nextFocusUpId = binding.live.id
            chip.nextFocusDownId = binding.liveList.id
        }
        updateLiveCategorySelection()
    }

    private fun updateLiveCategorySelection() {
        liveCategoryChips.forEach { (id, chip) -> chip.isSelected = id == liveCategoryId }
        liveCategoryChips[liveCategoryId]?.let { binding.live.nextFocusDownId = it.id }
    }

    private fun retryFeed() {
        if (section == Section.RECOMMEND) {
            KuaishouSession.warmup(this) {
                if (!isDestroyed && !accountSelected && section == Section.RECOMMEND) homeViewModel.retryRecommendationAfterWarmup()
            }
        }
        homeViewModel.retryEmptyFeed()
    }

    private fun openLogin() {
        if (loginInProgress) return
        loginInProgress = true
        loginLauncher.launch(Intent(this, LoginActivity::class.java))
    }

    private fun selectAccount() {
        if (accountSelected) return
        if (pendingShortcutPlayback != Section.HISTORY) pendingShortcutPlayback = null
        homeViewModel.clearProfile()
        homeViewModel.pauseList()
        accountSelected = true
        binding.live.isSelected = false
        binding.recommend.isSelected = false
        binding.follow.isSelected = false
        binding.mine.isSelected = true
        refreshAccount()
    }

    private fun selectAccountSection(target: Section) {
        if (!showAccountTabs || target !in accountSections || section == target) return
        pendingShortcutPlayback = null
        section = target
        load()
        binding.list.setSelectedPosition(0)
    }

    private fun showSearch() {
        if (!searchEnabled) return
        pendingShortcutPlayback = null
        searchLauncher.launch(Intent(this, SearchActivity::class.java)
            .putExtra(SearchActivity.EXTRA_KEYWORD, lastSearchKeyword))
    }
    private fun refreshAccount() {
        if (homeViewModel.profile.value == HomeProfileState.Loading) return
        openingRecommendations = false
        binding.accountWatch.isVisible = false
        homeViewModel.pauseList()
        loadingIndicator.setLoading(false)
        binding.status.text = ""
        homeViewModel.refreshProfile()
    }

    private fun renderAccountProfile(result: HomeProfileState) {
        if (!accountSelected) return
        when (result) {
            HomeProfileState.Idle -> return
            HomeProfileState.Loading -> accountState = AccountState.CHECKING
            HomeProfileState.SignIn -> accountState = AccountState.SIGN_IN
            HomeProfileState.Failed -> accountState = AccountState.RETRY
            HomeProfileState.SessionExpired -> {
                requireAccountLogin()
                return
            }
            is HomeProfileState.Ready -> {
                val profile = result.profile
                CardImageLoader.loadAvatar(binding.accountAvatar, profile.avatarUrl)
                val signedIn = profile.uid.isNotBlank()
                binding.accountSignIn.isVisible = !signedIn
                binding.accountLogout.isVisible = signedIn
                binding.history.nextFocusRightId = if (signedIn) binding.accountLogout.id else binding.accountSignIn.id
                binding.accountInfo.text = profile.nickname.ifBlank {
                    if (signedIn) getString(R.string.account_default_name) else "未登录"
                }
                val signature = if (!signedIn) "登录后可查看关注视频" else
                    profile.uniqueId.takeIf(String::isNotBlank)?.let { "快手号 $it" }.orEmpty()
                binding.accountSignature.text = signature
                binding.accountSignature.isVisible = signature.isNotEmpty()
                accountSections = result.sections
                binding.works.isVisible = Section.WORKS in accountSections
                binding.liked.isVisible = Section.LIKED in accountSections
                binding.favorites.isVisible = Section.FAVORITES in accountSections
                binding.history.isVisible = Section.HISTORY in accountSections
                accountUid = profile.secUid
                accountState = AccountState.PROFILE
                if (pendingShortcutPlayback == Section.HISTORY && Section.HISTORY !in accountSections) {
                    pendingShortcutPlayback = null
                    Toast.makeText(this, R.string.home_shortcut_history_unavailable, Toast.LENGTH_SHORT).show()
                }
                val selectedSection = accountSection.takeIf { it in accountSections }
                    ?: Section.accountSections.firstOrNull { it in accountSections }
                if (selectedSection != null) {
                    section = selectedSection
                    load()
                } else {
                    showActiveGrid()
                }
                return
            }
        }
        showActiveGrid()
    }

    private fun requireAccountLogin() {
        openingRecommendations = false
        binding.accountWatch.isVisible = false
        binding.mine.requestFocus()
        homeViewModel.pauseList()
        loadingIndicator.setLoading(false)
        accountAdapter.submit(emptyList())
        accountUid = ""
        accountSection = Section.HISTORY
        accountSections = emptySet()
        accountState = AccountState.RETRY
        binding.status.text = ""
        showActiveGrid()
    }
    private fun load() {
        pendingAccountWatchFocus = null
        openingRecommendations = false
        binding.accountWatch.isVisible = false
        binding.recommend.isSelected = section == Section.RECOMMEND
        binding.live.isSelected = section == Section.LIVE
        binding.mine.isSelected = section in Section.accountSections
        nextAutoLoadMs = 0
        if (showAccountTabs) accountSection = section
        binding.works.isSelected = section == Section.WORKS
        binding.favorites.isSelected = section == Section.FAVORITES
        binding.history.isSelected = section == Section.HISTORY
        binding.liked.isSelected = section == Section.LIKED
        showActiveGrid()
        val grid = activeGrid
        val selectedAdapter = if (showAccountTabs) accountAdapter else if (section == Section.LIVE) liveAdapter else adapter
        if (grid.adapter !== selectedAdapter) grid.adapter = selectedAdapter
        if (section == Section.LIVE) {
            homeViewModel.loadLiveCategories()
            updateLiveCategorySelection()
        }
        homeViewModel.show(section, accountUid = accountUid, liveCategoryId = liveCategoryId.takeIf { section == Section.LIVE })
        renderPage(homeViewModel.state.value)
    }

    private fun lastVisibleRow(grid: RecyclerView): Int =
        (0 until grid.childCount).maxOfOrNull { index ->
            val child = grid.getChildAt(index)
            if (child.bottom > grid.paddingTop && child.top < grid.height - grid.paddingBottom) {
                grid.getChildAdapterPosition(child)
            } else RecyclerView.NO_POSITION
        } ?: RecyclerView.NO_POSITION

    private fun scheduleRecommendationScrollIdle() {
        binding.root.removeCallbacks(recommendationScrollIdle)
        binding.root.postDelayed(recommendationScrollIdle, 300)
    }

    private fun requestMoreFromList(lastRow: Int) {
        val page = homeViewModel.state.value
        if (page.section != section || !page.hasMore || page.cards.isEmpty() || lastRow < 0) return
        val lastCard = ((lastRow + 1) * VIDEO_GRID_COLUMNS - 1).coerceAtMost(page.cards.lastIndex)
        if (page.section == Section.RECOMMEND) {
            val totalRows = page.cards.lastIndex / VIDEO_GRID_COLUMNS + 1
            if (page.error != null || page.recommendationRefreshing || lastRow < totalRows - 3) return
            if (!page.loading) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now < nextRecommendationAutoLoadMs) return
                nextRecommendationAutoLoadMs = now + 500L
                android.util.Log.i("KuaishouFeed", "reco prefetch row=${lastRow + 1} totalRows=$totalRows")
            }
            homeViewModel.requestMore(lastCard)
            return
        }
        if (lastCard < page.cards.size - VIDEO_GRID_COLUMNS * 2) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextAutoLoadMs) return
        nextAutoLoadMs = now + 1500
        homeViewModel.requestMore(lastCard)
    }

    private fun renderRecommendation(page: HomePageState) {
        val first = page.cards.firstOrNull()?.id
        if (first != null && recommendationFirstId != null && recommendationFirstId != first) {
            recommendationRestoreId = recommendationRestoreId ?: adapter.focusedCardId(binding.list)
                ?: recommendationFocusId.takeIf { binding.recommendationAction.hasFocus() }
        }
        recommendationFirstId = first
        val refreshed = awaitedRecommendationRefresh?.let { it != page.recommendationRefreshId } == true
        if (!page.recommendationRefreshing && !refreshed && awaitedRecommendationRefresh != null) {
            retryExplicitRecommendationRefresh = page.error != null
            awaitedRecommendationRefresh = null
        }
        adapter.submit(page.cards) {
            if (!recommendationSelected) return@submit
            if (pendingRecommendationGridEntry && first != null) {
                pendingRecommendationGridEntry = false
                if (binding.recommend.hasFocus()) restoreRecommendationPosition(page, first)
            }
            if (refreshed) {
                awaitedRecommendationRefresh = null
                retryExplicitRecommendationRefresh = false
            }
            if (!recommendationPlayerOpen) {
                val anchor = recommendationRestoreId
                recommendationRestoreId = null
                if (anchor != null) restoreRecommendationPosition(
                    page, anchor, requestFocus = !binding.recommendationAction.hasFocus(),
                )
            }
        }
        binding.recommendationFooter.isVisible = page.cards.isNotEmpty()
        binding.recommendationPageStatus.text = when {
            page.recommendationRefreshing -> "正在刷新推荐…"
            page.loading -> "正在加载更多…"
            page.error != null -> "加载失败，按 OK 重试"
            refreshed -> "已刷新"
            page.recommendationUpdated != null -> "已更新 ${page.recommendationUpdated} 条新内容"
            page.noNewCards -> "暂时没有新视频"
            else -> "已加载 ${page.cards.size} 条"
        }
        binding.recommendationAction.text = if (page.error != null) "重试" else "刷新推荐"
    }

    private fun restoreRecommendationPosition(page: HomePageState, id: String, requestFocus: Boolean = true) {
        val index = page.cards.indexOfFirst { it.id == id }
        if (index < 0) return
        if (!requestFocus) {
            binding.list.setSelectedPosition(index / VIDEO_GRID_COLUMNS)
            return
        }
        binding.list.setSelectedPosition(index / VIDEO_GRID_COLUMNS, ViewHolderTask { holder ->
            if (!recommendationSelected) return@ViewHolderTask
            val target = (holder as? HomeRowAdapter.Holder)?.cards?.getOrNull(index % VIDEO_GRID_COLUMNS)
            if (target?.itemId == id) target.root.requestFocus()
        })
    }

    private fun renderPage(page: HomePageState) {
        if (page.section != Section.RECOMMEND || page.error != null) pendingRecommendationGridEntry = false
        if (openingRecommendations && page.section == Section.RECOMMEND) {
            if (page.cards.isNotEmpty()) {
                openingRecommendations = false
                returningFromRecommendations = true
                binding.status.text = ""
                openPlayer(page, 0)
            } else if (!page.loading) {
                load()
                if (!page.requestTimedOut) {
                    android.widget.Toast.makeText(this, R.string.account_recommendations_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        if (page.section != section || (accountSelected && (!showAccountTabs || section !in accountSections))) return
        if (section == Section.LIVE && page.liveCategoryId != liveCategoryId) return
        loadingIndicator.setLoading(page.loading && page.cards.isEmpty())
        if (page.loginExpired && accountSelected) {
            requireAccountLogin()
            return
        }
        if (pendingShortcutPlayback == page.section) {
            if (page.cards.isNotEmpty()) {
                pendingShortcutPlayback = null
                openPlayer(page, 0)
            } else if (!page.loading) {
                pendingShortcutPlayback = null
                val message = when {
                    page.section == Section.RECOMMEND -> R.string.account_recommendations_unavailable
                    page.section == Section.LIVE -> R.string.home_shortcut_live_unavailable
                    page.error != null -> R.string.home_shortcut_history_unavailable
                    else -> R.string.home_shortcut_history_empty
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
        when {
            showAccountTabs -> accountAdapter.submit(page.cards)
            section == Section.LIVE -> liveAdapter.submit(page.cards)
            recommendationSelected -> renderRecommendation(page)
            else -> adapter.submit(page.cards)
        }
        binding.accountWatch.isVisible = showAccountTabs && !page.loading &&
            page.cards.isEmpty() && page.error == null
        if (pendingAccountWatchFocus == page.section && !page.loading) {
            pendingAccountWatchFocus = null
            if (binding.accountWatch.isShown && tabForSection(page.section).hasFocus()) {
                binding.accountWatch.requestFocus()
            }
        }
        if (showAccountTabs && page.section == Section.LIKED) {
            val message = page.error?.takeIf { !page.loading && page.cards.isEmpty() }
                ?.let { getString(R.string.account_liked_load_failed, it) }
            binding.accountEmpty.text = message
            binding.accountEmpty.isVisible = message != null
        }
        val showRetry = !accountSelected && page.cards.isEmpty() && !page.loading &&
            (page.error != null || page.section == Section.RECOMMEND || page.liveCategoryId != null)
        val retry = binding.feedRetry
        val wasFocused = retry.hasFocus()
        retry.isVisible = showRetry
        if (showRetry) {
            retry.nextFocusUpId = tabForSection(page.section).id
            retry.text = when {
                page.error != null -> "加载失败：${page.error}\n按 OK 重试"
                page.section == Section.LIVE -> "此分类暂无直播\n按 OK 重试"
                else -> "暂无推荐内容\n按 OK 重试"
            }
        } else if (wasFocused) {
            tabForSection(page.section).requestFocus()
        }
        val status = when {
            page.requestTimedOut -> page.error.orEmpty()
            page.error != null -> "加载失败：${page.error}"
            page.cards.isEmpty() && page.loading && recommendationSelected -> "正在准备首批 20 条推荐…"
            page.cards.isEmpty() && page.loading -> "正在加载…"
            page.cards.isEmpty() -> "暂无内容，请重试"
            showAccountTabs -> "已加载 ${page.cards.size} 条${if (page.hasMore) " · 还有更多" else ""}"
            page.noNewCards && !page.loading && section.continuesInPlayer -> "暂时没有新内容，可重试"
            section == Section.LIVE -> "直播"
            else -> "推荐"
        }
        if (binding.status.text != status) binding.status.text = status
    }

    private companion object {
        const val LIVE_CATEGORY_COUNT = 12
        val recommendationOkKeys = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
    }
}

internal fun cardForVideo(video: ShortVideo): CardItem? {
    val url = video.playUrls.firstOrNull { it.isNotBlank() } ?: return null
    return CardItem(video.id, video.description, video.authorName, video.coverUrl, url, video = video)
}

internal const val VIDEO_GRID_COLUMNS = 5

private val CARD_DIFF = object : DiffUtil.ItemCallback<CardItem>() {
    override fun areItemsTheSame(oldItem: CardItem, newItem: CardItem) =
        oldItem.id == newItem.id && (oldItem.liveRoom != null) == (newItem.liveRoom != null)
    override fun areContentsTheSame(oldItem: CardItem, newItem: CardItem) = oldItem == newItem
}

internal class VideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<VideoAdapter.Holder>() {
    private val differ = AsyncListDiffer(this, CARD_DIFF)
    private var latest = emptyList<CardItem>()
    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest)
    }
    class Holder(val binding: ItemVideoCardBinding) : RecyclerView.ViewHolder(binding.root), CardCoverHolder {
        val cover = CardCoverState(binding.cover)
        override fun loadPendingCover() = cover.load()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemVideoCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            configureCardFocus(holder.binding.root, holder.binding.tile)
        }
    override fun getItemCount() = differ.currentList.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = differ.currentList[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        val duration = item.video?.durationMs?.takeIf { it > 0 }
        holder.binding.tile.setDuration(duration)
        holder.cover.prepare(item.cover)
        scheduleAttachedCover(holder)
        applyCardFocus(holder.binding.tile, holder.binding.root.hasFocus(), animate = false)
        holder.binding.root.contentDescription = listOfNotNull(item.title.takeIf { it.isNotBlank() }, item.author.takeIf { it.isNotBlank() }, duration?.let(::formatVideoDuration)).joinToString("，")
        holder.binding.root.setOnClickListener {
            val index = holder.bindingAdapterPosition
            val shown = differ.currentList.getOrNull(index)
            val current = latest.getOrNull(index)
            if (index != RecyclerView.NO_POSITION && shown != null && current != null && CARD_DIFF.areItemsTheSame(shown, current)) onClick(index)
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.cover.clear()
        applyCardFocus(holder.binding.tile, focused = false, animate = false)
        super.onViewRecycled(holder)
    }
    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.binding.tile.animate().cancel()
        return !holder.binding.root.hasTransientState()
    }
}

internal class AccountVideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<AccountVideoAdapter.Holder>() {
    private val differ = AsyncListDiffer(this, CARD_DIFF)
    private var latest = emptyList<CardItem>()
    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest)
    }
    class Holder(val binding: ItemAccountVideoBinding) : RecyclerView.ViewHolder(binding.root), CardCoverHolder {
        val cover = CardCoverState(binding.cover)
        override fun loadPendingCover() = cover.load()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemAccountVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            configureCardFocus(holder.binding.root, holder.binding.tile)
        }
    override fun getItemCount() = differ.currentList.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = differ.currentList[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        holder.binding.tile.setDuration(item.video?.durationMs)
        holder.cover.prepare(item.cover)
        scheduleAttachedCover(holder)
        applyCardFocus(holder.binding.tile, holder.binding.root.hasFocus(), animate = false)
        holder.binding.root.setOnClickListener {
            val index = holder.bindingAdapterPosition
            val shown = differ.currentList.getOrNull(index)
            val current = latest.getOrNull(index)
            if (index != RecyclerView.NO_POSITION && shown != null && current != null && CARD_DIFF.areItemsTheSame(shown, current)) onClick(index)
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.cover.clear()
        applyCardFocus(holder.binding.tile, focused = false, animate = false)
        super.onViewRecycled(holder)
    }
    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.binding.tile.animate().cancel()
        return !holder.binding.root.hasTransientState()
    }
}

private val cardFocusInterpolator = android.view.animation.PathInterpolator(0.3f, 0.35f, 0.15f, 0.89f)

internal fun configureCardFocus(
    root: View,
    tile: View,
    showFocus: (Boolean, Boolean) -> Unit = { focused, animate -> applyCardFocus(tile, focused, animate) },
) {
    tile.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
        view.pivotX = (right - left) / 2f
        view.pivotY = (bottom - top).toFloat()
    }
    root.setOnFocusChangeListener { view, focused ->
        val behavior = view.contentGridScrollBehavior()
        if (behavior?.suppressFocusVisuals != true) {
            showFocus(focused, behavior?.isSinglePress != false)
        }
    }
}

internal fun applyCardFocus(tile: android.view.View, focused: Boolean, animate: Boolean) {
    val scale = if (focused) 1.05f else 1f
    val lift = if (focused) tile.resources.designPoints(16f).toFloat() else 0f
    tile.animate().cancel()
    if (animate) {
        tile.animate().scaleX(scale).scaleY(scale).translationZ(lift)
            .setInterpolator(cardFocusInterpolator)
            .setDuration(170).start()
    } else {
        tile.scaleX = scale
        tile.scaleY = scale
        tile.translationZ = lift
    }
}

internal fun formatVideoDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%02d:%02d".format(seconds / 60, seconds % 60)
}
