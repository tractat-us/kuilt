package us.tractat.kuilt.identity

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * The most recently used [capacity] answers of [compute], keyed on the compressed point's bytes.
 *
 * Only a point is kept. A refusal is never stored, so an off-curve key is checked again every time it
 * is presented, and nothing cached can turn a refusal into a point. Lookups compare the bytes'
 * content, never the array's identity, so a key parsed afresh from its name still finds its point.
 * Both directions are copied: the cache keeps its own copy of the key and of the point, and every
 * caller gets a fresh copy of the point, so no caller's later write reaches another caller's answer.
 *
 * Safe under a multi-threaded dispatcher: one lock guards the entries and the counts, and [compute]
 * runs outside it, so two threads missing on one key may both compute it and store the same bytes.
 * Past [capacity] the least recently used entry goes.
 */
internal class ExpandedPointCache(
    private val capacity: Int,
    private val compute: (ByteArray) -> ByteArray?,
) {
    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val lock = reentrantLock()

    // Insertion order is recency: a hit removes its entry and puts it back at the end, so the first
    // entry is always the least recently used.
    private val entries = LinkedHashMap<PointKey, ByteArray>()
    private var hits = 0L
    private var misses = 0L
    private var evictions = 0L

    /** [compute]'s answer for [compressed], from the cache when it holds one. */
    fun expand(compressed: ByteArray): ByteArray? {
        val key = PointKey(compressed.copyOf())
        lock.withLock {
            val cached = entries.remove(key)
            if (cached != null) {
                entries[key] = cached
                hits++
                return cached.copyOf()
            }
            misses++
        }
        val point = compute(key.bytes.copyOf()) ?: return null
        lock.withLock {
            entries.remove(key)
            entries[key] = point.copyOf()
            while (entries.size > capacity) {
                entries.remove(entries.keys.iterator().next())
                evictions++
            }
        }
        return point
    }

    /** Whether a point for [compressed] is held now. For tests. */
    fun contains(compressed: ByteArray): Boolean = lock.withLock { PointKey(compressed) in entries }

    /** The cache's counts at one instant. For tests. */
    fun stats(): Stats = lock.withLock { Stats(size = entries.size, hits = hits, misses = misses, evictions = evictions) }

    data class Stats(val size: Int, val hits: Long, val misses: Long, val evictions: Long)

    /** A compressed point as a map key: equal by content, unlike a bare [ByteArray]. */
    private class PointKey(val bytes: ByteArray) {
        private val hash = bytes.contentHashCode()

        override fun equals(other: Any?): Boolean = other is PointKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = hash
    }
}
