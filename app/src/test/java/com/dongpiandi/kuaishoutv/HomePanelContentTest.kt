package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.data.mergeRecommendationCache
import com.dongpiandi.kuaishoutv.model.ShortVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomePanelContentTest {
    private val recommendations = (1..5).map { video(it.toString()) }

    @Test
    fun firstRecommendationFillsTheLeadWithoutHistory() {
        val (lead, cards) = selectHomeVideos(null, recommendations)

        assertEquals(recommendations.first(), lead)
        assertEquals(recommendations.drop(1).take(2), cards)
    }

    @Test
    fun historyLeadIsExcludedFromRecommendationSlots() {
        val history = recommendations[1]
        val (lead, cards) = selectHomeVideos(history, recommendations)

        assertEquals(history, lead)
        assertEquals(recommendations.filterNot { it.id == history.id }.take(2), cards)
    }

    @Test
    fun unusableRecommendationsDoNotFillTheLeadOrConsumeSlots() {
        val invalid = video("invalid").copy(playUrls = emptyList())
        assertNull(selectHomeVideos(null, listOf(invalid)).first)

        val input = listOf(invalid, recommendations[0]) + recommendations
        val (lead, cards) = selectHomeVideos(null, input)
        assertEquals(recommendations[0], lead)
        assertEquals(recommendations.drop(1).take(2), cards)
    }

    @Test
    fun thinNetworkResultKeepsOlderCacheAndStillFillsTwoRecommendationSlots() {
        val cached = (1..5).map { video(it.toString()) }
        val merged = mergeRecommendationCache(listOf(video("fresh")), cached)

        assertEquals(listOf("fresh", "1", "2", "3", "4", "5"), merged.map { it.id })
        val (lead, cards) = selectHomeVideos(cached.first(), merged)
        assertEquals(cached.first(), lead)
        assertEquals(listOf("fresh", "2"), cards.map { it.id })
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
