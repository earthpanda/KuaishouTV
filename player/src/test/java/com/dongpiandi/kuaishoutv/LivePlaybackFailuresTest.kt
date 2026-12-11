package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.model.LiveFailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePlaybackFailuresTest {
    @Test fun threeUnresolvedRefreshesOpenBreakerWithNetworkGuidance() {
        val failures = LivePlaybackFailures()
        repeat(2) {
            val attempt = failures.record(LiveFailureKind.NO_CANDIDATES, roomRefreshFailed = true)
            assertFalse(attempt.categoryUnavailable)
            assertEquals(LiveFailureKind.NO_CANDIDATES, attempt.kind)
        }

        val exhausted = failures.record(LiveFailureKind.NO_CANDIDATES, roomRefreshFailed = true)
        assertTrue(exhausted.categoryUnavailable)
        assertEquals(3, exhausted.consecutive)
        assertEquals(LiveFailureKind.NETWORK, exhausted.kind)
    }

    @Test fun explicitOfflineBreaksRefreshFailureSequenceAndFrameResetsBreaker() {
        val failures = LivePlaybackFailures()
        repeat(2) { failures.record(LiveFailureKind.NETWORK, roomRefreshFailed = true) }
        val offline = failures.record(LiveFailureKind.OFFLINE, roomRefreshFailed = false)
        assertEquals(LiveFailureKind.OFFLINE, offline.kind)
        assertTrue(offline.categoryUnavailable)

        val empty = failures.record(LiveFailureKind.NO_CANDIDATES, roomRefreshFailed = true)
        assertEquals(LiveFailureKind.NO_CANDIDATES, empty.kind)
        failures.onFrame()
        val afterFrame = failures.record(LiveFailureKind.PLAYBACK, roomRefreshFailed = false)
        assertEquals(1, afterFrame.consecutive)
        assertFalse(afterFrame.categoryUnavailable)
    }
}
