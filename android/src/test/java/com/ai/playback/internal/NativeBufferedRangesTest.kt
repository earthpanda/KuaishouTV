package com.ai.playback.internal

import com.ai.playback.PlaybackBufferedRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeBufferedRangesTest {
    @Test fun oldSourceAndSupersededSeekCannotOverwriteCurrentRange() {
        val current = PlaybackBufferedRange(4, 3_000, 4_000)
        assertEquals(current, NativeBufferedRanges.reduce(current, 4, 3, 9, "9", 0, 10_000))
        assertEquals(current, NativeBufferedRanges.reduce(current, 4, 4, 9, "8", 0, 10_000))
        assertEquals(current, NativeBufferedRanges.reduce(current, 4, 4, 9, "invalid", 0, 10_000))
        assertEquals(PlaybackBufferedRange(4, 3_200, 4_200),
            NativeBufferedRanges.reduce(current, 4, 4, 9, "9", 3_200, 4_200))
    }

    @Test fun unknownClearsCoverageButMalformedRangesDoNotCreateOne() {
        val current = PlaybackBufferedRange(4, 3_000, 4_000)
        assertNull(NativeBufferedRanges.reduce(current, 4, 4, 9, "9", -1, -1))
        assertNull(NativeBufferedRanges.reduce(current, 4, 4, 9, "9", -1, 200))
        assertNull(NativeBufferedRanges.reduce(current, 4, 4, 9, "9", 500, 500))
    }
}
