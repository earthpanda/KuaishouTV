package com.ai.playback.internal

import org.junit.Assert.*
import org.junit.Test

class NetworkMediaUriTest {
    @Test fun httpsDoesNotRequestCleartextPermissionOrRewriteSignedUrl() {
        val url = "https://media.example:443/a%20b.mp4?key=a%2Fb&expires=123&part=1&part=2"
        assertTrue(NetworkMediaUri.allowed(url, false) { error("HTTPS must not check cleartext") })
    }

    @Test fun httpUsesOnlyTheActualHostPolicy() {
        val checked = mutableListOf<String>()
        assertTrue(NetworkMediaUri.allowed("http://127.0.0.1:18765/media.mp4", false) {
            checked += it; it == "127.0.0.1"
        })
        assertEquals(listOf("127.0.0.1"), checked)
        assertFalse(NetworkMediaUri.allowed("http://other.example/media.mp4", false) { false })
    }

    @Test fun httpsCompatibilityEntryNeverAdmitsHttp() {
        assertFalse(NetworkMediaUri.allowed("http://media.example/a.mp4", true) { error("must remain HTTPS-only") })
        assertTrue(NetworkMediaUri.allowed("https://media.example/a.mp4", true) { false })
    }

    @Test fun invalidOrAmbiguousInputsDoNotReachTheNativeSource() {
        for (value in listOf("", "//media.example/a.mp4", "file:///a.mp4", "content://media/a", "ftp://media/a",
            "https:a.mp4", "https:///a.mp4", "https://u:p@media.example/a.mp4", "https://u@media.example/a.mp4",
            "https://media.example/a.mp4#part", "https://media.example:0/a.mp4", "https://media.example:65536/a.mp4",
            "https://media.example/a b.mp4", "https://media.example/a.mp4\nX-Test: injected")) {
            assertFalse(value, NetworkMediaUri.allowed(value, false) { error("invalid URI must not request a policy decision") })
        }
    }
}
