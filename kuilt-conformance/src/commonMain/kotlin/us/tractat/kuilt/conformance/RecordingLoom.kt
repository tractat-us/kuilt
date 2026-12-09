package us.tractat.kuilt.conformance

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.Tag

/**
 * [inner], recording every frame its seams receive: what a co-player sees, for
 * [TwoWorldComparison].
 *
 * Build a room factory over it, and [received] returns everything that factory's rooms were handed,
 * below every framing a room adds. Each frame appears as two entries, in arrival order: the sender's
 * peer id as UTF-8, then the payload. The id is part of what a co-player learns, though no payload
 * carries it. A frame with no sender adds only its payload.
 *
 * It records a frame when the room reads it from the seam, so a frame the room never reads is not
 * there. It does not record the seam's peer set, which names the same ids its frames' senders do.
 *
 * A room's reconnect asks the loom for its seam again and checks it is handed back the same one, so
 * a seam [inner] has woven before is answered with the wrapper it got then. One [RecordingLoom] may
 * serve several rooms; use one per room to keep their transcripts apart.
 */
public class RecordingLoom(private val inner: Loom) : Loom by inner {
    private val lock = reentrantLock()
    private val frames = mutableListOf<ByteArray>()
    private val wrapped = mutableListOf<RecordingSeam>()

    /** Every frame received so far, as sender id then payload, in arrival order. */
    public fun received(): List<ByteArray> = lock.withLock { frames.map { it.copyOf() } }

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val seam = inner.weave(rendezvous)
        return lock.withLock { wrapped.firstOrNull { it.inner === seam } ?: RecordingSeam(seam).also { wrapped += it } }
    }

    // Delegation would forward these to [inner]'s own, past [weave].
    override suspend fun host(pattern: Pattern): Seam = weave(Rendezvous.New(pattern))

    override suspend fun join(tag: Tag): Seam = weave(Rendezvous.Existing(tag))

    private fun record(swatch: Swatch) {
        val sender = swatch.sender?.value?.encodeToByteArray()
        val payload = swatch.toByteArray()
        lock.withLock {
            if (sender != null) frames += sender
            frames += payload
        }
    }

    private inner class RecordingSeam(val inner: Seam) : Seam by inner {
        override val incoming: Flow<Swatch> = inner.incoming.onEach(::record)
    }
}
