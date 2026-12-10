package com.dongpiandi.kuaishoutv.data

import com.dongpiandi.kuaishoutv.VIDEO_GRID_COLUMNS

internal const val INITIAL_FEED_PAGES = 3

internal fun isNearFeedEnd(itemCount: Int, lastSeenIndex: Int): Boolean =
    lastSeenIndex >= 0 && lastSeenIndex >= itemCount - VIDEO_GRID_COLUMNS * 2

/** Stop at an empty page or stalled cursor; a duplicate page can still advance the cursor. */
internal fun nextLivePageOffset(
    offset: Long,
    nextOffset: Long,
    hasMore: Boolean,
    roomCount: Int,
): Long? = nextOffset.takeIf { hasMore && roomCount > 0 && it > offset }
