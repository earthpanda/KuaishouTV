package com.dongpiandi.kuaishoutv

import org.junit.Assert.*
import org.junit.Test

class RemoteSeekMathTest {
    @Test fun tapUsesOnePercentWithinLimits() {
        assertEquals(11_000L, RemoteSeekMath.target(10_000, 30_000, true, 0))
        assertEquals(70_000L, RemoteSeekMath.target(60_000, 1_800_000, true, 0))
    }
    @Test fun holdAcceleratesAndClampsToTimeline() {
        val tap = RemoteSeekMath.target(60_000, 120_000, true, 0)!!
        val early = RemoteSeekMath.target(60_000, 120_000, true, 1000)!!
        val later = RemoteSeekMath.target(60_000, 120_000, true, 4000)!!
        assertTrue(tap < early && early < later)
        assertEquals(0L, RemoteSeekMath.target(1000, 120_000, false, 20_000))
        assertEquals(120_000L, RemoteSeekMath.target(1000, 120_000, true, 20_000))
        assertNull(RemoteSeekMath.target(0, 0, true, 0))
    }
}
