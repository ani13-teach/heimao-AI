package me.rerere.rikkahub.utils

/** Reorders the requested keys in their existing slots, keeping new items and current item values. */
internal fun <T, K> List<T>.reorderedByKeys(order: List<K>, keyOf: (T) -> K): List<T> {
    val requestedKeys = order.toSet()
    val currentItems = associateBy(keyOf)
    val reordered = order.distinct().mapNotNull(currentItems::get).iterator()
    return map { item -> if (keyOf(item) in requestedKeys) reordered.next() else item }
}
