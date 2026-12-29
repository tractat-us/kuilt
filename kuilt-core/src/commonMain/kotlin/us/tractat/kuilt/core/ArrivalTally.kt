package us.tractat.kuilt.core

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.flow.StateFlow

/**
 * [Seam.arrivedFrom] for a seam that reaches a peer over several links or seams, which come and go: their sum, which does not
 * go down when one of them goes.
 *
 * Each reading adds what every source has grown by since the last one. What a source counted after the last reading and before it
 * went is not added. A count that went down has started again, so all of it is new.
 *
 * **The sources are read under no lock of this tally's.** They take locks of their own, and [Seam.arrivedFrom] may be called by
 * whoever holds one of those: a mesh publishes its peers under its lock, and a collector can run right there. So a reading may be
 * overtaken by another. One that was is thrown away and made again, since an older count would look like a new start.
 *
 * @param K what a source is known by. One that comes back as another is a new source.
 * @param here the seam's own [Seam.peers]. A peer that has left is forgotten.
 */
internal class ArrivalTally<K : Any>(private val here: StateFlow<Set<PeerId>>) {
    private class Counted<K>(val total: Long, val last: Map<K, Long>)

    /** Taken last of all, and nothing is called under it. */
    private val lock = reentrantLock()

    // Each entry is replaced, never changed, so whoever holds one can tell whether it is still the latest.
    private val counted = mutableMapOf<PeerId, Counted<K>>()

    /** How many peers it remembers something of. For tests. */
    internal val remembered: Int get() = lock.withLock { counted.size }

    /** The sum for [peer], or `null` if it is not here or no source can tell. [sources] may run more than once. */
    fun read(peer: PeerId, sources: () -> Map<K, Long?>): Long? {
        while (true) {
            val before = lock.withLock { forgetWhoLeft(); counted[peer] }
            if (peer !in here.value) return null
            val now = sources()
            if (now.values.all { it == null }) return null
            val next = (before ?: Counted(0, emptyMap())).plus(now)
            val taken = lock.withLock { (counted[peer] === before).also { if (it) counted[peer] = next } }
            if (taken) return next.total
        }
    }

    private fun forgetWhoLeft() {
        counted.keys.retainAll(here.value)
    }

    /** A source that cannot tell just now keeps its last count, so that it does not come back as a new one. */
    private fun Counted<K>.plus(now: Map<K, Long?>): Counted<K> {
        val grown = now.entries.sumOf { (source, count) -> if (count == null) 0L else count - (last[source]?.takeIf { it <= count } ?: 0L) }
        val kept = buildMap { now.forEach { (source, count) -> (count ?: last[source])?.let { put(source, it) } } }
        return Counted(total + grown, kept)
    }
}
