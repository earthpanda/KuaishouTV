package com.dongpiandi.kuaishoutv.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KuaishouPublicProfileTest {
    @Test fun readsLiveAvatarAndNicknameFromMatchingPublicOwner() {
        val html = """<script>window.__INITIAL_STATE__ = {"account":{"ownerInfo":{
            "id":"public-handle","originUserId":123,"name":"测试;昵称",
            "avatar":{"url":"//p1.a.yximgs.com/photo.png"}}}}</script>"""
        val profile = readPublicProfilePage(html, setOf("123"))
        assertEquals(PublicProfile("public-handle", "测试;昵称", "https://p1.a.yximgs.com/photo.png"), profile)
    }

    @Test fun readsWwwProfileAndDoesNotUseAVisitorOrUnrelatedAuthor() {
        val html = """<script>window.__INITIAL_STATE__={"account":{"userInfo":{"id":900,"name":"访客"}},
            "page":{"userProfile":{"userId":123,"profile":{"user_name":"本人","headurl":"https://p2.a.yximgs.com/photo.png"}}},
            "feed":[{"ownerInfo":{"id":123,"avatar":"https://example.invalid/wrong.png"}}]};</script>"""
        assertEquals(
            PublicProfile(nickname = "本人", avatarUrl = "https://p2.a.yximgs.com/photo.png"),
            readPublicProfilePage(html, setOf("123")),
        )
        assertEquals(PublicProfile(), readPublicProfilePage(html, setOf("unknown")))
    }

    @Test fun onlyUsesTheMatchingLiveListAuthor() {
        val root = Json.parseToJsonElement("""{"data":{"list":[{"gameLiveInfo":[{"liveInfo":[
            {"author":{"id":"other","headerUrl":"https://example.invalid/wrong.png"}},
            {"author":{"id":"public-handle","name":"本人","headerUrl":"//p2.a.yximgs.com/photo.png"}}
        ]}]}]}}""") as JsonObject
        assertEquals(PublicProfile("public-handle", "本人", "https://p2.a.yximgs.com/photo.png"),
            readPublicListing(root, setOf("public-handle")))
    }

    @Test fun keepsNumericUidForMatchingAndPrefersOwnerPublicIdForDisplay() {
        val owner = readLiveOwner(Json.parseToJsonElement(
            """{"data":{"ownerInfo":{"id":"public-handle","originUserId":123,"name":"本人"}}}""",
        ), "123")
        assertEquals("public-handle", owner.publicId)
        assertNull(displayProfileId("123"))
        assertEquals("123", accountProfileId("123"))
    }
}
