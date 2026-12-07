package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.contract.TvContentGateway
import com.dongpiandi.kuaishoutv.model.CollectionPage
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.model.VideoCollection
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
class AuthorViewModelTest {
    @Test
    fun showsFirstPageWhileTheInitialBatchContinuesAndCoalescesDemand() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val cursors = mutableListOf<Long>()
            val api = object : TvContentGateway by unusedGateway() {
                override suspend fun authorVideos(authorSecUid: String, cursor: Long): VideoPage {
                    cursors += cursor
                    delay(10)
                    val next = when (cursor) {
                        0L -> 100L
                        else -> cursor - 10
                    }
                    return VideoPage(listOf(video("$cursor")), next, hasMore = true)
                }
            }
            val viewModel = AuthorViewModel(api, "author", dispatcher)
            advanceTimeBy(10)
            runCurrent()
            assertEquals(listOf("0"), viewModel.state.value.videos.map { it.id })
            assertTrue(viewModel.state.value.loading)
            assertEquals(listOf(0L, 100L), cursors)

            repeat(5) { viewModel.requestMore(0) }
            advanceUntilIdle()
            assertEquals(listOf(0L, 100L, 90L, 80L, 70L), cursors)
            assertEquals(listOf("0", "100", "90", "80", "70"), viewModel.state.value.videos.map { it.id })
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun returningFromCollectionReusesItsListAndStopsAtARepeatedCursor() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val collection = VideoCollection("mix", "合集", "", null, 2, 0)
            val listCursors = mutableListOf<Long>()
            val detailCursors = mutableListOf<Long>()
            val api = object : TvContentGateway by unusedGateway() {
                override suspend fun authorVideos(authorSecUid: String, cursor: Long) =
                    VideoPage(emptyList(), 0, hasMore = false)

                override suspend fun authorCollections(authorSecUid: String, cursor: Long): CollectionPage {
                    listCursors += cursor
                    return CollectionPage(listOf(collection), 1, hasMore = true)
                }

                override suspend fun collectionVideos(collectionId: String, cursor: Long): VideoPage {
                    assertEquals("mix", collectionId)
                    detailCursors += cursor
                    return VideoPage(listOf(video("$cursor")), 2, hasMore = true)
                }
            }
            val viewModel = AuthorViewModel(api, "author", dispatcher)
            viewModel.show(AuthorSection.COLLECTIONS)
            advanceUntilIdle()
            assertEquals(listOf(collection), viewModel.state.value.collections)
            assertFalse(viewModel.state.value.hasMore)

            viewModel.show(AuthorSection.COLLECTION, "mix")
            advanceUntilIdle()
            assertEquals(listOf(0L, 2L), detailCursors)
            assertEquals(listOf("0", "2"), viewModel.state.value.videos.map { it.id })

            viewModel.show(AuthorSection.COLLECTIONS)
            advanceUntilIdle()
            assertEquals(listOf(0L, 1L), listCursors)
            assertEquals(listOf(collection), viewModel.state.value.collections)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun video(id: String) = ShortVideo(
        id = id, description = "", authorName = "", authorSecUid = "", authorAvatarUrl = null,
        playUrls = listOf("https://example.invalid/video"), coverUrl = null,
        durationMs = 0, likeCount = 0, commentCount = 0,
    )

    private fun unusedGateway(): TvContentGateway = TvContentGateway::class.java.let { type ->
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            error("Unexpected gateway call: ${method.name}")
        })!!
    }
}
