package com.dongpiandi.kuaishoutv

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Toast
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.doOnPreDraw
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
import com.dongpiandi.kuaishoutv.databinding.ActivityKuaishouBinding
import com.dongpiandi.kuaishoutv.databinding.ItemVideoCardBinding
import com.dongpiandi.kuaishoutv.databinding.ItemAccountVideoBinding
import com.dongpiandi.kuaishoutv.player.api.KuaishouPlayer
import kotlinx.coroutines.launch
import com.dongpiandi.kuaishoutv.network.KuaishouSession
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.updater.AppUpdater
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveCategory
import com.dongpiandi.kuaishoutv.HomeSection as Section


class KuaishouActivity : TvMetricsActivity() {
    private lateinit var binding: ActivityKuaishouBinding
    private lateinit var loadingIndicator: PageLoadingIndicator
    private val homeViewModel by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer { HomeViewModel((application as KuaishouTvApplication).content) }
        })[HomeViewModel::class.java]
    }
    private var accountSelected = false
    private var followSelected = false
    private var followPlayerOpen = false
    private lateinit var followPanel: LocalFollowPanel
    private var openingRecommendations = false
    private var returningFromRecommendations = false
    private var pendingShortcutPlayback: Section? = null
    private var pendingAccountWatchFocus: Section? = null
    private var nextAutoLoadMs = 0L
    private var nextRecommendationAutoLoadMs = 0L
    private var pendingRecommendationGridEntry = false
    private var recommendationFirstId: String? = null
    private var recommendationFocusId: String? = null
    private var recommendationRestoreId: String? = null
    private var recommendationPlayerOpen = false
    private var liveRestoreId: String? = null
    private var awaitedRecommendationRefresh: Long? = null
    private var lastRecommendationUpdate: Int? = null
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
    private val follows get() = (application as KuaishouTvApplication).follows
    private val adapter = HomeRowAdapter(::playCard, ::showLocalFollowMenu) { follows.isFollowing(it) }
    private val liveAdapter = HomeRowAdapter(::playCard, ::showLocalFollowMenu)
    private val accountAdapter = HomeRowAdapter(::playCard, ::showLocalFollowMenu)
    /** 收藏分区：video = 推荐页收藏，live = 直播收藏。 */
    private var favoriteKind = "video"
    /** 「设置」标签（自更新入口），独立于原有的收藏/最近观看逻辑。 */
    private var settingsSelected = false
    private val favoriteCards = mutableListOf<CardItem>()
    /** 收藏列表签名：内容没变化就不重建列表，避免点按被覆盖。 */
    private var favoriteSignature: String? = null
    private val navigationImagePause by lazy { NavigationImagePause(this) }
    private val listEntryAnchors = mutableMapOf<Section, View>()
    private var lastSearchKeyword = ""
    private val searchEnabled get() = resources.getBoolean(R.bool.ks_search_enabled)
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
            if (accountSelected) refreshAccount() else renderPage(homeViewModel.state.value)
        }
    }
    private val activeGrid get() = if (!accountSelected && section == Section.LIVE) binding.liveList else binding.list
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized) {
            if (followSelected) {
                if (followPanel.handleKey(event)) return true
                if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                    binding.follow.hasFocus() && followPanel.focusList()) return true
                if (event.keyCode == KeyEvent.KEYCODE_BACK && binding.followList.hasFocus()) {
                    if (event.action == KeyEvent.ACTION_UP) binding.follow.requestFocus()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU && accountSelected && section == Section.FAVORITES &&
                activeGrid.hasFocus()) {
                val focused = accountAdapter.focusedCardId(activeGrid)
                // 收藏分区使用本地列表：先按焦点 id，再按列表选中位置兜底。
                val selected = activeGrid.selectedPosition
                val card = favoriteCards.firstOrNull { it.id == focused }
                    ?: favoriteCards.getOrNull(selected)
                    ?: homeViewModel.state.value.cards.firstOrNull { it.id == focused }
                android.util.Log.i(
                    "KuaishouFavorite",
                    "menu favorite focused=$focused selected=$selected resolved=${card?.id} kind=$favoriteKind"
                )
                if (card != null) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) removeFavoriteQuick(card)
                    return true
                }
            }
            if (event.keyCode == KeyEvent.KEYCODE_INFO && activeGrid.hasFocus()) {
                val focused = if (activeGrid === binding.liveList) liveAdapter.focusedCardId(activeGrid)
                    else if (accountSelected) accountAdapter.focusedCardId(activeGrid) else adapter.focusedCardId(activeGrid)
                val card = homeViewModel.state.value.cards.firstOrNull { it.id == focused }
                if (card != null) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showLocalFollowMenu(card)
                    return true
                }
            }
            // 收藏 / 最近观看页：按下键必须进入内容，不能把焦点交给顶部 tab（会误切页）。
            if (accountSelected && event.action == KeyEvent.ACTION_DOWN &&
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            ) {
                val focused = currentFocus
                when {
                    focused === binding.favorites -> {
                        // 先进分区行（视频收藏 / 直播收藏），再按一次下才进列表。
                        val kindTab = if (favoriteKind == "live") binding.favoriteKindLive else binding.favoriteKindVideo
                        kindTab.requestFocus()
                        return true
                    }
                    focused === binding.history -> {
                        binding.list.requestFocus()
                        return true
                    }
                }
            }
            // 收藏 / 最近观看列表：左右键在列表内移动，到边就停住，不允许焦点逃到顶部 tab。
            if (accountSelected && event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) &&
                binding.list.hasFocus()
            ) {
                val grid = binding.list
                // 网格一行包含多张卡片，左右键在当前行的卡片之间移动焦点。
                val cards = grid.focusedRowCardViews()
                val index = cards.indexOfFirst { it.hasFocus() }
                val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                val target = if (index >= 0) cards.getOrNull(index + delta) else cards.firstOrNull()
                target?.requestFocus()
                return true
            }
            // 收藏分区：遥控左右键在两个分区之间切换，下键进入列表。
            if (accountSelected && section == Section.FAVORITES && event.action == KeyEvent.ACTION_DOWN) {
                val focused = currentFocus
                when {
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && focused === binding.favoriteKindVideo -> {
                        selectFavoriteKind("live")
                        binding.favoriteKindLive.requestFocus()
                        return true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && focused === binding.favoriteKindLive -> {
                        selectFavoriteKind("video")
                        binding.favoriteKindVideo.requestFocus()
                        return true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && focused === binding.favoriteKindVideo -> return true
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && focused === binding.favoriteKindLive -> return true
                    event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                        (focused === binding.favoriteKindVideo || focused === binding.favoriteKindLive) -> {
                        binding.list.requestFocus()
                        return true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                        (focused === binding.favoriteKindVideo || focused === binding.favoriteKindLive) -> {
                        binding.favorites.requestFocus()
                        return true
                    }
                }
            }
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
                if (focusAccountSection()) return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                event.repeatCount == 0 && showAccountTabs && tabForSection(section).hasFocus() &&
                focusAccountWatch()
            ) return true
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                accountSelected && section == Section.FAVORITES
            ) {
                val focused = grid.findFocus()
                if (focused != null && grid.findContainingViewHolder(focused)?.bindingAdapterPosition == 0) {
                    val kindTab = if (favoriteKind == "live") binding.favoriteKindLive else binding.favoriteKindVideo
                    if (kindTab.requestFocus()) {
                        grid.cancelContentGridKey()
                        return true
                    }
                }
            }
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

    private val recommendationSelected get() = !followSelected && !accountSelected && section == Section.RECOMMEND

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
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            binding.list.hasFocus() && page.cards.isNotEmpty()
        ) {
            val row = focus?.let(binding.list::findContainingViewHolder)?.bindingAdapterPosition
            val lastRow = page.cards.lastIndex / VIDEO_GRID_COLUMNS
            if (row == lastRow) requestMoreFromList(lastRow)
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) refreshRecommendations()
            return true
        }
        if (event.keyCode !in recommendationOkKeys) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (focus == null || !focus.isClickable ||
                (focus !== binding.recommend && focus !== binding.feedRetry && !binding.list.hasFocus())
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
            // 不再要求“松手时焦点还在原处”：方向键微小移动也会让点击被吞掉。
            if (!recommendationLongPress && !event.isCanceled) {
                target.performClick()
            }
            return true
        }
        return recommendationOkTarget != null
    }

    private fun refreshRecommendations() {
        if (!recommendationSelected) return
        val before = homeViewModel.state.value.recommendationRefreshId
        if (homeViewModel.refreshRecommendations()) {
            awaitedRecommendationRefresh = before
            Toast.makeText(this, "正在刷新…", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "当前不能刷新", Toast.LENGTH_SHORT).show()
        }
    }

    private fun retryRecommendation() {
        if (retryExplicitRecommendationRefresh) refreshRecommendations()
        else homeViewModel.retryRecommendationPagination()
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
        if (event.repeatCount > 0 &&
            ((event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && row.indexOfChild(focused) == 0) ||
                (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && row.indexOfChild(focused) == row.childCount - 1))
        ) return true
        val target = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> row.findViewById<View>(focused.nextFocusLeftId)
            KeyEvent.KEYCODE_DPAD_RIGHT -> row.findViewById<View>(focused.nextFocusRightId)
            KeyEvent.KEYCODE_DPAD_UP -> binding.live
            KeyEvent.KEYCODE_DPAD_DOWN -> if (binding.feedRetry.isShown) binding.feedRetry else binding.liveList
            else -> return false
        }
        // HorizontalScrollView can otherwise run its own arrow-key focus search.
        if (target != null && target !== focused && target.requestFocus()) {
            if (target in liveCategoryChips.values) target.performClick()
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
        android.util.Log.d("KuaishouCategoryFocus", "$source -> $destination")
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
        if (accountSelected && section == Section.FAVORITES) {
            val card = favoriteCards.getOrNull(index) ?: return
            android.util.Log.i("KuaishouFavorite", "open favorite id=${card.id} live=${card.live}")
            if (card.live) {
                // 直播收藏没有直链，需要先解析出播放地址再开播。
                val room = card.liveRoom ?: return
                lifecycleScope.launch {
                    try {
                        val playback = (application as KuaishouTvApplication).content.resolveLive(room)
                        playKuaishou(listOf(card.copy(url = playback.streamUrl)), 0, null) { }
                    } catch (error: Exception) {
                        android.util.Log.w("KuaishouFavorite", "open live favorite failed id=${card.id} error=${error.javaClass.simpleName}")
                        android.widget.Toast.makeText(
                            this@KuaishouActivity, "该直播暂时无法播放", android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                return
            }
            playKuaishou(favoriteCards.toList(), index, null) { }
            return
        }
        val page = homeViewModel.state.value
        if (page.section != section || page.cards.getOrNull(index) == null) return
        openPlayer(page, index)
    }

    /** 按分区从本地收藏构建卡片（视频 / 直播）。内容没变化时不重建，保证点按生效。 */
    private fun renderFavorites(force: Boolean = false) {
        val store = com.dongpiandi.kuaishoutv.data.FavoriteStore(this)
        val entries = if (favoriteKind == "live") store.liveEntries() else store.videoEntries()
        binding.favoriteKinds.isVisible = true
        binding.favoriteKindVideo.isSelected = favoriteKind == "video"
        binding.favoriteKindLive.isSelected = favoriteKind == "live"

        val signature = favoriteKind + ":" + entries.joinToString(",") { it.id + "@" + it.savedAt }
        android.util.Log.i("KuaishouFavorite", "render favorites kind=$favoriteKind entries=${entries.size} force=$force state=$accountState tabs=$showAccountTabs")
        if (!force && signature == favoriteSignature) return
        favoriteSignature = signature

        favoriteCards.clear()
        entries.forEach { entry ->
            if (entry.kind == "live") {
                val roomId = entry.roomId ?: return@forEach
                val room = LiveRoom(
                    id = roomId,
                    webRid = roomId,
                    title = entry.title,
                    ownerName = entry.author,
                    ownerAvatarUrl = null,
                    coverUrl = entry.cover,
                    viewerText = "",
                )
                favoriteCards += CardItem(
                    id = entry.id, title = entry.title, author = entry.author,
                    cover = entry.cover, url = "", video = null, liveRoom = room, live = true,
                )
            } else {
                val video = ShortVideo(
                    id = entry.id, description = entry.title, authorName = entry.author,
                    authorSecUid = "", authorAvatarUrl = null, playUrls = entry.urls,
                    coverUrl = entry.cover, durationMs = entry.durationMs,
                    likeCount = 0, commentCount = 0,
                )
                favoriteCards += CardItem(
                    id = entry.id, title = entry.title, author = entry.author,
                    cover = entry.cover, url = entry.urls.firstOrNull().orEmpty(), video = video,
                )
            }
        }
        accountAdapter.submit(favoriteCards.toList())
        val emptyText = if (favoriteKind == "live") "还没有收藏的直播" else "还没有收藏，去推荐页点收藏"
        binding.accountEmpty.text = if (favoriteCards.isEmpty()) emptyText else ""
        binding.accountEmpty.isVisible = favoriteCards.isEmpty()
    }

    private fun selectFavoriteKind(kind: String) {
        android.util.Log.i("KuaishouFavorite", "select kind=$kind current=$favoriteKind")
        if (favoriteKind == kind) {
            if (favoriteCards.isNotEmpty()) binding.list.requestFocus()
            return
        }
        favoriteKind = kind
        renderFavorites(force = true)
        if (favoriteCards.isNotEmpty()) binding.list.requestFocus()
    }

    /** MENU 键：弹出确认框后取消该条收藏，确认后留在当前分区。 */
    private fun removeFavoriteQuick(card: CardItem) {
        android.app.AlertDialog.Builder(this)
            .setTitle(card.title.ifBlank { "该内容" })
            .setMessage("取消收藏？")
            .setPositiveButton("取消收藏") { _, _ ->
                val removed = com.dongpiandi.kuaishoutv.data.FavoriteStore(this).remove(card.id)
                Toast.makeText(this, if (removed) "已取消收藏" else "该内容不在收藏中", Toast.LENGTH_SHORT).show()
                android.util.Log.i("KuaishouFavorite", "favorite remove id=${card.id} removed=$removed")
                binding.favorites.post {
                    binding.favorites.requestFocus()
                    favoriteSignature = null
                    renderFavorites(force = true)
                }
            }
            .setNegativeButton("保留", null)
            .show()
    }

    private fun showLocalFollowMenu(card: CardItem) {
        // B 步：关注功能下线，卡片长按不再提供关注入口。
    }

    private fun openPlayer(page: HomePageState, index: Int) {
        if (recommendationSelected && page.section == Section.RECOMMEND) {
            recommendationPlayerOpen = true
            recommendationFocusId = page.cards[index].id
        }
        playKuaishou(page.cards, index, homeViewModel.takeIf { page.section.continuesInPlayer }) { roomId ->
            if (!accountSelected && section == Section.LIVE && liveCategoryId == page.liveCategoryId) {
                liveRestoreId = roomId
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastSearchKeyword = savedInstanceState?.getString(SearchActivity.EXTRA_KEYWORD).orEmpty()
        binding = ActivityKuaishouBinding.inflate(layoutInflater)
        binding.liveCategoryStrip.isSmoothScrollingEnabled = false
        followPanel = LocalFollowPanel(this, binding.follow, binding.followList, {
            binding.favoriteKindVideo.setOnClickListener { selectFavoriteKind("video") }
        binding.favoriteKindLive.setOnClickListener { selectFavoriteKind("live") }
        binding.favoriteKindVideo.setOnFocusChangeListener { _, focused -> if (focused) selectFavoriteKind("video") }
        binding.favoriteKindLive.setOnFocusChangeListener { _, focused -> if (focused) selectFavoriteKind("live") }
        binding.recommend.requestFocus()
            if (followSelected) selectFeed(Section.RECOMMEND)
        }, { followPlayerOpen = true }, savedInstanceState?.getString("followFocus"))
        liveCategoryId = livePreferences.getString("category", null)
        buildLiveSkeleton()
        binding.search.isVisible = searchEnabled
        // B 步：关注功能下线，导航只保留 直播/推荐/我的
        binding.follow.isVisible = false
        binding.follow.isFocusable = false
        binding.follow.isClickable = false
        binding.live.isVisible = true   // 上游默认关掉直播入口，这里打开以便实测快手直播链路
        setContentView(binding.root)
        binding.settings.setOnClickListener { selectSettings() }
        binding.settings.setOnFocusChangeListener { _, focused -> if (focused) selectSettings() }
        binding.settingsVersion.text = "当前版本 " + runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty()
        binding.settingsCheck.setOnClickListener {
            AppUpdater.checkManually(this, lifecycleScope) { status ->
                runOnUiThread { binding.settingsStatus.text = status }
            }
        }
        KuaishouSession.warmup(this)
        binding.root.post { if (!isFinishing && !isDestroyed) KuaishouPlayer.prepare(applicationContext) }
        loadingIndicator = PageLoadingIndicator(this, binding.status, followStatusLoading = false)
        binding.list.configureContentGrid(rows = true)
        binding.liveList.configureContentGrid(rows = true)
        binding.list.adapter = adapter
        binding.liveList.adapter = liveAdapter
        val entryControls = setOf(binding.live, binding.recommend, binding.follow, binding.mine, binding.search,
            binding.works, binding.liked, binding.favorites, binding.history)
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
                if (recommendationSelected && homeViewModel.state.value.cards.isEmpty()) {
                    retryFeed()
                }
                binding.root.postDelayed(this, 45_000L)
            }
        }
        binding.root.postDelayed(refreshTicker, 45_000L)
        binding.recommend.setOnClickListener { selectFeed(Section.RECOMMEND) }
        binding.follow.setOnClickListener { selectFollow() }
        binding.feedRetry.setOnClickListener {
            val page = homeViewModel.state.value
            if (section == Section.LIVE && liveCategoryId != null && page.cards.isEmpty() && page.error == null) {
                selectLiveCategory(null)
                focusLiveCategory()
            } else retryFeed()
        }
        binding.search.setOnClickListener { showSearch() }
        binding.live.setOnClickListener { selectFeed(Section.LIVE) }
        binding.mine.setOnClickListener {
            if (!accountSelected) selectAccount()
            else refreshAccount()
        }
        binding.accountRetry.setOnClickListener {
            binding.mine.requestFocus()
            refreshAccount()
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
        binding.recommend.requestFocus()
        binding.live.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(Section.LIVE) }
        binding.recommend.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(Section.RECOMMEND) }
        binding.follow.setOnFocusChangeListener { _, focused -> if (focused) selectFollow() }
        binding.mine.setOnFocusChangeListener { _, focused -> if (focused && !accountSelected) selectAccount() }
        load()
        val restoredShortcut = savedInstanceState?.getString(HomeShortcut.ACTION_EXTRA)
        handleNavigation(intent, restoredShortcut)
        if (savedInstanceState?.getBoolean("showFollow") == true && restoredShortcut == null) {
            binding.follow.requestFocus()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { homeViewModel.state.collect(::renderPage) }
                launch { homeViewModel.profile.collect(::renderAccountProfile) }
                launch { homeViewModel.liveCategories.collect(::renderLiveCategories) }
                launch { homeViewModel.liveCategoryError.collect { renderLiveCategories(homeViewModel.liveCategories.value) } }
                launch { follows.creators.collect {
                    if (followSelected) followPanel.render(it)
                    adapter.refreshFollowBadges(binding.list)
                } }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("showFollow", followSelected)
        outState.putString("followFocus", followPanel.focusKey)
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
        if (actionId?.startsWith(HomeShortcut.VIDEO_PREFIX) == true) {
            val videoId = actionId.removePrefix(HomeShortcut.VIDEO_PREFIX)
            selectFeed(Section.RECOMMEND)
            lifecycleScope.launch {
                val video = (application as KuaishouTvApplication).homePanel.recommendation(videoId)
                val card = video?.let(::cardForVideo)
                if (card == null) Toast.makeText(this@KuaishouActivity, R.string.account_recommendations_unavailable, Toast.LENGTH_SHORT).show()
                else playKuaishou(listOf(card), 0)
            }
            return
        }
        if (actionId?.startsWith(HomeShortcut.LIVE_PREFIX) == true) {
            val roomId = actionId.removePrefix(HomeShortcut.LIVE_PREFIX)
            lifecycleScope.launch {
                val app = application as KuaishouTvApplication
                val room = app.homePanel.liveRoom(roomId)
                if (room == null) {
                    Toast.makeText(this@KuaishouActivity, R.string.home_shortcut_live_unavailable, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                try {
                    val playback = app.content.resolveLive(room)
                    val card = CardItem(room.id, room.title, room.ownerName, room.coverUrl, playback.streamUrl, liveRoom = room, live = true)
                    playKuaishou(listOf(card), 0, null) { }
                } catch (error: Exception) {
                    Toast.makeText(this@KuaishouActivity, R.string.home_shortcut_live_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        when (actionId) {
            HomeShortcut.HOT_LIVE.actionId, HomeShortcut.LIVE_CATEGORIES.actionId -> {
                selectFeed(Section.LIVE)
                binding.live.requestFocus()
                if (actionId == HomeShortcut.HOT_LIVE.actionId && liveCategoryId != null) selectLiveCategory(null)
                if (actionId == HomeShortcut.LIVE_CATEGORIES.actionId) {
                    renderLiveCategories(homeViewModel.liveCategories.value)
                    focusLiveCategory()
                }
                return
            }
            HomeShortcut.HISTORY_LIST.actionId, HomeShortcut.FAVORITES.actionId -> {
                val target = if (actionId == HomeShortcut.FAVORITES.actionId) Section.FAVORITES else Section.HISTORY
                pendingShortcutPlayback = null
                hideSettings()
                accountSection = target
                if (accountSelected) {
                    homeViewModel.clearProfile()
                    refreshAccount()
                } else {
                    selectAccount()
                }
                binding.mine.requestFocus()
                return
            }
        }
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
            "settings" -> { selectAccount(); binding.mine.requestFocus(); selectSettings() }
            "update_now" -> {
                selectAccount()
                selectSettings()
                AppUpdater.checkAndInstallDirectly(this, lifecycleScope) { status ->
                    runOnUiThread { binding.settingsStatus.text = status }
                }
            }
            "recommend" -> { selectFeed(Section.RECOMMEND); binding.recommend.requestFocus() }
        }
        intent.removeExtra("open_tab")
    }
    override fun onResume() {
        super.onResume()
        if (followPlayerOpen) {
            followPlayerOpen = false
            if (followSelected) binding.follow.requestFocus()
        }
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
            scheduleLiveCategoryScroll()
            if (liveRestoreId != null && !accountSelected && section == Section.LIVE) {
                renderPage(homeViewModel.state.value)
            }
        } else {
            navigationImagePause.release()
            binding.list.cancelContentGridKey()
            binding.liveList.cancelContentGridKey()
        }
    }
    private var section = Section.RECOMMEND
    private var liveCategoryId: String? = null
    private val liveCategoryChips = mutableMapOf<String?, TextView>()
    private val livePreferences by lazy { getSharedPreferences("live_navigation", MODE_PRIVATE) }
    private var liveCategoryRetry: TextView? = null
    private var liveCategoryScrollScheduled = false
    private var liveCategoryLastScrollX = 0
    private var accountUid = ""
    private enum class AccountState { CHECKING, SIGN_IN, PROFILE, RETRY }
    private var accountState = AccountState.CHECKING
    private var accountSection = Section.HISTORY
    private var accountSections = emptySet<Section>()
    private val showAccountTabs get() = accountSelected && accountState == AccountState.PROFILE
    private fun showActiveGrid() {
        val emptyAccount = showAccountTabs && accountSections.isEmpty()
        val showList = !followSelected && (!accountSelected || (showAccountTabs && !emptyAccount))
        val live = !followSelected && !accountSelected && section == Section.LIVE
        binding.followList.isVisible = followSelected
        binding.accountTabs.isVisible = showAccountTabs
        binding.liveCategoryStrip.isVisible = live
        if (!recommendationSelected) binding.recommendationFeedback.isVisible = false
        binding.feedRetry.isVisible = false
        binding.accountLoading.isVisible = accountSelected && accountState == AccountState.CHECKING
        binding.accountRetry.isVisible = accountSelected && accountState == AccountState.RETRY
        binding.accountEmpty.setText(R.string.account_empty)
        binding.accountEmpty.isVisible = emptyAccount
        binding.list.visibility = if (live || !showList || settingsSelected) View.INVISIBLE else View.VISIBLE
        binding.liveList.visibility = if (live) View.VISIBLE else View.INVISIBLE
        if (!live) binding.liveSkeleton.isVisible = false
        if (showList) {
            activeGrid.requestCardPrewarm()
            activeGrid.requestContentCovers()
        }
    }

    private fun selectFeed(target: Section) {
        hideSettings()
        pendingShortcutPlayback = null
        homeViewModel.clearProfile()
        val changed = section != target || accountSelected || followSelected
        leaveFollow()
        accountSelected = false
        if (changed) {
            section = target
            load()
        } else {
            retryFeed()
        }
    }

    private fun selectFollow() {
        if (followSelected) return
        followSelected = true
        accountSelected = false
        pendingShortcutPlayback = null
        pendingRecommendationGridEntry = false
        openingRecommendations = false
        homeViewModel.clearProfile()
        homeViewModel.pauseList()
        loadingIndicator.setLoading(false)
        binding.status.text = ""
        binding.accountWatch.isVisible = false
        binding.live.isSelected = false
        binding.recommend.isSelected = false
        binding.mine.isSelected = false
        binding.follow.isSelected = true
        followPanel.render(follows.creators.value)
        showActiveGrid()
    }

    private fun leaveFollow() {
        if (!followSelected) return
        followSelected = false
        binding.follow.isSelected = false
        followPanel.leave()
    }

    private fun renderLiveCategories(categories: List<LiveCategory>) {
        val row = binding.liveCategoryItems
        fun addChip(gameId: String?, title: String) {
            if (gameId in liveCategoryChips) return
            val chip = layoutInflater.inflate(R.layout.item_live_category, row, false) as TextView
            chip.id = View.generateViewId()
            chip.text = title
            chip.setOnClickListener { selectLiveCategory(gameId) }
            chip.setOnFocusChangeListener { _, focused -> if (focused) scheduleLiveCategoryScroll() }
            row.addView(chip)
            liveCategoryChips[gameId] = chip
        }
        addChip(null, "热门")
        categories.forEach { addChip(it.id, it.name) }
        if (categories.isNotEmpty()) {
            val rendered = categories.count { liveCategoryChips[it.id]?.parent === row }
            android.util.Log.i("KuaishouLive", "live categories total=${categories.size} rendered=$rendered")
        }
        if (homeViewModel.liveCategoryError.value && liveCategoryRetry == null) {
            liveCategoryRetry = (layoutInflater.inflate(R.layout.item_live_category, row, false) as TextView).apply {
                id = View.generateViewId()
                text = "分类加载失败，按 OK 重试"
                setOnClickListener { homeViewModel.loadLiveCategories() }
                setOnFocusChangeListener { _, focused -> if (focused) scheduleLiveCategoryScroll() }
                row.addView(this)
            }
        } else if (!homeViewModel.liveCategoryError.value) {
            liveCategoryRetry?.let {
                if (it.hasFocus()) focusLiveCategory()
                row.removeView(it)
            }
            liveCategoryRetry = null
        }
        val chips = liveCategoryChips.values.toList() + listOfNotNull(liveCategoryRetry)
        chips.forEachIndexed { i, chip ->
            chip.nextFocusLeftId = chips[(i + chips.lastIndex) % chips.size].id
            chip.nextFocusRightId = chips[(i + 1) % chips.size].id
            chip.nextFocusUpId = binding.live.id
            chip.nextFocusDownId = binding.liveList.id
        }
        updateLiveCategorySelection()
    }

    private fun selectLiveCategory(gameId: String?) {
        if (gameId == liveCategoryId) {
            homeViewModel.retryLiveFeed()
            return
        }
        liveCategoryId = gameId
        liveRestoreId = null
        livePreferences.edit().putString("category", gameId).apply()
        load()
        binding.liveList.setSelectedPosition(0)
    }

    private fun buildLiveSkeleton() {
        val gap = resources.tvScale(14f)
        repeat(2) {
            val row = android.widget.LinearLayout(this)
            repeat(VIDEO_GRID_COLUMNS) { column ->
                row.addView(View(this).apply {
                    setBackgroundResource(R.drawable.ks_video_card_placeholder)
                }, android.widget.LinearLayout.LayoutParams(0, resources.tvScale(188.1f), 1f).apply {
                    if (column > 0) marginStart = gap
                })
            }
            binding.liveSkeleton.addView(row, android.widget.LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = gap
            })
        }
    }

    private fun updateLiveCategorySelection() {
        liveCategoryChips.forEach { (id, chip) -> chip.isSelected = id == liveCategoryId }
        binding.live.nextFocusDownId = (liveCategoryChips[liveCategoryId] ?: liveCategoryChips[null])?.id ?: View.NO_ID
        scheduleLiveCategoryScroll()
    }

    private fun scheduleLiveCategoryScroll() {
        val strip = binding.liveCategoryStrip
        if (!strip.isShown || liveCategoryScrollScheduled) return
        liveCategoryScrollScheduled = true
        // Resolve the latest focused chip after layout and coalesce rapid key events.
        strip.doOnPreDraw {
            liveCategoryScrollScheduled = false
            if (!strip.isShown) return@doOnPreDraw
            val row = binding.liveCategoryItems
            val chip = (strip.findFocus() as? TextView)?.takeIf { it.parent === row }
                ?: liveCategoryChips[liveCategoryId] ?: return@doOnPreDraw
            val viewportWidth = strip.width - strip.paddingLeft - strip.paddingRight
            if (viewportWidth <= 0 || chip.width <= 0) return@doOnPreDraw
            val target = liveCategoryScrollOffset(chip.left, chip.width, row.width, viewportWidth)
            // Request a viewport-sized rectangle in the direct child's coordinates.
            if (strip.scrollX != target) {
                strip.requestChildRectangleOnScreen(row, Rect(target, 0, target + viewportWidth, row.height), true)
            }
            val scrolled = strip.scrollX != liveCategoryLastScrollX
            liveCategoryLastScrollX = strip.scrollX
            android.util.Log.i("KuaishouLive",
                "live categories focus=${chip.text} index=${row.indexOfChild(chip)} scrolled=$scrolled")
        }
        strip.invalidate()
    }

    private fun retryFeed() {
        if (section == Section.LIVE) {
            homeViewModel.retryLiveFeed()
            return
        }
        if (section == Section.RECOMMEND) {
            KuaishouSession.warmup(this)
        }
        homeViewModel.retryEmptyFeed()
    }

    private fun selectAccount() {
        if (accountSelected) return
        leaveFollow()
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

    /** 进入「设置」标签：显示设置面板，收藏/最近观看列表隐藏。 */
    private fun selectSettings() {
        if (settingsSelected) return
        settingsSelected = true
        android.util.Log.i("KuaishouUpdate", "settings panel open")
        binding.settingsPanel.isVisible = true
        binding.settingsPanel.bringToFront()
        binding.list.visibility = View.INVISIBLE
        binding.liveList.visibility = View.INVISIBLE
        binding.favoriteKinds.isVisible = false
        // 设置激活时清掉分区的选中态，避免两个胶囊同时亮着。
        binding.favorites.isSelected = false
        binding.history.isSelected = false
        binding.works.isSelected = false
        binding.liked.isSelected = false
        binding.settings.isSelected = true
        // 不抢焦点：光标保留在「设置」标签上，按下键才进入「检查更新」。
        if (!binding.settings.hasFocus()) binding.settings.requestFocus()
    }

    /** 离开设置面板（切回收藏 / 最近观看）。 */
    private fun hideSettings() {
        if (!settingsSelected) return
        settingsSelected = false
        binding.settingsPanel.isVisible = false
        binding.settings.isSelected = false
        binding.favorites.isSelected = !settingsSelected && section == Section.FAVORITES
        binding.history.isSelected = !settingsSelected && section == Section.HISTORY
        binding.works.isSelected = !settingsSelected && section == Section.WORKS
        binding.liked.isSelected = !settingsSelected && section == Section.LIKED
        binding.settings.isSelected = settingsSelected
        // 恢复到当前分区的正常列表显示
        showActiveGrid()
    }

    private fun selectAccountSection(target: Section) {
        hideSettings()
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
                accountState = AccountState.RETRY
                return
            }
            is HomeProfileState.Ready -> {
                accountSections = result.sections
                binding.works.isVisible = Section.WORKS in accountSections
                binding.liked.isVisible = Section.LIKED in accountSections
                binding.favorites.isVisible = Section.FAVORITES in accountSections
                binding.history.isVisible = Section.HISTORY in accountSections
                accountUid = ""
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

    private fun load() {
        pendingAccountWatchFocus = null
        openingRecommendations = false
        binding.accountWatch.isVisible = false
        binding.recommend.isSelected = !settingsSelected && section == Section.RECOMMEND
        binding.live.isSelected = !settingsSelected && section == Section.LIVE
        binding.mine.isSelected = section in Section.accountSections
        nextAutoLoadMs = 0
        if (showAccountTabs) accountSection = section
        binding.works.isSelected = !settingsSelected && section == Section.WORKS
        binding.favorites.isSelected = !settingsSelected && section == Section.FAVORITES
        binding.history.isSelected = !settingsSelected && section == Section.HISTORY
        binding.liked.isSelected = !settingsSelected && section == Section.LIKED
        binding.settings.isSelected = settingsSelected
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
        if (accountSelected && section == Section.FAVORITES) {
            binding.favoriteKinds.isVisible = true
            renderFavorites(force = true)
        }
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
        binding.root.postDelayed(recommendationScrollIdle, 180)
    }

    private fun requestMoreFromList(lastRow: Int) {
        val page = homeViewModel.state.value
        if (page.section != section || !page.hasMore || page.cards.isEmpty() || lastRow < 0) return
        val lastCard = ((lastRow + 1) * VIDEO_GRID_COLUMNS - 1).coerceAtMost(page.cards.lastIndex)
        if (page.section == Section.RECOMMEND) {
            val totalRows = page.cards.lastIndex / VIDEO_GRID_COLUMNS + 1
            val remainingCards = page.cards.lastIndex - lastCard
            if (page.error != null || page.recommendationRefreshing ||
                (lastRow < totalRows - 6 && remainingCards >= 40)) return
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

    /**
     * 推荐返回“成功但空列表”时（多半是换了 IP、cookie 还绑在旧 IP），
     * 清掉 cookie 重新预热后重试一次。整个进程只做一次。
     */
    private fun renderRecommendation(page: HomePageState) {
        val first = page.cards.firstOrNull()?.id
        if (first != null && recommendationFirstId != null && recommendationFirstId != first) {
            recommendationRestoreId = recommendationRestoreId ?: adapter.focusedCardId(binding.list)
        }
        recommendationFirstId = first
        val refreshed = awaitedRecommendationRefresh?.let { it != page.recommendationRefreshId } == true
        if (!page.recommendationRefreshing && !refreshed && awaitedRecommendationRefresh != null) {
            retryExplicitRecommendationRefresh = page.error != null
            awaitedRecommendationRefresh = null
            if (page.error != null) {
                Toast.makeText(this, "刷新失败：内容暂时获取不到", Toast.LENGTH_SHORT).show()
            }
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
                Toast.makeText(this, "已刷新", Toast.LENGTH_SHORT).show()
            }
            if (!recommendationPlayerOpen) {
                val anchor = recommendationRestoreId
                recommendationRestoreId = null
                if (anchor != null) restoreRecommendationPosition(page, anchor)
            }
        }
        val feedback = when {
            page.recommendationRefreshing -> "正在刷新推荐…"
            page.loading && !page.recommendationSilentRefresh -> "正在加载更多…"
            else -> null
        }
        binding.recommendationFeedback.text = feedback
        binding.recommendationFeedback.isVisible = page.cards.isNotEmpty() && feedback != null
        val updated = page.recommendationUpdated?.takeIf { it > 0 }
        if (!refreshed && updated != null && lastRecommendationUpdate == null) {
            Toast.makeText(this, "已更新 $updated 条新内容", Toast.LENGTH_SHORT).show()
        }
        lastRecommendationUpdate = updated
    }

    private fun restoreRecommendationPosition(page: HomePageState, id: String) {
        val index = page.cards.indexOfFirst { it.id == id }
        if (index < 0) return
        binding.list.setSelectedPosition(index / VIDEO_GRID_COLUMNS, ViewHolderTask { holder ->
            if (!recommendationSelected) return@ViewHolderTask
            val target = (holder as? HomeRowAdapter.Holder)?.cards?.getOrNull(index % VIDEO_GRID_COLUMNS)
            if (target?.itemId == id) target.root.requestFocus()
        })
    }

    private fun renderPage(page: HomePageState) {
        if (followSelected) return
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
        if (section == Section.LIVE) {
            binding.liveSkeleton.isVisible = page.loading && page.cards.isEmpty()
            binding.liveList.visibility = if (binding.liveSkeleton.isVisible) View.INVISIBLE else View.VISIBLE
        }
        loadingIndicator.setLoading(page.loading && page.cards.isEmpty())
        if (page.loginExpired && accountSelected) {
            accountState = AccountState.RETRY
            showActiveGrid()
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
        if (!showAccountTabs && settingsSelected) hideSettings()
        binding.favoriteKinds.isVisible = showAccountTabs && page.section == Section.FAVORITES
        when {
            showAccountTabs && page.section == Section.FAVORITES -> Unit
            showAccountTabs -> accountAdapter.submit(page.cards)
            section == Section.LIVE -> liveAdapter.submit(page.cards) { restoreLiveRoom(page) }
            recommendationSelected -> renderRecommendation(page)
            else -> adapter.submit(page.cards)
        }
        // 收藏是本机数据：为空时只给一句引导文案，不显示"加载失败"，也不显示"去观看"。
        if (showAccountTabs && page.section == Section.FAVORITES) {
            val empty = !page.loading && page.cards.isEmpty()
            binding.accountWatch.isVisible = false
            binding.accountEmpty.text = if (empty) "还没有收藏，去推荐页点收藏" else ""
            binding.accountEmpty.isVisible = empty
            binding.status.text = ""
        } else {
            binding.accountWatch.isVisible = showAccountTabs && !page.loading &&
                page.cards.isEmpty() && page.error == null
        }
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
        // 推荐页不显示浮动重试按钮：它会盖住列表并抢焦点，导致视频点不进去。
        val showRetry = !accountSelected && !page.loading && page.section != Section.RECOMMEND && (
            page.cards.isEmpty() && (page.error != null || page.section == Section.LIVE) ||
                page.section == Section.LIVE && page.error != null
            )
        val retry = binding.feedRetry
        val wasFocused = retry.hasFocus()
        retry.isVisible = showRetry
        if (showRetry) {
            retry.nextFocusUpId = if (page.section == Section.LIVE)
                liveCategoryChips[liveCategoryId]?.id ?: binding.live.id else tabForSection(page.section).id
            retry.nextFocusDownId = retry.id
            retry.nextFocusLeftId = retry.id
            retry.nextFocusRightId = retry.id
            retry.text = when {
                page.section == Section.LIVE && page.error != null -> if (page.liveCategoryId == null)
                    "直播列表加载失败\n重试" else "该分类加载失败\n重试"
                page.section == Section.LIVE && page.liveCategoryId != null -> "该分类暂无直播\n看热门"
                page.section == Section.LIVE -> "当前暂无直播\n重试"
                page.error != null -> "暂时没有获取到内容\n按 OK 重试"
                else -> "暂无推荐内容\n按 OK 重试"
            }
        } else if (wasFocused) {
            if (page.section != Section.LIVE || !focusLiveCategory()) tabForSection(page.section).requestFocus()
        }
        val status = when {
            page.requestTimedOut -> page.error.orEmpty()
            page.error != null && (section == Section.RECOMMEND || section == Section.FAVORITES) -> ""
            page.error != null -> "加载失败：${page.error}"
            page.cards.isEmpty() && page.loading && recommendationSelected -> "正在准备首批 20 条推荐…"
            page.cards.isEmpty() && page.loading -> "正在加载…"
            page.cards.isEmpty() -> "暂无内容，请重试"
            showAccountTabs -> "已加载 ${page.cards.size} 条${if (page.hasMore) " · 还有更多" else ""}"
            section == Section.LIVE -> "直播"
            else -> "推荐"
        }
        if (binding.status.text != status) binding.status.text = status
    }

    private fun restoreLiveRoom(page: HomePageState) {
        val id = liveRestoreId ?: return
        if (!hasWindowFocus() || accountSelected || section != Section.LIVE || page.liveCategoryId != liveCategoryId) return
        val index = page.cards.indexOfFirst { it.id == id }
        if (index < 0) return
        binding.liveList.setSelectedPosition(index / VIDEO_GRID_COLUMNS, ViewHolderTask { holder ->
            if (liveRestoreId != id || section != Section.LIVE || page.liveCategoryId != liveCategoryId) return@ViewHolderTask
            val card = (holder as? HomeRowAdapter.Holder)?.cards?.getOrNull(index % VIDEO_GRID_COLUMNS)
            if (card?.itemId == id && card.root.requestFocus()) liveRestoreId = null
        })
    }

    private companion object {
        val recommendationOkKeys = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
    }
}

internal fun liveCategoryScrollOffset(chipLeft: Int, chipWidth: Int, rowWidth: Int, viewportWidth: Int): Int =
    (chipLeft - (viewportWidth - chipWidth) / 2).coerceIn(0, (rowWidth - viewportWidth).coerceAtLeast(0))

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
    val lift = if (focused) tile.resources.tvScale(16f).toFloat() else 0f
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
