package com.dongpiandi.kuaishoutv.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KuaishouLiveTest {
    @Test fun keepsCategoriesPastTheFormerUiLimit() {
        val groups = (1..24).chunked(8).joinToString(",") { group ->
            group.joinToString(",", prefix = """{"gameInfos":[""", postfix = "]}") {
                """{"id":"$it","name":"分类$it","roomCount":${25 - it}}"""
            }
        }
        val categories = parseLiveCategories(Json.parseToJsonElement("""{"list":[$groups]}""").jsonObject)
        assertEquals((1..24).map(Int::toString), categories.map { it.id })
    }

    @Test fun onlyConfirmedOfflinePageReportsRoomOffline() {
        fun html(entry: String) = "<script>window.__INITIAL_STATE__ = {\"liveroom\":{\"playList\":[$entry]}};</script>"
        val offline = html("""{"author":{"id":"expected"},"isLiving":false}""")
        val placeholder = html("""{"isLiving":false}""")
        val activeWithoutUrls = html("""{"author":{"id":"expected"},"isLiving":false,"liveStream":{"id":"stream"}}""")
        val playable = html("""{"author":{"id":"expected"},"isLiving":false,"liveStream":{"hlsPlayUrl":"https://example.com/live.m3u8"}}""")

        assertThrows(RoomOfflineException::class.java) { parseRoomPageStreams(offline, "expected") }
        assertThrows(IllegalArgumentException::class.java) { parseRoomPageStreams(offline, "different") }
        assertTrue(parseRoomPageStreams(placeholder, "expected").isEmpty())
        assertTrue(parseRoomPageStreams(activeWithoutUrls, "expected").isEmpty())
        assertEquals(listOf("https://example.com/live.m3u8"), parseRoomPageStreams(playable, "expected").map { it.url })
    }

    @Test fun parsesRoomPageAndPreservesSignedCandidatesInOrder() {
        val hls = "https://example.com/live.m3u8?txSecret=A%2Fb&txTime=abc"
        val avc = "https://example.com/avc.flv?txSecret=F%2Be&txTime=abc"
        val hevc = "https://example.com/hevc.flv?txSecret=X%2Bd&txTime=abc"
        val state = parseInitialState("""
            <script>window.__INITIAL_STATE__ = {"liveroom":{"playList":[{
            "caption":"a;undefined","optional":undefined,"liveStream":{
              "hlsPlayUrl":"$hls","playUrls":{
                "hevc":{"adaptationSet":{"representation":[{"url":"$hevc","bitrate":5000}]}},
                "h264":{"adaptationSet":{"representation":[{"url":"$avc","bitrate":1500}]}}
              }
            }}]}};(function(){})()</script>
        """.trimIndent())
        val room = state.getValue("liveroom").jsonObject.getValue("playList").jsonArray.first().jsonObject
        assertEquals("\"a;undefined\"", room.getValue("caption").toString())
        assertEquals("null", room.getValue("optional").toString())
        assertEquals(listOf(hls, avc, hevc), parseLiveStreamUrls(room.getValue("liveStream").jsonObject))
    }
}
