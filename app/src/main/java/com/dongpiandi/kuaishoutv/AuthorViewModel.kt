package com.dongpiandi.kuaishoutv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dongpiandi.kuaishoutv.contract.TvContentGateway
import com.dongpiandi.kuaishoutv.data.INITIAL_FEED_PAGES
import com.dongpiandi.kuaishoutv.data.appendUniqueFeedItems
import com.dongpiandi.kuaishoutv.data.isNearFeedEnd
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.model.VideoCollection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AuthorSection { WORKS, COLLECTIONS, COLLECTION }

internal data class AuthorState(
    val section: AuthorSection = AuthorSection.WORKS,
    val videos: List<CardItem> = emptyList(),
    val collections: List<VideoCollection> = emptyList(),
    val loading: Boolean = false,
    val hasMore: Boolean = true,
    val error: String? = null,
) {
    val itemCount get() = if (section == AuthorSection.COLLECTIONS) collections.size else videos.size
}

internal class AuthorViewModel(
    private val api: TvContentGateway,
    private val authorId: String,
    private val mappingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private class Page(section: AuthorSection, val collectionId: String = "") {
        var state = AuthorState(section)
        var cursor = 0L
        var remainingInitialPages = INITIAL_FEED_PAGES
        var pendingEndIndex: Int? = null
        val visitedCursors = mutableSetOf<Long>()
    }

    private data class PageResult(val state: AuthorState, val cursor: Long, val hasMore: Boolean)

    private val worksPage = Page(AuthorSection.WORKS)
    private val collectionsPage = Page(AuthorSection.COLLECTIONS)
    private var collectionPage: Page? = null
    private var activePage = worksPage
    private val mutableState = MutableStateFlow(activePage.state)
    val state = mutableState.asStateFlow()
    val worksState get() = worksPage.state
    private val mutableProfile = MutableStateFlow<UserProfile?>(null)
    val profile = mutableProfile.asStateFlow()
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                mutableProfile.value = api.authorProfile(authorId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The list can still be browsed when the profile header is unavailable.
            }
        }
        load(activePage, INITIAL_FEED_PAGES)
    }

    fun show(section: AuthorSection, collectionId: String = "") {
        val nextPage = when (section) {
            AuthorSection.WORKS -> worksPage
            AuthorSection.COLLECTIONS -> collectionsPage
            AuthorSection.COLLECTION -> {
                if (collectionId.isBlank()) return
                collectionPage?.takeIf { it.collectionId == collectionId }
                    ?: Page(section, collectionId).also { collectionPage = it }
            }
        }
        if (activePage === nextPage) {
            retry()
            return
        }
        loadJob?.cancel()
        activePage.pendingEndIndex = null
        activePage.state = activePage.state.copy(loading = false)
        activePage = nextPage
        mutableState.value = nextPage.state
        if (nextPage.remainingInitialPages > 0 || nextPage.state.error != null) {
            load(nextPage, nextPage.remainingInitialPages.coerceAtLeast(1))
        }
    }

    fun requestMore(lastSeenIndex: Int) {
        val page = activePage
        val state = page.state
        if (!state.hasMore || state.itemCount == 0 || state.error != null ||
            !isNearFeedEnd(state.itemCount, lastSeenIndex)) return
        if (state.loading) {
            if (page.remainingInitialPages > 0) {
                page.pendingEndIndex = maxOf(page.pendingEndIndex ?: lastSeenIndex, lastSeenIndex)
            }
            return
        }
        load(page, page.remainingInitialPages.takeIf { it > 0 } ?: 2)
    }

    fun retry() {
        val page = activePage
        if (page.state.error != null) load(page, page.remainingInitialPages.coerceAtLeast(1))
    }

    private fun load(page: Page, count: Int) {
        if (page.state.loading || !page.state.hasMore) return
        publish(page, page.state.copy(loading = true, error = null))
        loadJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                var batchSize = count
                do {
                    for (index in 1..batchSize) {
                        if (!page.state.hasMore) break
                        val requestedCursor = page.cursor
                        val result = fetch(page, requestedCursor)
                        coroutineContext.ensureActive()
                        page.visitedCursors.add(requestedCursor)
                        val hasMore = result.hasMore && result.cursor > 0 && result.cursor !in page.visitedCursors
                        page.cursor = result.cursor
                        if (page.remainingInitialPages > 0) page.remainingInitialPages--
                        publish(page, result.state.copy(hasMore = hasMore))
                    }
                    val endIndex = page.pendingEndIndex
                    page.pendingEndIndex = null
                    batchSize = if (page.state.hasMore && endIndex != null &&
                        isNearFeedEnd(page.state.itemCount, endIndex)) 2 else 0
                } while (batchSize > 0)
                publish(page, page.state.copy(loading = false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                coroutineContext.ensureActive()
                page.pendingEndIndex = null
                publish(page, page.state.copy(loading = false, error = error.message ?: "请重试"))
            }
        }.also { it.start() }
    }

    private fun publish(page: Page, state: AuthorState) {
        page.state = state
        if (activePage === page) mutableState.value = state
    }

    private suspend fun fetch(page: Page, cursor: Long): PageResult {
        val state = page.state
        if (state.section == AuthorSection.COLLECTIONS) {
            val result = api.authorCollections(authorId, cursor)
            val collections = withContext(mappingDispatcher) {
                appendUniqueFeedItems(state.collections, result.collections, VideoCollection::id)
            }
            return PageResult(state.copy(collections = collections), result.cursor, result.hasMore)
        }
        val result = if (state.section == AuthorSection.WORKS) api.authorVideos(authorId, cursor)
            else api.collectionVideos(page.collectionId, cursor)
        val videos = withContext(mappingDispatcher) {
            appendUniqueFeedItems(state.videos, result.videos.mapNotNull(::cardForVideo), CardItem::id)
        }
        return PageResult(state.copy(videos = videos), result.cursor, result.hasMore)
    }
}
