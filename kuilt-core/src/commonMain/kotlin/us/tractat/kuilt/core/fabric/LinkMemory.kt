package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import us.tractat.kuilt.core.PeerId

/**
 * What one peer id remembers about its links, so that a peer which dials again is let back in.
 *
 * Say a phone sleeps, and you let its link go and dial it again. The phone still holds the old link and has to choose
 * between the two. Each end says on every link how often it has let a peer go. So the phone sees that the new link is
 * the later one, and takes it. That count is what is kept here.
 *
 * **Make one for each peer id you present, and keep it for as long as you dial.** A [us.tractat.kuilt.core.Loom] is the
 * place for it, since a client's session ends with its link and the next dial makes a new one. With a new memory for
 * each dial, the far end cannot tell the new link from the dead one, and may keep the dead one.
 *
 * **Never share one between two ids.** The far end sees the count. One that moves under two ids at once shows that they
 * belong together. That is why it holds its [selfId], and a mesh takes its own id from here. A loom that presents
 * several ids keeps a [LinkMemories].
 *
 * It also holds the highest count heard from each peer, to tell that peer if it starts again and has forgotten. It
 * keeps the 1,024 peers heard from last. One that falls out is told nothing: a new link of its may lose to a dead one
 * once for each time it had let a peer go.
 *
 * An app makes one and passes it on. It cannot set the numbers. It is safe to use from several sessions at once.
 *
 * @property selfId the peer id whose links these are.
 * @sample us.tractat.kuilt.core.fabric.sampleLinkMemory
 */
public class LinkMemory(public val selfId: PeerId) {
    private val lock = reentrantLock()
    private var count = 0L
    private val highest = Recent<PeerId, Long>(PEERS)

    /** How many times a session of [selfId] has let a peer go, whoever it was. It never goes down. */
    internal val drops: Long get() = lock.withLock { count }

    /** The highest [drops] that [peer] has told [selfId], or 0. */
    internal fun heardFrom(peer: PeerId): Long = lock.withLock { highest[peer] ?: 0 }

    /** A session has let a peer go, and with it every link they had. Returns [drops] with this one in it. */
    internal fun dropped(): Long = lock.withLock { afterOneMore(count).also { count = it } }

    /**
     * [peer] said [theirs] on a new link. If it once heard more from [selfId] than the count says, then this memory is
     * younger than that link: the app started again. The count moves past it, so that the next link wins.
     */
    internal fun told(peer: PeerId, theirs: ReplaceableSettings) = lock.withLock {
        highest[peer] = maxOf(highest[peer] ?: 0, theirs.drops)
        if (theirs.heard > count) count = afterOneMore(theirs.heard)
    }

    override fun toString(): String = "LinkMemory($selfId)"

    private companion object {
        const val PEERS = 1_024

        /** One more. It stops at the top and never wraps, since a far end can name any count. */
        fun afterOneMore(count: Long): Long = if (count == Long.MAX_VALUE) count else count + 1
    }
}

/**
 * A [LinkMemory] for each peer id that a loom presents.
 *
 * It keeps the 1,024 ids asked for last. The next link of an id that fell out starts as if the app had started again.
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
