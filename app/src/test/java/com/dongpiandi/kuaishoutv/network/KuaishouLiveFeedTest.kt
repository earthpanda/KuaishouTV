package com.dongpiandi.kuaishoutv.network

import java.io.IOException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KuaishouLiveFeedTest {
    @Test fun keepsIdenticalCommentsWithDifferentIdsAcrossFullBatches() {
        val poll = DanmakuPoll("room")
        fun response(ids: IntRange, cursor: String): FeedResponse {
            val comments = ids.joinToString(",") {
                """{"type":"comment","id":"$it","content":"同一条文字","author":{"userId":"42"}}"""
            }
            return KuaishouLiveFeed.decode(
                """{"result":1,"cursor":"$cursor","pullCycleSeconds":3,"liveStreamFeeds":[$comments]}""",
            )
        }
        val first = poll.accept(response(1..10, "a"))
        assertEquals(10, first.messages.size)
        assertEquals(10, first.commentCount)
        val next = poll.accept(response(9..18, "b"))
        assertEquals((11..18).map { "id:$it" }, next.messages.map { it.id })
        assertEquals(10, next.feedCount)
        assertEquals(10, next.commentCount)
        assertEquals(3, next.pullCycleSeconds)
        assertEquals("b", next.cursor)
    }

    @Test fun decodesNestedJsonAndOnlyAcceptsComments() {
        val response = KuaishouLiveFeed.decode(JsonPrimitive(
            """{"result":1,"cursor":"next","pullCycleSeconds":99,"currentWatchingCount":"1886",
               "liveStreamFeeds":[{"type":"comment","id":"a","content":"评论","author":{"userName":"主播","userId":42},"time":17},
               {"type":"gift","content":"不要显示"},{"type":"comment","content":"  "}]}""",
        ).toString())

        assertEquals(3, response.feedCount)
        assertEquals("评论", response.comments.single().text)
        assertEquals("42", response.comments.single().userId)
        assertEquals(17L, response.comments.single().timeMs)
        assertEquals("next", response.cursor)
        assertEquals("1886", response.watchingCount)
        assertEquals(10, response.pullCycleSeconds)
    }

    @Test fun remembersCursorAndDeduplicatesAcrossPolls() {
        val poll = DanmakuPoll("room")
        val response = KuaishouLiveFeed.decode(
            """{"result":1,"cursor":"next","pullCycleSeconds":0,"liveStreamFeeds":[
                {"type":"comment","content":"same","time":1,"author":{"userId":"1"}},
                {"type":"comment","content":"same","time":1,"author":{"userId":"1"}},
                {"type":"comment","content":"same","time":1,"author":{"userId":"2"}}]}""",
        )
        val event = poll.accept(response)
        assertEquals(1, event.pullCycleSeconds)
        assertEquals(2, event.messages.size)
        assertNotEquals(event.messages[0].id, event.messages[1].id)
        val repeated = poll.accept(response.copy(cursor = null))
        assertEquals("next", repeated.cursor)
        assertEquals(emptyList<String>(), repeated.messages)
        assertEquals(0, repeated.emptyStreak)
    }

    @Test fun emptyResponsesStaySuccessfulAndFailuresRetainLastAudience() {
        val poll = DanmakuPoll("room")
        val response = KuaishouLiveFeed.decode("""{"result":1,"currentWatchingCount":1886,"liveStreamFeeds":[]}""")
        repeat(5) { index ->
            val event = poll.accept(response)
            assertNull(event.errorMessage)
            assertEquals(index + 1, event.emptyStreak)
        }
        val failed = poll.failure()
        assertEquals("弹幕连接失败", failed.errorMessage)
        assertEquals("1886", failed.watchingCount)
        assertEquals(listOf(1, 2, 4, 8, 8, 8, 8), (1..7).map { KuaishouLiveFeed.retrySeconds(it) })
    }

    @Test(expected = IOException::class) fun rejectsUnsuccessfulResult() {
        KuaishouLiveFeed.decode("""{"result":2,"liveStreamFeeds":[]}""")
    }
}
