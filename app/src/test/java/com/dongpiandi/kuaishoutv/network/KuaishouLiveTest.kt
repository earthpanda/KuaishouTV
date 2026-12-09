package com.dongpiandi.kuaishoutv.network

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class KuaishouLiveTest {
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
