package com.dongpiandi.kuaishoutv.network

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class KuaishouFeedTest {
    @Test
    fun usesPlayablePhotosInPartialResponses() {
        val videos = parseRecommendations(
            """
            {
              "errors": [{"message": "unavailable photo"}],
              "data": {
                "visionNewRecoFeed": {
                  "result": 1,
                  "feeds": [
                    {"photo": null},
                    {
                      "photo": {
                        "id": "video-1", "caption": "标题", "duration": 12000,
                        "photoUrl": "https://video.example.org/video.mp4", "videoRatio": 0.5625
                      },
                      "author": {"id": "author-1", "name": "作者", "headerUrl": null}
                    }
                  ]
                }
              }
            }
            """.trimIndent(),
        )

        val video = videos.single()
        assertEquals("video-1", video.id)
        assertEquals("author-1", video.authorSecUid)
        assertEquals(12_000L, video.durationMs)
        assertEquals(0.5625f, checkNotNull(video.aspectRatio), 0.001f)
        assertEquals(listOf("https://video.example.org/video.mp4"), video.playUrls)
    }

    @Test
    fun failedPhotosDoNotLookLikeEndOfFeed() {
        assertThrows(IOException::class.java) {
            parseRecommendations(
                """{"data":{"visionNewRecoFeed":{"result":1,"feeds":[{"photo":null}]}}}""",
            )
        }
    }
}
