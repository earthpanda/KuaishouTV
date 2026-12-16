package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.data.mergeRecommendationCache
import com.dongpiandi.kuaishoutv.model.ShortVideo
import org.junit.Assert.assertEquals
import org.junit.Test

class HomePanelContentTest {
    private val recommendations = (1..10).map { video("r$it") }
    private val favorites = (1..4).map { video("f$it") }
    private val recents = (1..4).map { video("h$it") }

    @Test
    fun midCardsUseFirstTwoRecommendations() {
        val selection = selectPanelVideos(recommendations, favorites, recents)

        assertEquals(listOf("r1", "r2"), selection.recommendations.map { it.id })
    }

    @Test
    fun columnsKeepOwnOrderUpToThree() {
        val selection = selectPanelVideos(recommendations, favorites, recents)

        assertEquals(listOf("f1", "f2", "f3"), selection.favorites.map { it.id })
        assertEquals(listOf("h1", "h2", "h3"), selection.recents.map { it.id })
    }

    @Test
    fun shortFavoriteColumnIsFilledWithRecommendations() {
        val selection = selectPanelVideos(recommendations, favorites.take(1), recents)

        assertEquals(3, selection.favorites.size)
        assertEquals("f1", selection.favorites.first().id)
        // r1/r2 已用于中列，补位从 r3 起
        assertEquals(listOf("r3", "r4"), selection.favorites.drop(1).map { it.id })
    }

    @Test
    fun emptyColumnsFillThreeRecommendationsEachWithoutDuplicates() {
        val selection = selectPanelVideos(recommendations, emptyList(), emptyList())

        assertEquals(3, selection.favorites.size)
        assertEquals(3, selection.recents.size)
        val allFill = selection.favorites.map { it.id } + selection.recents.map { it.id }
        assertEquals(allFill.size, allFill.toSet().size)
        assertEquals(listOf("r3", "r4", "r5"), selection.favorites.map { it.id })
        assertEquals(listOf("r6", "r7", "r8"), selection.recents.map { it.id })
    }

    @Test
    fun columnFillSkipsVideosAlreadyUsedByMidCardsAndOtherColumns() {
        val selection = selectPanelVideos(recommendations, favorites.take(1), emptyList())

        // 中列占用 r1/r2；收藏列 = f1 + r3/r4；最近观看列从 r5 起补
        assertEquals(listOf("f1", "r3", "r4"), selection.favorites.map { it.id })
        assertEquals(listOf("r5", "r6", "r7"), selection.recents.map { it.id })
    }

    @Test
    fun unusableVideosNeverConsumeSlots() {
        val invalid = video("bad").copy(playUrls = emptyList())
        val selection = selectPanelVideos(listOf(invalid) + recommendations, emptyList(), emptyList())

        assertEquals(listOf("r1", "r2"), selection.recommendations.map { it.id })
    }

    @Test
    fun thinNetworkResultKeepsOlderCacheAndStillFillsTwoRecommendationSlots() {
        val cached = (1..5).map { video(it.toString()) }
        val merged = mergeRecommendationCache(listOf(video("fresh")), cached)

        assertEquals(listOf("fresh", "1", "2", "3", "4", "5"), merged.map { it.id })
        val selection = selectPanelVideos(merged, emptyList(), emptyList())
        assertEquals(listOf("fresh", "1"), selection.recommendations.map { it.id })
    }

    @Test
    fun recommendationCacheOnlyGrowsAndDeduplicates() {
        val existing = (1..3).map { video(it.toString()) }
        val incoming = listOf(video("2"), video("4"))
        val merged = mergeRecommendationCache(incoming, existing)

        assertEquals(listOf("2", "4", "1", "3"), merged.map { it.id })
        assertEquals(existing, mergeRecommendationCache(emptyList(), existing))
        assertEquals(incoming, mergeRecommendationCache(incoming, emptyList()))
    }

    @Test
    fun recommendationCacheIsCappedAt240() {
        val existing = (1..200).map { video("e$it") }
        val incoming = (1..100).map { video("n$it") }

        assertEquals(240, mergeRecommendationCache(incoming, existing).size)
    }

    private fun video(id: String) = ShortVideo(
        id = id,
        description = "Video $id",
        authorName = "Author",
        authorSecUid = "",
        authorAvatarUrl = null,
        playUrls = listOf("https://example.test/$id.mp4"),
        coverUrl = "https://example.test/$id.jpg",
        durationMs = 17_000,
        likeCount = 0,
        commentCount = 0,
    )
}
