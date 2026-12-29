package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.ReentrantLock
import kotlinx.atomicfu.locks.withLock
import us.tractat.kuilt.core.PayloadTooLarge

/** A link as a [PeerWriter] sees it. */
internal interface WritableLink {
    /**
     * Give [frame] its place here ([GivenFrame]). Called under the seam's lock.
     *
     * @param last it is this end's goodbye, and this end sends nothing here after it.
     */
    fun give(frame: ByteArray, last: Boolean = false): GivenFrame

    /** Why a payload of [bytes] cannot go here, or `null`. */
    fun oversizeOrNull(bytes: Int): PayloadTooLarge?
}

/**
 * The one writer to a peer of a mesh, for as long as [outbox] lasts. It takes a frame, puts it on the link that is live by then, and waits until
 * that link is through with it. So the frames keep their order when a link is replaced.
 *
 * **Choosing the link and putting the frame on it are one step under [lock].** So this end's goodbye, which [giveGoodbye] puts on
 * the link after it was replaced, is always behind the frame. `PeerWriterLincheckTest` runs the two against each other.
 *
 * @param lock the seam's, which guards [outbox] and says which link is live.
 * @param live the peer's live link, or `null` if it has none. Called under [lock].
 * @param onFailed a link did not take a frame. Called outside [lock]. By the time it returns, that link is not the live one.
 * @param onLost the frame that was in hand is lost to its peer. Called under [lock].
 */
internal class PeerWriter<L : WritableLink>(
    private val lock: ReentrantLock,
    private val outbox: PeerOutbox,
    private val live: () -> L?,
    private val onFailed: (link: L, why: Throwable) -> Unit,
    private val onLost: (PeerOutbox.Frame, Wakeups) -> Unit,
) {
    /** Returns once the peer has gone. */
    suspend fun run() {
        while (step()) Unit
    }

    /** One frame, or a wait for one. Returns `false` once the peer has gone. */
    suspend fun step(): Boolean {
        val wakes = Wakeups()
        var link: L? = null
        val given = lock.withLock {
            if (outbox.isOver) return false
            val frame = outbox.next(wakes) ?: return@withLock null
            val on = checkNotNull(live()) { "a peer with a queue has a live link" }
            link = on
            val refusal = on.oversizeOrNull(frame.bytes.size - MeshWire.TYPE_BYTES)
            if (refusal == null) on.give(frame.bytes).also { frame.given = it } else null.also { finish(PeerOutbox.Fate.TooLarge(refusal), wakes) }
        }
        wakes.run()
        val on = link
        when {
            on == null -> outbox.awaitWork()
            given != null -> {
                given.start()
                settle(on, given.await())
            }
        }
        return true
    }

    /** [link] is through with the frame in hand. */
    private fun settle(link: L, handover: Handover) {
        if (handover is Handover.Failed) onFailed(link, handover.why)
        val wakes = Wakeups()
        lock.withLock {
            when {
                handover is Handover.Failed && !handover.mayHaveArrived && live() !== link -> outbox.again(wakes)
                else -> finish(if (handover is Handover.Failed) PeerOutbox.Fate.Lost else PeerOutbox.Fate.Sent, wakes)
            }
        }
        wakes.run()
    }

    /** The frame in hand is over. MUST be called with [lock] held. */
    private fun finish(fate: PeerOutbox.Fate, wakes: Wakeups) {
        outbox.finish(fate, wakes)?.let { onLost(it, wakes) }
    }
}

/** This end's goodbye on a link that is no longer the live one: in its place behind the frame that a [PeerWriter] may have there. */
internal fun WritableLink.giveGoodbye(lock: ReentrantLock): GivenFrame = lock.withLock { give(MeshWire.encodeGoodbye(), last = true) }
