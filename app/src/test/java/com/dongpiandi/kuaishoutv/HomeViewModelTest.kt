package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.contract.TvContentGateway
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveRoomPage
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.model.VideoPage
import com.dongpiandi.kuaishoutv.network.RecommendationPageEndedException
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    @Test
    fun recommendationUsesTwoRequestsAndPublishesFastPageWhileOtherIsInFlight() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 20, pageDelay = { if (it == 3) 10L else 100L })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            runCurrent()
            assertEquals(listOf(1), api.pages)
            assertTrue(viewModel.state.value.cards.isEmpty())
            advanceTimeBy(100)
            runCurrent()
            assertEquals(20, viewModel.state.value.cards.size)
            advanceTimeBy(11)
            assertEquals(listOf(1, 2, 3), api.pages)
            assertEquals(40, viewModel.state.value.cards.size)
            assertTrue(viewModel.state.value.loading)
            advanceUntilIdle()
            assertEquals(60, viewModel.state.value.cards.size)
            assertEquals(60, api.savedRecommendations.size)
            assertEquals(2, api.peakConcurrentRequests)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun consecutiveEmptyPagesAfterStartupRewindAndPrependNewIds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var firstIdPage = 1
            val api = FakeGateway(itemsPerPage = 20, recommendedPage = { page ->
                if (page == 1) videos(firstIdPage++, 20) else emptyList()
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceUntilIdle()
            val page = viewModel.state.value
            assertEquals(listOf(1, 2, 3, 1), api.pages)
            assertEquals(40, page.cards.size)
            assertEquals("2-0", page.cards.first().id)
            assertEquals(20, page.recommendationUpdated)
            assertEquals(page.cards.size, page.cards.map { it.id }.distinct().size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun shortStartThenTwoEmptyDeepPagesRewindOnceAndMarkLatest() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var first = true
            val api = FakeGateway(itemsPerPage = 0, recommendedPage = { page ->
                when {
                    page == 1 && first -> videos(1, 15).also { first = false }
                    page == 2 -> videos(2, 5)
                    page == 3 -> videos(3, 11)
                    else -> emptyList()
                }
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 3, 4, 5, 1), api.pages)
            assertEquals(31, viewModel.state.value.cards.size)
            assertTrue(viewModel.state.value.noNewCards)
            assertFalse(viewModel.state.value.hasMore)
            viewModel.requestMore(30)
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 3, 4, 5, 1), api.pages)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cachedStartupFailureKeepsCardsAndBlocksPrefetchUntilPageOneSucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var failing = true
            val api = FakeGateway(itemsPerPage = 20, cachedCount = 31, recommendedPage = { page ->
                if (failing) throw IOException("test HTTP 429")
                videos(page - 1, 20)
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            runCurrent()
            val cached = viewModel.state.value.cards
            assertEquals(31, cached.size)
            assertTrue(viewModel.state.value.recommendationSilentRefresh)
            advanceUntilIdle()
            assertEquals(listOf(1), api.pages)
            assertEquals("test HTTP 429", viewModel.state.value.error)
            assertEquals(cached, viewModel.state.value.cards)
            assertFalse(viewModel.state.value.loading)

            viewModel.requestMore(19)
            advanceUntilIdle()
            assertEquals(listOf(1), api.pages)
            failing = false
            viewModel.retryRecommendationPagination()
            runCurrent()
            assertEquals(listOf(1, 1), api.pages)
            advanceUntilIdle()
            assertEquals(listOf(1, 1, 2, 3), api.pages)
            assertEquals(cached, viewModel.state.value.cards.take(31))
            assertEquals(71, viewModel.state.value.cards.size)
            assertEquals(null, viewModel.state.value.error)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun emptyOrRejectedColdStartStaysOnPageOneUntilRetrySucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var attempts = 0
            val api = FakeGateway(itemsPerPage = 20, recommendedPage = { page ->
                when (++attempts) {
                    1 -> emptyList()
                    2 -> throw RecommendationPageEndedException(0)
                    else -> videos(page, 20)
                }
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceUntilIdle()
            assertEquals(listOf(1), api.pages)
            assertTrue(viewModel.state.value.cards.isEmpty())
            assertEquals("快手推荐第 1 页暂不可用", viewModel.state.value.error)

            viewModel.retryEmptyFeed()
            advanceUntilIdle()
            assertEquals(listOf(1, 1), api.pages)
            assertTrue(viewModel.state.value.cards.isEmpty())
            assertEquals("快手推荐第 1 页暂不可用", viewModel.state.value.error)

            viewModel.retryEmptyFeed()
            advanceUntilIdle()
            assertEquals(listOf(1, 1, 1, 2, 3), api.pages)
            assertEquals(60, viewModel.state.value.cards.size)
            assertEquals(null, viewModel.state.value.error)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun switchingTabsCancelsBothRecommendationRequests() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 20)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            assertEquals(listOf(1, 2, 3), api.pages)
            viewModel.show(HomeSection.LIVE)
            advanceUntilIdle()
            assertEquals(HomeSection.LIVE, viewModel.state.value.section)
            assertEquals(setOf(2, 3), api.cancelledPages.toSet())
            viewModel.show(HomeSection.RECOMMEND)
            viewModel.requestMore(19)
            advanceUntilIdle()
            assertEquals(HomeSection.RECOMMEND, viewModel.state.value.section)
            assertTrue(viewModel.state.value.cards.size >= 60)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun openingLiveJoinsItsPrefetchAndContinuesFromTheReturnedOffset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 2, liveResponse = { offset ->
                delay(100)
                val room = LiveRoom("live-$offset", "rid", "", "", null, null, "")
                LiveRoomPage(listOf(room), offset + 12, hasMore = offset < 24)
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            viewModel.prefetchLive()
            advanceTimeBy(160)
            runCurrent()
            assertEquals(listOf(0L), api.liveOffsets)
            assertEquals(HomeSection.RECOMMEND, viewModel.state.value.section)

            viewModel.show(HomeSection.LIVE)
            runCurrent()
            assertTrue(viewModel.state.value.loading)
            assertEquals(listOf(0L), api.liveOffsets)
            advanceTimeBy(90)
            runCurrent()
            assertEquals(listOf("live-0"), viewModel.state.value.cards.map { it.id })
            assertTrue(viewModel.state.value.loading)
            assertEquals(listOf(0L, 12L), api.liveOffsets)
            advanceUntilIdle()
            assertEquals(listOf(0L, 12L, 24L), api.liveOffsets)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun liveCompletesThreeInitialPagesInTheBackgroundAndReusesThemOnEntry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 20, liveResponse = { offset ->
                delay(100)
                val room = LiveRoom("live-$offset", "rid", "", "", null, null, "")
                LiveRoomPage(listOf(room), offset + 12, hasMore = true)
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            viewModel.prefetchLive()
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 3), api.pages)
            assertEquals(listOf(0L, 12L, 24L), api.liveOffsets)
            assertEquals(HomeSection.RECOMMEND, viewModel.state.value.section)

            viewModel.show(HomeSection.LIVE)
            assertEquals(listOf("live-0", "live-12", "live-24"), viewModel.state.value.cards.map { it.id })
            assertFalse(viewModel.state.value.loading)
            advanceUntilIdle()
            assertEquals(listOf(0L, 12L, 24L), api.liveOffsets)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedLivePrefetchRetriesWhenOpeningTheTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var fail = true
            val api = FakeGateway(itemsPerPage = 2, liveResponse = { offset ->
                if (fail) throw java.io.IOException()
                LiveRoomPage(emptyList(), offset, hasMore = false)
            })
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            viewModel.prefetchLive()
            advanceUntilIdle()
            assertEquals(listOf(0L), api.liveOffsets)

            fail = false
            viewModel.show(HomeSection.LIVE)
            advanceUntilIdle()
            assertEquals(listOf(0L, 0L), api.liveOffsets)
            assertFalse(viewModel.state.value.loading)
            assertEquals(null, viewModel.state.value.error)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun localAccountKeepsUidHintAndHistoryWhenProfileVerificationFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = object : TvContentGateway by unsupportedGateway() {
                override val localLibrary = true
                override fun accountUidHint() = "test-account"
                override suspend fun selfProfile(): UserProfile {
                    delay(10)
                    throw IOException("No owner data")
                }
            }
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.refreshProfile()
            runCurrent()
            val fallback = HomeProfileState.Ready(null, setOf(HomeSection.HISTORY), "test-account")
            assertEquals(fallback, viewModel.profile.value)
            advanceUntilIdle()
            assertEquals(fallback, viewModel.profile.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun accountTabsKeepSuccessfulEmptyPagesAndReuseLoadedContent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val empty = VideoPage(emptyList(), cursor = 0, hasMore = false)
            val historyVideo = ShortVideo(
                id = "history", description = "", authorName = "", authorSecUid = "",
                authorAvatarUrl = null, playUrls = listOf("https://example.invalid/video"),
                coverUrl = null, durationMs = 0, likeCount = 0, commentCount = 0,
            )
            var historyCalls = 0
            val api = object : TvContentGateway by unsupportedGateway() {
                override val localLibrary = false
                override fun hasSession() = true
                override suspend fun selfProfile() =
                    UserProfile("User", "", "account", null, 0, 0, 0, 0, "")

                override suspend fun authorVideos(authorSecUid: String, cursor: Long) = empty
                override suspend fun authorLikedVideos(authorSecUid: String, cursor: Long) = empty
                override suspend fun favorites(cursor: Long): VideoPage = throw java.io.IOException()
                override suspend fun history(cursor: Long): VideoPage {
                    historyCalls++
                    return empty.copy(videos = listOf(historyVideo))
                }
            }
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.refreshProfile()
            advanceUntilIdle()
            val profile = viewModel.profile.value as HomeProfileState.Ready
            assertEquals(
                setOf(HomeSection.HISTORY, HomeSection.WORKS, HomeSection.LIKED),
                profile.sections,
            )
            viewModel.show(HomeSection.WORKS)
            assertEquals(emptyList<CardItem>(), viewModel.state.value.cards)
            assertFalse(viewModel.state.value.loading)
            assertFalse(viewModel.state.value.hasMore)
            viewModel.show(HomeSection.HISTORY)
            advanceUntilIdle()
            assertEquals(listOf("history"), viewModel.state.value.cards.map { it.id })
            assertEquals(1, historyCalls)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class FakeGateway(
        private val itemsPerPage: Int,
        private val liveResponse: suspend (Long) -> LiveRoomPage = { LiveRoomPage(emptyList(), it, false) },
        private val pageDelay: (Int) -> Long = { 10L },
        private val cachedCount: Int = 0,
        private val recommendedPage: FakeGateway.(Int) -> List<ShortVideo> = { videos(it, itemsPerPage) },
    ) : TvContentGateway by unsupportedGateway() {
        val pages = mutableListOf<Int>()
        val cancelledPages = mutableListOf<Int>()
        val liveOffsets = mutableListOf<Long>()
        var peakConcurrentRequests = 0
        private var concurrentRequests = 0

        override suspend fun cachedRecommendations() = videos(0, cachedCount)
        override fun recommendationCacheScope() = "visitor"
        var savedRecommendations = emptyList<ShortVideo>()
        override suspend fun saveRecommendations(videos: List<ShortVideo>, expectedScope: String?) {
            assertEquals("visitor", expectedScope)
            savedRecommendations = videos
        }

        fun videos(page: Int, count: Int) = List(count) { index ->
            ShortVideo(
                id = "$page-$index", description = "", authorName = "", authorSecUid = "",
                authorAvatarUrl = null, playUrls = listOf("https://example.invalid/video"),
                coverUrl = null, durationMs = 0, likeCount = 0, commentCount = 0,
            )
        }

        override suspend fun recommendations(page: Int): List<ShortVideo> {
            pages += page
            concurrentRequests++
            peakConcurrentRequests = maxOf(peakConcurrentRequests, concurrentRequests)
            try {
                delay(pageDelay(page))
                return recommendedPage(page)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                cancelledPages += page
                throw cancelled
            } finally {
                concurrentRequests--
            }
        }

        override suspend fun liveRoomsPage(offset: Long): LiveRoomPage {
            liveOffsets += offset
            return liveResponse(offset)
        }
    }
}

private fun unsupportedGateway(): TvContentGateway = TvContentGateway::class.java.let { type ->
    type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        error("Unexpected gateway call: ${method.name}")
    })!!
}
