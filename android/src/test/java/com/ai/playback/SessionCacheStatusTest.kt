package com.ai.playback

import com.ai.playback.SessionCacheStatus.FallbackReason
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionCacheStatusTest {
    @Test
    fun fallbackReasonPreservesExistingCodesAndReportsUnavailableIndex() {
        val expected = listOf(
            FallbackReason.UNCACHEABLE_ORIGIN, FallbackReason.CHANGED_ORIGIN, FallbackReason.INVALID_RESPONSE,
            FallbackReason.INVALID_BODY, FallbackReason.MISSING_IDENTITY, FallbackReason.OFFSET_MISMATCH,
            FallbackReason.CAPACITY, FallbackReason.STORAGE_UNAVAILABLE, FallbackReason.STORAGE_IO,
            FallbackReason.REQUEST_EXHAUSTED, FallbackReason.INTERNAL, FallbackReason.INDEX_UNAVAILABLE
        )
        expected.forEachIndexed { index, value -> assertEquals(value, FallbackReason.fromNative(index + 1L)) }
        assertEquals(FallbackReason.UNKNOWN, FallbackReason.fromNative(0))
        assertEquals(FallbackReason.UNKNOWN, FallbackReason.fromNative(99))
    }
}
