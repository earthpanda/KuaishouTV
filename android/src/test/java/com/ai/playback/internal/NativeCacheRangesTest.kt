package com.ai.playback.internal

import com.ai.playback.SessionCacheRange
import com.ai.playback.SessionCacheRanges

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeCacheRangesTest {
    @Test fun acceptsOnlyOrderedNonoverlappingRanges() {
        assertEquals(emptyList<SessionCacheRange>(), NativeCacheRanges.parse(""))
        assertEquals(listOf(SessionCacheRange(0, 10), SessionCacheRange(30, 40)),
            NativeCacheRanges.parse("0:10;30:40;"))
        for (invalid in listOf("0:10", "0:10;10:12;", "0:10;5:20;", "-1:2;", "1:1;", "1:x;", "1:2;;"))
            assertNull(invalid, NativeCacheRanges.parse(invalid))
        assertNull(NativeCacheRanges.parse((0..256).joinToString("") { "${it * 2}:${it * 2 + 1};" }))
    }

    @Test fun snapshotPreservesGenerationAndCannotBeMutatedByConsumer() {
        val snapshot = requireNotNull(NativeCacheRanges.snapshot(42, "0:10;30:40;"))
        assertEquals(SessionCacheRanges(42, listOf(SessionCacheRange(0, 10), SessionCacheRange(30, 40))), snapshot)
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (snapshot.ranges as MutableList<SessionCacheRange>).clear()
        }
        assertNull(NativeCacheRanges.snapshot(42, "0:10;10:12;"))
    }
}
