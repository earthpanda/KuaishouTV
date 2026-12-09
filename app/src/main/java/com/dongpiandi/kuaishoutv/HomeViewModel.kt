package com.dongpiandi.kuaishoutv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dongpiandi.kuaishoutv.contract.TvContentGateway
import com.dongpiandi.kuaishoutv.data.INITIAL_FEED_PAGES
import com.dongpiandi.kuaishoutv.data.appendUniqueFeedItems
import com.dongpiandi.kuaishoutv.data.isNearFeedEnd
import com.dongpiandi.kuaishoutv.data.nextLivePageOffset
import com.dongpiandi.kuaishoutv.model.LiveCategory
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.network.ContentSessionExpiredException
import com.dongpiandi.kuaishoutv.network.FeedRequestTimeoutException
import com.dongpiandi.kuaishoutv.network.RecommendationPageEndedException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class HomeSection {
    RECOMMEND, SEARCH, LIVE, FAVORITES, HISTORY, WORKS, LIKED;

    val continuesInPlayer get() = this == RECOMMEND || this == LIVE

    companion object {
        val accountSections = listOf(HISTORY, WORKS, LIKED, FAVORITES)
    }
}

internal data class HomePageState(
    val section: HomeSection = HomeSection.RECOMMEND,
    val cards: List<CardItem> = emptyList(),
    val loading: Boolean = false,
    val hasMore: Boolean = true,
    val error: String? = null,
    val loginExpired: Boolean = false,
    val noNewCards: Boolean = false,
    val keyword: String = "",
    val requestTimedOut: Boolean = false,
    val searchVerificationRequired: Boolean = false,
    val liveCategoryId: String? = null,
    val recommendationRefreshing: Boolean = false,
    val recommendationRefreshId: Long = 0,
    val recommendationUpdated: Int? = null,
)

internal sealed interface HomeProfileState {
    data object Idle : HomeProfileState
    data object Loading : HomeProfileState
    data object SignIn : HomeProfileState
    data object SessionExpired : HomeProfileState
    data object Failed : HomeProfileState
    data class Ready(val profile: UserProfile, val sections: Set<HomeSection>) : HomeProfileState
}

