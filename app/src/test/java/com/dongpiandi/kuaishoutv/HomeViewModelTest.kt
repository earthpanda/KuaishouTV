package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.contract.TvContentGateway
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveRoomPage
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.model.VideoPage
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
    fun continuationWaitsForTheThreeInitialPagesAndRepeatedDemandCoalesces() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 2)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            assertEquals(listOf(1, 2), api.pages)
            assertEquals(2, viewModel.state.value.cards.size)

            repeat(8) { viewModel.requestMore(1) }
            advanceTimeBy(10)
            runCurrent()
            assertEquals(listOf(1, 2, 3), api.pages)
            assertEquals(4, viewModel.state.value.cards.size)
            advanceUntilIdle()

            assertEquals(listOf(1, 2, 3, 4, 5), api.pages)
            assertEquals(1, api.peakConcurrentRequests)
            assertEquals(10, viewModel.state.value.cards.size)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun prefetchedContentCanSatisfyTheQueuedDemand() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 20)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            viewModel.requestMore(19)
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 3), api.pages)
            assertEquals(60, viewModel.state.value.cards.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun switchingTabsCancelsTheRequestAndResumesFromTheLastCompletedPage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 2)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            viewModel.show(HomeSection.LIVE)
            advanceUntilIdle()
            assertEquals(HomeSection.LIVE, viewModel.state.value.section)
            assertFalse(viewModel.state.value.hasMore)
            assertEquals(listOf(2), api.cancelledPages)
            viewModel.show(HomeSection.RECOMMEND)
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 2, 3), api.pages)
            assertEquals(6, viewModel.state.value.cards.size)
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
            val api = FakeGateway(itemsPerPage = 2, liveResponse = { offset ->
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
    ) : TvContentGateway by unsupportedGateway() {
        val pages = mutableListOf<Int>()
        val cancelledPages = mutableListOf<Int>()
        val liveOffsets = mutableListOf<Long>()
        var peakConcurrentRequests = 0
        private var concurrentRequests = 0

        override suspend fun recommendations(page: Int): List<ShortVideo> {
            pages += page
            concurrentRequests++
            peakConcurrentRequests = maxOf(peakConcurrentRequests, concurrentRequests)
            try {
                delay(10)
                return List(itemsPerPage) { index ->
                    ShortVideo(
                        id = "$page-$index", description = "", authorName = "", authorSecUid = "",
                        authorAvatarUrl = null, playUrls = listOf("https://example.invalid/video"),
                        coverUrl = null, durationMs = 0, likeCount = 0, commentCount = 0,
                    )
                }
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
