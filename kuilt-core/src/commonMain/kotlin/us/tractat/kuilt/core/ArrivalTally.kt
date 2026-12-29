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
 * @param K what a source is known by. One that comes back as another is a new source.
 * @param here the seam's own [Seam.peers]. A peer that has left is forgotten.
 */
internal class ArrivalTally<K : Any>(private val here: StateFlow<Set<PeerId>>) {
    private class Counted<K> {
        var total = 0L
        var last: Map<K, Long> = emptyMap()
    }

    private val lock = reentrantLock()
    private val counted = mutableMapOf<PeerId, Counted<K>>()

    /**
     * The sum for [peer], or `null` if it is not here or no source can tell. [sources] runs under this tally's own lock, so that an
     * older reading never comes after a newer one. It must not wait for anything that waits for a reading.
     */
    fun read(peer: PeerId, sources: () -> Map<K, Long?>): Long? = lock.withLock {
        val listed = here.value
        if (counted.size > 2 * listed.size) counted.keys.retainAll(listed)
        if (peer !in listed) {
            counted.remove(peer)
            return@withLock null
        }
        val now = buildMap { sources().forEach { (source, count) -> if (count != null) put(source, count) } }
        if (now.isEmpty()) return@withLock null
        val its = counted.getOrPut(peer) { Counted() }
        its.total += now.entries.sumOf { (source, count) -> count - (its.last[source]?.takeIf { it <= count } ?: 0L) }
        its.last = now
        its.total
    }
}
