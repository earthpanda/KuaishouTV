package com.dongpiandi.kuaishoutv.network

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class KuaishouFeedTest {
    @Test
    fun recommendationDiagnosticsRetainHttpStatusAndDistinguishTimeoutAndGraphQl() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .body("".toResponseBody())
                .build()
        }.build()
        var code: Int? = null
        val httpError = assertThrows(IOException::class.java) {
            runBlocking {
                client.newCall(Request.Builder().url("https://example.invalid/").build())
                    .awaitBody { code = it }
            }
        }
        val http = recommendationFailureFields(code, httpError)
        val timeout = recommendationFailureFields(null, FeedRequestTimeoutException(SocketTimeoutException()))
        val graphQl = recommendationFailureFields(200, assertThrows(IOException::class.java) {
            parseRecommendations(
                """{"errors":[{"message":"Cannot read property 'map' of undefined"}],"data":{"visionNewRecoFeed":null}}""",
            )
        })
        assertEquals("failed=HTTP429 code=429 exception=FeedHttpException", http)
        assertEquals("failed=SocketTimeoutException code=none exception=SocketTimeoutException", timeout)
        assertEquals("failed=GraphQL code=200 exception=FeedGraphQlException", graphQl)
        println("HTTP fixture $http")
        println("Timeout fixture $timeout")
        println("GraphQL fixture $graphQl")
    }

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
