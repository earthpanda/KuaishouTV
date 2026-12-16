package com.dongpiandi.kuaishoutv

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
