package com.dongpiandi.kuaishoutv.data

/** Preserve the order already shown to the user while dropping repeated content IDs. */
fun <T> appendUniqueFeedItems(existing: List<T>, batch: List<T>, id: (T) -> String): List<T> {
    val known = existing.mapTo(mutableSetOf(), id)
    return existing + batch.filter { known.add(id(it)) }
}

