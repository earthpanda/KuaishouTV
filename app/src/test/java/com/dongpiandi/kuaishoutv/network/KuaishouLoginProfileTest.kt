package com.dongpiandi.kuaishoutv.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KuaishouLoginProfileTest {
    @Test fun readsReportedOwnerFieldsEvenWhenCookieUidDiffers() {
        val body = """{"data":{"ownerInfo":{"id":123,"originUserId":"site-origin","userId":"alias",
            "name":"测试昵称","avatar":"https://example.invalid/profile.jpg"}}}"""
        val parsed = readLiveOwner(decodeProfileJson(body).value, "cookie-only")
        assertEquals(mapOf("uid" to "123", "nickname" to "测试昵称",
            "avatar" to "https://example.invalid/profile.jpg"), parsed.fields)
        assertTrue(parsed.diagnostic.contains("id=number/true"))
        assertTrue(parsed.diagnostic.contains("cookieUid=differs"))
        assertTrue(!parsed.diagnostic.contains("cookie-only"))
    }

    @Test fun readsWrappedJsonAndFallsBackToOriginIdWhenPrimaryIdIsMissing() {
        val body = JsonPrimitive(
            """{"data":{"ownerInfo":{"originUserId":"site-origin","avatar":{"url":"//example.invalid/avatar.png"}}}}""",
        ).toString()
        val decoded = decodeProfileJson(body)
        assertEquals("decoded-string", decoded.status)
        val parsed = readLiveOwner(decoded.value, "site-origin")
        assertEquals(mapOf("uid" to "site-origin", "avatar" to "https://example.invalid/avatar.png"), parsed.fields)
        assertTrue(parsed.diagnostic.contains("avatar=object/true"))
    }

    @Test fun identifiesMissingPathAndUnusableFieldsWithoutVerifyingSession() {
        val missing = readLiveOwner(decodeProfileJson("""{"data":{"userInfo":{}}}""").value, "cookie-only")
        assertEquals("data.ownerInfo=missing", missing.diagnostic)
        assertTrue(missing.fields.isEmpty())
        val invalid = readLiveOwner(
            decodeProfileJson("""{"data":{"ownerInfo":{"id":0,"name":true,"avatar":[],"counts":{}}}}""").value,
            "cookie-only",
        )
        assertTrue(invalid.fields.isEmpty())
        assertTrue(invalid.diagnostic.contains("id=number/false"))
        assertTrue(invalid.diagnostic.contains("name=boolean/false"))
        assertTrue(invalid.diagnostic.contains("avatar=array/false"))
        assertEquals("invalid-json-string", decodeProfileJson(JsonPrimitive("{").toString()).status)
        val nameOnly = readLiveOwner(decodeProfileJson("""{"data":{"ownerInfo":{"name":"测试昵称"}}}""").value, null)
        assertEquals(mapOf("nickname" to "测试昵称"), nameOnly.fields)
        assertFalse("uid" in nameOnly.fields)
    }

    @Test fun reportsNestedKeysWithoutLoggingValuesOrValueLikeKeys() {
        val response = Json.parseToJsonElement(
            """{"data":{"ownerInfo":{"uid":"never-log-this","https://example.invalid/?secret=1":0},"items":[{"name":"hidden"}]},"result":1}""",
        )
        assertEquals(
            listOf("$.data", "$.data.items", "$.data.items[].name", "$.data.ownerInfo", "$.data.ownerInfo.<redacted-key>",
                "$.data.ownerInfo.uid", "$.result"),
            profileJsonKeys(response),
        )
    }

    @Test fun stsResultDoesNotDependOnReturningAnAccessToken() {
        val body = Json.parseToJsonElement("""{"result":1}""") as JsonObject
        val reply = readSsoReply(200, body, "fixture")
        assertTrue(reply.accepted)
        assertNull(reply.token)
        assertFalse(readSsoReply(403, body, "fixture").accepted)
    }

    @Test fun passTokenSupportsSidKeysWithinData() {
        val wrapped = JsonPrimitive("""{"result":"1","data":{"fixture.at":"sample-ticket"}}""").toString()
        val body = decodeProfileJson(wrapped).value as JsonObject
        assertEquals("sample-ticket", readSsoReply(200, body, "fixture").token)
        assertNull(readSsoReply(200, body, "other").token)
    }

    @Test fun authTokenOnlyTravelsToOfficialHttpsStsPaths() {
        assertTrue(isOfficialStsUrl("https://www.kuaishou.com/rest/infra/sts".toHttpUrl()))
        assertTrue(isOfficialStsUrl("https://id.kuaishou.com/rest/infra/sts".toHttpUrl()))
        assertFalse(isOfficialStsUrl("http://www.kuaishou.com/rest/infra/sts".toHttpUrl()))
        assertFalse(isOfficialStsUrl("https://www.kuaishou.com:444/rest/infra/sts".toHttpUrl()))
        assertFalse(isOfficialStsUrl("https://www.kuaishou.com/rest/infra/sts/redirect".toHttpUrl()))
        assertFalse(isOfficialStsUrl("https://example.invalid/rest/infra/sts".toHttpUrl()))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun wwwStsStopsAfterSuccessOrTwoRetries() = runTest {
        val attempts = mutableListOf<Long>()
        retryWwwSts {
            attempts.add(testScheduler.currentTime)
            attempts.size == 2
        }
        assertEquals(listOf(0L, 500L), attempts)
        attempts.clear()
        retryWwwSts {
            attempts.add(testScheduler.currentTime)
            false
        }
        assertEquals(listOf(500L, 1_000L, 1_500L), attempts)
    }
}
