package com.dongpiandi.kuaishoutv.network

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KuaishouWebProfileTest {
    @Test fun keepsSuccessfulDetailsAcrossEmptyAndPartialProbes() {
        val capture = WebProfileCapture()
        val photo = "https://p1.a.yximgs.com/avatar.png"
        val complete = WebProfileProbe(PublicProfile(nickname = "syt", avatarUrl = photo), true, 200, false, "dom")
        assertEquals(complete, capture.accept(complete))
        assertEquals(complete, capture.accept(null))
        assertEquals(complete, capture.accept(complete.copy(profile = PublicProfile(), rendered = false)))
        val enriched = capture.accept(complete.copy(
            profile = PublicProfile(id = "public-handle"), apiStatus = null,
        ))
        assertEquals(PublicProfile("public-handle", "syt", photo), enriched?.profile)
        assertEquals(200, enriched?.apiStatus)
        assertEquals(enriched, capture.accept(complete.copy(profile = PublicProfile("other", "other", photo))))
    }

    @Test fun rejectsSidebarMenuLabelsAndNormalizesAvatarUrls() {
        val bad = requireNotNull(readWebProfileProbe(
            """{"rendered":true,"nickname":"更多 ›","avatar":"p1-plat.wskwai.com/avatar.png"}""",
        ))
        assertNull(bad.profile.nickname)
        assertEquals("https://p1-plat.wskwai.com/avatar.png", bad.profile.avatarUrl)
        assertEquals("syt", webProfileNickname("syt ›"))
        assertEquals("https://www.kuaishou.com/avatar.png", profileAvatarUrl("avatar.png", KUAISHOU_ORIGIN))
        assertEquals("https://www.kuaishou.com/images/avatar.png", profileAvatarUrl("/images/avatar.png", KUAISHOU_ORIGIN))
        assertNull(profileAvatarUrl("data:image/png;base64,a", KUAISHOU_ORIGIN))
    }

    @Test fun decodesWebViewAccountWithoutUsingNumericIdAsHandle() {
        val raw = JsonPrimitive(
            """{"rendered":true,"nickname":"测试昵称","avatar":"//p1.a.yximgs.com/avatar.png","id":"123","source":"dom"}""",
        ).toString()
        val probe = requireNotNull(readWebProfileProbe(raw))
        assertTrue(probe.rendered)
        assertEquals(PublicProfile(nickname = "测试昵称", avatarUrl = "https://p1.a.yximgs.com/avatar.png"), probe.profile)
    }

    @Test fun keepsAnExplicitPublicHandleAndSameOriginApiStatus() {
        val probe = requireNotNull(readWebProfileProbe(
            """{"rendered":true,"nickname":"测试昵称","avatar":"https://p1.a.yximgs.com/avatar.png",
                "id":"public-handle","apiStatus":200,"apiPending":false,"source":"api"}""",
        ))
        assertEquals("public-handle", probe.profile.id)
        assertEquals("api", probe.source)
        assertEquals(200, probe.apiStatus)
        assertFalse(probe.apiPending)
    }

    @Test fun cacheRequiresWwwTicketAndSeparatesAccounts() {
        assertNull(wwwProfileSessionKey(mapOf("userId" to "123", "did" to "visitor")))
        val first = wwwProfileSessionKey(mapOf("userId" to "123", "kuaishou.server.web_st" to "old"))
        assertEquals(first, wwwProfileSessionKey(mapOf("userId" to "123", "passToken" to "new")))
        assertNotEquals(first, wwwProfileSessionKey(mapOf("userId" to "456", "passToken" to "new")))
        assertNotEquals(
            wwwProfileSessionKey(mapOf("passToken" to "first")),
            wwwProfileSessionKey(mapOf("passToken" to "second")),
        )
        assertTrue(wwwProfileSessionKey(mapOf("kuaishou.server.webday7_st" to "known-variant")) != null)
    }
}
