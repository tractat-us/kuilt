package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import us.tractat.kuilt.core.PeerId

/**
 * The peer id that a mesh presents on its links.
 *
 * **It remembers nothing.** An app may make a new one for each dial, or keep one. A dial after a lost link needs no number from the
 * session before: it says on the new link that it has no link to the peer, and so the new one replaces the dead one. This
 * class is left from when that took a count, and is about to go.
 *
 * @property selfId the peer id whose links these are.
 * @sample us.tractat.kuilt.core.fabric.sampleLinkMemory
 */
public class LinkMemory(public val selfId: PeerId) {
    override fun toString(): String = "LinkMemory($selfId)"
}

/**
 * A [LinkMemory] for each peer id that a loom presents.
 *
 * It keeps the 1,024 ids asked for last. Nothing depends on it, since a [LinkMemory] remembers nothing.
 */
public class LinkMemories {
    private val lock = reentrantLock()
    private val memories = Recent<PeerId, LinkMemory>(IDS)

    /** The one memory of [selfId], made at the first call. */
    public fun of(selfId: PeerId): LinkMemory =
        lock.withLock { (memories[selfId] ?: LinkMemory(selfId)).also { memories[selfId] = it } }

    private companion object {
        const val IDS = 1_024
    }
}

/** The last [cap] entries written. Not thread-safe. */
internal class Recent<K, V>(private val cap: Int) {
    private val entries = LinkedHashMap<K, V>()

    operator fun get(key: K): V? = entries[key]

    operator fun set(key: K, value: V) {
        entries.remove(key)
        entries[key] = value
        if (entries.size > cap) entries.remove(entries.keys.first())
    }
}