internal class HomeViewModel(
    private val api: TvContentGateway,
    private val mappingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private class SearchVerificationRequired : Exception()

    private companion object {
        val timingLogger: Logger = Logger.getLogger("LanternHttpTiming")
        const val LIVE_PREFETCH_DELAY_MS = 150L
        const val LIVE_PREFETCH_MAX_AGE_NS = 60_000_000_000L
        const val RECOMMENDATION_START_COUNT = 20
        const val RECOMMENDATION_START_ATTEMPTS = 18
        const val RECOMMENDATION_START_TIMEOUT_MS = 26_000L
    }
    private class Page(
        val section: HomeSection,
        val keyword: String,
        var accountUid: String,
        val liveCategoryId: String? = null,
    ) {
        var state = HomePageState(section, keyword = keyword, liveCategoryId = liveCategoryId)
        var remainingInitialPages = if (section == HomeSection.LIVE && liveCategoryId == null) INITIAL_FEED_PAGES else 1
        var recommendationPage = 1
        var duplicateRecommendationPages = 0
        var recommendationResetPending = false
        var recommendationStaged = emptyList<CardItem>()
        var recommendationCacheChecked = false
        var recommendationPublicChecked = false
        var cursor = 0L
        var opaqueCursor: String? = null
        var liveCategoryPage = 1
        var searchId = ""
        var searchBacktrace = ""
        var loadJob: Job? = null
        var pendingEndIndex: Int? = null
        var firstPageLoadedAtNs: Long? = null
        val requestMutex = Mutex()
    }

    private data class Result(
        val cards: List<CardItem>,
        val hasMore: Boolean,
        val cursor: Long = 0,
        val searchId: String = "",
        val searchBacktrace: String = "",
        val opaqueCursor: String? = null,
        val recommendationEndReason: String? = null,
    )

    private val cachedFeeds = mutableMapOf<HomeSection, Page>()
    private val mutableLiveCategories = MutableStateFlow<List<LiveCategory>>(emptyList())
    val liveCategories = mutableLiveCategories.asStateFlow()
    private var categoriesJob: Job? = null
    private val accountPages = mutableMapOf<HomeSection, Page>()
    private val mutableState = MutableStateFlow(HomePageState())
    val state = mutableState.asStateFlow()
    private val mutableProfile = MutableStateFlow<HomeProfileState>(HomeProfileState.Idle)
    val profile = mutableProfile.asStateFlow()
    private val requestMutex = Mutex()
    private var page: Page? = null
    private var livePrefetch: Page? = null
    private var profileJob: Job? = null
    private var recommendationRefreshId = 0L

    fun refreshProfile() {
        if (profileJob?.isActive == true) return
        mutableProfile.value = HomeProfileState.Loading
        profileJob = viewModelScope.launch {
            try {
                mutableProfile.value = if (api.localLibrary) {
                    accountPages.clear()
                    val localProfile = if (api.hasSession()) api.selfProfile() else
                        UserProfile("本机观看记录", "", "", null, 0, 0, 0, 0, "")
                    HomeProfileState.Ready(localProfile, setOf(HomeSection.HISTORY))
                } else if (api.hasSession()) {
                    val user = requestMutex.withLock { api.selfProfile() }
                    val available = loadAccountSections(user.secUid)
                    accountPages.clear()
                    available.associateByTo(accountPages) { it.section }
                    HomeProfileState.Ready(user, accountPages.keys.toSet())
                } else HomeProfileState.SignIn
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ContentSessionExpiredException) {
                mutableProfile.value = HomeProfileState.SessionExpired
            } catch (_: Exception) {
                mutableProfile.value = HomeProfileState.Failed
            }
        }
    }

    fun clearProfile() {
        profileJob?.cancel()
        accountPages.clear()
        mutableProfile.value = HomeProfileState.Idle
    }

    private suspend fun loadAccountSections(accountUid: String): List<Page> = coroutineScope {
        HomeSection.accountSections.map { section ->
            async {
                val tab = Page(section, keyword = "", accountUid)
                if (section == HomeSection.LIKED) return@async tab
                try {
                    val result = fetch(tab)
                    tab.cursor = result.cursor
                    val hasMore = result.hasMore && result.cursor > 0
                    tab.remainingInitialPages = if (result.cards.isEmpty() && hasMore) 1 else 0
                    tab.state = tab.state.copy(cards = result.cards, hasMore = hasMore)
                    tab
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (expired: ContentSessionExpiredException) {
                    throw expired
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    fun show(section: HomeSection, keyword: String = "", accountUid: String = "", liveCategoryId: String? = null) {
        if (section.continuesInPlayer && page?.section == section && page?.liveCategoryId == liveCategoryId) {
            retryEmptyFeed()
            return
        }
        if (section == HomeSection.LIVE) {
            livePrefetch?.let { prefetched ->
                val loadedAt = prefetched.firstPageLoadedAtNs
                val expired = loadedAt != null && System.nanoTime() - loadedAt >= LIVE_PREFETCH_MAX_AGE_NS
                if (expired || (!prefetched.state.loading && prefetched.state.cards.isEmpty())) {
                    discardLivePrefetch()
                }
            }
            livePrefetch = null
        }
        val next = when {
            liveCategoryId != null -> Page(section, keyword, accountUid, liveCategoryId)
            section.continuesInPlayer -> cachedFeeds.getOrPut(section) { Page(section, keyword, accountUid) }
            section in HomeSection.accountSections -> accountPages[section] ?: Page(section, keyword, accountUid)
            else -> Page(section, keyword, accountUid)
        }
        val previous = page
        page = next
        previous?.let(::stopLoading)
        mutableState.value = next.state
        if (!next.state.loading && next.remainingInitialPages > 0 && next.state.hasMore) {
            load(next, next.remainingInitialPages)
        }
    }

    fun loadLiveCategories() {
        if (mutableLiveCategories.value.isNotEmpty() || categoriesJob?.isActive == true) return
        categoriesJob = viewModelScope.launch {
            try {
                val categories = api.liveCategories()
                mutableLiveCategories.value = categories
                timingLogger.info("live categories=${categories.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                timingLogger.warning("live categories failed ${error.message}")
            }
        }
    }

    fun onSessionChanged(refreshRecommendations: Boolean) {
        clearProfile()
        cachedFeeds.remove(HomeSection.RECOMMEND)?.let { old ->
            if (old === page) page = null
            stopLoading(old)
        }
        if (refreshRecommendations) {
            val fresh = Page(HomeSection.RECOMMEND, "", "")
            cachedFeeds[HomeSection.RECOMMEND] = fresh
            load(fresh, fresh.remainingInitialPages)
        }
    }

    fun pauseList() {
        discardLivePrefetch()
        page?.let(::stopLoading)
        page = null
    }

    fun prefetchLive() {
        if (cachedFeeds.containsKey(HomeSection.LIVE)) return
        val live = Page(HomeSection.LIVE, keyword = "", accountUid = "")
        cachedFeeds[HomeSection.LIVE] = live
        livePrefetch = live
        load(live, live.remainingInitialPages, LIVE_PREFETCH_DELAY_MS)
    }

    private fun discardLivePrefetch() {
        val prefetched = livePrefetch ?: return
        stopLoading(prefetched)
        cachedFeeds.remove(HomeSection.LIVE)
        livePrefetch = null
    }

    private fun stopLoading(page: Page) {
        page.loadJob?.cancel()
        page.loadJob = null
        page.pendingEndIndex = null
        update(page, page.state.copy(loading = false, recommendationRefreshing = false))
    }

    fun retryEmptyFeed() {
        val active = page ?: return
        if (active.state.cards.isEmpty() && !active.state.loading) {
            load(active, active.remainingInitialPages.coerceAtLeast(1))
        }
    }

    fun refreshRecommendations(): Boolean {
        val active = page?.takeIf { it.section == HomeSection.RECOMMEND } ?: return false
        if (active.state.loading) return false
        load(active, 1, explicitRefresh = true)
        return true
    }

    fun retryRecommendationPagination() {
        val active = page?.takeIf { it.section == HomeSection.RECOMMEND } ?: return
        if (!active.state.loading) load(active, active.remainingInitialPages.coerceAtLeast(1))
    }

    fun retryRecommendationAfterWarmup() {
        val active = page?.takeIf { it.section == HomeSection.RECOMMEND } ?: return
        viewModelScope.launch {
            active.loadJob?.join()
            if (page !== active || active.state.loading) return@launch
            if (active.state.error != null && active.remainingInitialPages > 0) {
                timingLogger.info("recommend warmup retry page=${active.recommendationPage}")
                load(active, active.remainingInitialPages)
            } else {
                retryEmptyFeed()
            }
        }
    }

    fun requestMore(lastSeenIndex: Int) {
        val active = page ?: return
        if (!active.state.hasMore || lastSeenIndex < 0) return
        if (active.state.loading) {
            if (active.remainingInitialPages > 0 || active.section == HomeSection.RECOMMEND) {
                active.pendingEndIndex = maxOf(active.pendingEndIndex ?: lastSeenIndex, lastSeenIndex)
            }
            return
        }
        if (nearEnd(active, lastSeenIndex)) load(active, pagesToRequest(active))
    }

    private fun nearEnd(page: Page, lastSeenIndex: Int): Boolean {
        if (page.section != HomeSection.RECOMMEND) return isNearFeedEnd(page.state.cards.size, lastSeenIndex)
        val rows = (page.state.cards.size + VIDEO_GRID_COLUMNS - 1) / VIDEO_GRID_COLUMNS
        return lastSeenIndex >= 0 && lastSeenIndex / VIDEO_GRID_COLUMNS >= rows - 3
    }

    private fun pagesToRequest(page: Page) = when {
        page.remainingInitialPages > 0 -> page.remainingInitialPages
        page.section == HomeSection.RECOMMEND -> 1
        page.section.continuesInPlayer -> 2
        else -> 1
    }

    private fun load(active: Page, count: Int, delayMs: Long = 0, explicitRefresh: Boolean = false) {
        update(active, active.state.copy(loading = true, error = null, loginExpired = false,
            noNewCards = false, requestTimedOut = false, recommendationRefreshing = explicitRefresh,
            recommendationUpdated = null))
        active.loadJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (active.section == HomeSection.RECOMMEND && active.state.cards.isEmpty()) {
                    prepareRecommendations(active, explicitRefresh)
                    return@launch
                }
                if (explicitRefresh || active.recommendationResetPending) {
                    resetRecommendations(active, explicitRefresh)
                    return@launch
                }
                if (active.section == HomeSection.RECOMMEND && active.recommendationStaged.isNotEmpty()) {
                    val cards = appendUniqueFeedItems(active.state.cards, active.recommendationStaged) { it.id }
                    active.recommendationStaged = emptyList()
                    if (cards.size > active.state.cards.size) {
                        update(active, active.state.copy(cards = cards, loading = false))
                        return@launch
                    }
                }
                if (delayMs > 0) delay(delayMs)
                var batchSize = count
                batches@ do {
                    var index = 1
                    while (index <= batchSize || active.duplicateRecommendationPages == 1) {
                        val started = System.nanoTime()
                        val oldCards = active.state.cards
                        val mutex = if (active.section.continuesInPlayer) active.requestMutex else requestMutex
                        val result = mutex.withLock {
                            if (delayMs > 0 && active.remainingInitialPages == INITIAL_FEED_PAGES) {
                                fetchPrefetchedFirstPage(active)
                            } else {
                                fetch(active)
                            }
                        }
                        val cards = withContext(mappingDispatcher) {
                            appendUniqueFeedItems(oldCards, result.cards) { it.id }
                        }
                        coroutineContext.ensureActive()
                        if (active === livePrefetch && active.firstPageLoadedAtNs == null) {
                            active.firstPageLoadedAtNs = System.nanoTime()
                        }
                        active.cursor = result.cursor
                        active.opaqueCursor = result.opaqueCursor
                        if (active.liveCategoryId != null) active.liveCategoryPage++
                        active.searchId = result.searchId
                        active.searchBacktrace = result.searchBacktrace
                        if (active.section == HomeSection.RECOMMEND) {
                            val requestedPage = active.recommendationPage++
                            val added = cards.size - oldCards.size
                            active.duplicateRecommendationPages =
                                if (result.cards.isNotEmpty() && added == 0) active.duplicateRecommendationPages + 1 else 0
                            val endReason = result.recommendationEndReason ?: when {
                                result.cards.isEmpty() -> "empty"
                                active.duplicateRecommendationPages >= 2 -> "duplicate-twice"
                                else -> null
                            }
                            timingLogger.info("recommend page=$requestedPage received=${result.cards.size} added=$added total=${cards.size}")
                            if (endReason != null) {
                                timingLogger.info("recommend reset from=$requestedPage reason=$endReason")
                                active.recommendationResetPending = true
                                active.pendingEndIndex = null
                                resetRecommendations(active, explicitRefresh = false)
                                return@launch
                            }
                        }
                        if (active.remainingInitialPages > 0) active.remainingInitialPages--
                        update(active, active.state.copy(cards = cards, hasMore = result.hasMore,
                            noNewCards = cards.size == oldCards.size))
                        if (active.section.continuesInPlayer) {
                            timingLogger.info("${active.section.name.lowercase()} batch=$index/$batchSize " +
                                "received=${result.cards.size} total=${cards.size} elapsed=${(System.nanoTime() - started) / 1_000_000}")
                        }
                        if (!result.hasMore) break@batches
                        index++
                    }
                    val endIndex = active.pendingEndIndex
                    active.pendingEndIndex = null
                    val continuePaging = endIndex != null && active.state.hasMore && nearEnd(active, endIndex)
                    batchSize = if (continuePaging) pagesToRequest(active) else 0
                } while (batchSize > 0)
                update(active, active.state.copy(loading = false))
            } catch (_: SearchVerificationRequired) {
                active.pendingEndIndex = null
                update(active, active.state.copy(loading = false, hasMore = false, searchVerificationRequired = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                active.pendingEndIndex = null
                update(active, active.state.copy(loading = false,
                    recommendationRefreshing = false,
                    error = error.message ?: "网络或平台暂不可用",
                    loginExpired = error is ContentSessionExpiredException,
                    requestTimedOut = error is FeedRequestTimeoutException))
            }
        }.also { it.start() }
    }

    private suspend fun prepareRecommendations(active: Page, explicitRefresh: Boolean) {
        val started = System.nanoTime()
        if (!explicitRefresh && !active.recommendationCacheChecked) {
            active.recommendationCacheChecked = true
            val cached = api.cachedRecommendations().mapNotNull(::cardForVideo).distinctBy { it.id }
            if (cached.size >= RECOMMENDATION_START_COUNT) {
                active.remainingInitialPages = 0
                update(active, active.state.copy(cards = cached.take(RECOMMENDATION_START_COUNT), loading = false))
                timingLogger.info("recommend startup source=cache total=$RECOMMENDATION_START_COUNT elapsed=${(System.nanoTime() - started) / 1_000_000}ms")
                return
            }
        }
        val ready = withTimeoutOrNull(RECOMMENDATION_START_TIMEOUT_MS) {
            if (!active.recommendationPublicChecked && active.recommendationStaged.isEmpty()) {
                active.recommendationPublicChecked = true
                val publicCards = withTimeoutOrNull(3_500L) {
                    try {
                        api.publicRecommendations().mapNotNull(::cardForVideo)
                    } catch (_: java.io.IOException) {
                        emptyList()
                    }
                }.orEmpty()
                active.recommendationStaged = publicCards.distinctBy { it.id }
                timingLogger.info("recommend prime public page=1 staged=${active.recommendationStaged.size}")
            }
            var attempts = 0
            while (active.recommendationStaged.size < RECOMMENDATION_START_COUNT &&
                attempts++ < RECOMMENDATION_START_ATTEMPTS
            ) {
                val requested = active.recommendationPage
                val response = active.requestMutex.withLock { fetchRecommendations(requested) }
                val retained = active.recommendationStaged
                val cards = appendUniqueFeedItems(retained, response.cards) { it.id }
                active.recommendationStaged = cards
                active.duplicateRecommendationPages =
                    if (response.hasMore && cards.size == retained.size) active.duplicateRecommendationPages + 1 else 0
                if (!response.hasMore || active.duplicateRecommendationPages >= 2) {
                    active.recommendationPage = 1
                    active.duplicateRecommendationPages = 0
                    delay(250)
                } else {
                    active.recommendationPage++
                }
                timingLogger.info("recommend prime page=$requested received=${response.cards.size} staged=${cards.size}")
            }
            active.recommendationStaged.size >= RECOMMENDATION_START_COUNT
        } ?: false
        if (!ready) throw java.io.IOException("暂未凑齐 20 条推荐")
        val first = active.recommendationStaged.take(RECOMMENDATION_START_COUNT)
        active.recommendationStaged = active.recommendationStaged.drop(RECOMMENDATION_START_COUNT)
        active.remainingInitialPages = 0
        update(active, active.state.copy(
            cards = first, loading = false, recommendationRefreshing = false,
            recommendationRefreshId = if (explicitRefresh) ++recommendationRefreshId else active.state.recommendationRefreshId,
        ))
        timingLogger.info("recommend startup source=network total=${first.size} elapsed=${(System.nanoTime() - started) / 1_000_000}ms")
        api.saveRecommendations(first.mapNotNull { it.video })
    }

    private suspend fun resetRecommendations(active: Page, explicitRefresh: Boolean) {
        var response = active.requestMutex.withLock { fetchRecommendations(1) }
        val oldCards = active.state.cards
        if (!explicitRefresh && response.cards.isEmpty()) {
            timingLogger.info("recommend reset page=1 empty, retrying once total=${oldCards.size}")
            delay(650)
            response = active.requestMutex.withLock { fetchRecommendations(1) }
        }
        if (!explicitRefresh && response.cards.isEmpty() && oldCards.isNotEmpty()) {
            active.pendingEndIndex = null
            timingLogger.info("recommend reset page=1 received=0 total=${oldCards.size}, waiting for navigation")
            update(active, active.state.copy(loading = false, hasMore = true, noNewCards = true))
            return
        }
        if (response.recommendationEndReason != null || response.cards.isEmpty() && oldCards.isEmpty()) {
            throw java.io.IOException("暂时没有新推荐，请重试")
        }
        val cards = withContext(mappingDispatcher) {
            val existingIds = oldCards.mapTo(HashSet()) { it.id }
            response.cards.filter { existingIds.add(it.id) } + oldCards
        }
        active.recommendationPage = 2
        active.duplicateRecommendationPages = 0
        active.recommendationResetPending = false
        active.remainingInitialPages = 0
        active.pendingEndIndex = null
        val added = cards.size - oldCards.size
        timingLogger.info("recommend reset page=1 received=${response.cards.size} added=$added total=${cards.size} explicit=$explicitRefresh")
        update(active, active.state.copy(
            cards = cards,
            loading = false,
            hasMore = true,
            noNewCards = cards.size == oldCards.size,
            recommendationRefreshing = false,
            recommendationRefreshId = if (explicitRefresh) ++recommendationRefreshId else active.state.recommendationRefreshId,
            recommendationUpdated = added,
        ))
    }

    private fun update(page: Page, state: HomePageState) {
        page.state = state
        if (this.page === page) mutableState.value = state
    }

    private suspend fun fetchPrefetchedFirstPage(active: Page): Result {
        val result = try {
            fetch(active)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (page !== active) throw error
            return fetch(active)
        }
        return if (page === active && result.cards.isEmpty()) fetch(active) else result
    }

    private suspend fun fetchLive(page: Page): Result {
        val gameId = page.liveCategoryId
        if (gameId != null) {
            val response = api.liveCategoryRooms(gameId, page.opaqueCursor)
            val name = liveCategories.value.firstOrNull { it.id == gameId }?.name ?: gameId
            android.util.Log.i("KuaishouLive", "category=$name page=${page.liveCategoryPage} rooms=${response.rooms.size}")
            return Result(response.rooms.map(::liveCard), response.nextCursor != null, opaqueCursor = response.nextCursor)
        }
        val cursor = page.cursor
        val response = api.liveRoomsPage(cursor)
        android.util.Log.i("KuaishouLive", "category=热门 page=${cursor + 1} rooms=${response.rooms.size}")
        val next = nextLivePageOffset(cursor, response.nextOffset, response.hasMore, response.rooms.size)
        return Result(response.rooms.map(::liveCard), hasMore = next != null, cursor = next ?: cursor)
    }

    private fun liveCard(room: LiveRoom) =
        CardItem(room.id, room.title, room.ownerName, room.coverUrl, "", liveRoom = room, live = true)

    private suspend fun fetch(page: Page): Result = when (page.section) {
        HomeSection.RECOMMEND -> fetchRecommendations(page.recommendationPage)
        HomeSection.LIVE -> fetchLive(page)
        HomeSection.SEARCH -> {
            val response = api.search(page.keyword, page.cursor, page.searchId, page.searchBacktrace)
            if (response.verificationRequired) throw SearchVerificationRequired()
            val hasMore = response.hasMore && response.cursor > page.cursor
            Result(response.videos.mapNotNull(::cardForVideo), hasMore, response.cursor, response.searchId, response.backtrace)
        }
        else -> {
            check(api.hasSession() || api.localLibrary && page.section == HomeSection.HISTORY) { "请先登录" }
            val response = when (page.section) {
                HomeSection.FAVORITES -> api.favorites(page.cursor)
                HomeSection.HISTORY -> api.history(page.cursor)
                HomeSection.WORKS -> api.authorVideos(accountUid(page), page.cursor)
                HomeSection.LIKED -> api.selfLikedVideos(accountUid(page), page.cursor)
                else -> error("页面不可用")
            }
            Result(response.videos.mapNotNull(::cardForVideo), response.hasMore, response.cursor)
        }
    }

    private suspend fun fetchRecommendations(page: Int): Result = try {
        val cards = api.recommendations(page).mapNotNull(::cardForVideo)
        Result(cards, hasMore = cards.isNotEmpty())
    } catch (ended: RecommendationPageEndedException) {
        Result(emptyList(), hasMore = false, recommendationEndReason = "result=${ended.result}")
    }

    private suspend fun accountUid(page: Page): String {
        if (page.accountUid.isBlank()) page.accountUid = api.selfProfile().secUid
        return page.accountUid
    }
}
