package com.dongpiandi.kuaishoutv.data

import com.dongpiandi.kuaishoutv.VIDEO_GRID_COLUMNS

internal const val INITIAL_FEED_PAGES = 3

internal fun isNearFeedEnd(itemCount: Int, lastSeenIndex: Int): Boolean =
    lastSeenIndex >= 0 && lastSeenIndex >= itemCount - VIDEO_GRID_COLUMNS * 2

/** Preserve the order already shown to the user while dropping repeated content IDs. */
internal fun <T> appendUniqueFeedItems(existing: List<T>, batch: List<T>, id: (T) -> String): List<T> {
    val known = existing.mapTo(mutableSetOf(), id)
    return existing + batch.filter { known.add(id(it)) }
}

/** Stop at an empty page or stalled cursor; a duplicate page can still advance the cursor. */
internal fun nextLivePageOffset(
    offset: Long,
    nextOffset: Long,
    hasMore: Boolean,
    roomCount: Int,
): Long? = nextOffset.takeIf { hasMore && roomCount > 0 && it > offset }
