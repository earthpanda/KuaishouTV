package com.dongpiandi.kuaishoutv

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveCategoryScrollTest {
    @Test fun centersInteriorChipAndClampsToBothEnds() {
        assertEquals(0, liveCategoryScrollOffset(0, 120, 1900, 700))
        assertEquals(650, liveCategoryScrollOffset(950, 100, 1900, 700))
        assertEquals(1200, liveCategoryScrollOffset(1780, 110, 1900, 700))
    }

    @Test fun leavesViewportAtOriginWhenAllChipsFit() {
        assertEquals(0, liveCategoryScrollOffset(400, 130, 550, 700))
    }
}
