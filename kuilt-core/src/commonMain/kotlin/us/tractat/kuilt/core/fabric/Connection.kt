package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import kotlin.time.Duration

/**
 * A point-to-point, message-oriented duplex link between exactly two peers.
 *
 * The minimal SPI a message transport (WebSocket, gRPC bidi stream, Nearby)
 * implements to become a kuilt fabric. Stream transports (TCP) do not
 * implement this directly — they provide a kotlinx-io Source/Sink and use
 * `:kuilt-stream`'s `framed()` to obtain a `Connection`.
 *
 * Each frame is a whole message; the link preserves frame boundaries and FIFO order.
 *
 * **Neither [send] nor [close] may report a failure as a cancellation** — the obligation
 * [us.tractat.kuilt.core.Seam.close] states in full, for the same reason and with the same
 * `withTimeout` trap. `MeshSeam` closes a whole roster of connections under a best-effort guard, so
 * one callee-minted `CancellationException` here cancels that loop and leaks every remaining link
 * (#1826).
 */
public interface Connection {
    /**
     * Send one whole message. Suspends until the transport accepts it (backpressure).
     *
     * A send failure must **not** be reported as a cancellation — see [us.tractat.kuilt.core.Seam.close].
     * That includes a link that has died: a transport reporting its own closure as a cancellation is
     * the commonest way to break this, and Ktor's WebSocket session does it (#3083). Catch the
     * cancellation, call `currentCoroutineContext().ensureActive()` so the caller's own still
     * propagates, and throw an ordinary exception.
     * `ConnectionSendConformanceSuite` holds a transport to this only where that transport subclasses
     * it; a binding nobody wrote is not checked.
     *
     * **Suspend rather than block the thread.** Every link of a `MeshSeam` has a writer on the seam's own dispatcher, so one that
     * blocks takes a thread from the others.
     *
     * Not for concurrent use: `MeshSeam` and `LinkSeam` send one frame at a time on a link.
     */
    public suspend fun send(frame: ByteArray)

    /** Whole messages received from the peer, in order. Single-collection. */
    public val incoming: Flow<ByteArray>

    /**
     * What this link can do: the largest frames it carries, whether it is encrypted, and what it can tell about a
     * flush and about its path. Required, so that nobody has to guess from a default. Fixed for the life of the link.
     */
    public val traits: LinkTraits

    /**
     * Close the link. Idempotent. Completes [incoming].
     *
     * A close failure must **not** be reported as a cancellation — see [us.tractat.kuilt.core.Seam.close].
     *
     * Owes the caller no wait: to drain first, call [flush].
     */
    public suspend fun close()

    /**
     * Cut the link now, without waiting for anything still being sent. Idempotent. Ends [incoming], and ends
     * a [send] that is waiting, on whatever coroutine it is: that send throws an ordinary failure.
     *
     * For a peer that has stopped reading, where [close] could wait for ever. `MeshSeam` calls it when a send
     * passes its time limit, while that send is still running. What the peer had not read is lost.
     *
     * It can be [close] itself only where that neither flushes, nor blocks, nor waits for the peer. A decorator
     * calls the [abort] of what it wraps, and never its [close].
     *
     * A failure must **not** be reported as a cancellation, as for [close].
     */
    public suspend fun abort()
}

/**
 * Wait, up to [timeout], until a [Connection.close] of this link can no longer throw away a frame whose
 * [Connection.send] returned before this call. The link-level half of [us.tractat.kuilt.core.Seam.flush], with the
 * same outcomes.
 *
 * [LinkTraits.flush] answers. A link that says [Flush.No] gives [FlushOutcome.Unsupported], and a seam over it
 * passes that up rather than claim a drain. With [Paced] on, the link over it says [Flush.Confirms].
 */
public suspend fun Connection.flush(timeout: Duration): FlushOutcome = when (val flush = traits.flush) {
    is Flush.Confirms -> flush.wait(timeout)
    is Flush.No -> FlushOutcome.Unsupported
}

/** Await the first inbound frame (the identity preamble). */
internal suspend fun Connection.firstFrame(): ByteArray = incoming.first()

/**
 * [PayloadTooLarge] if [payload] is over what this link [sends][LinkTraits.sends], else `null`.
 *
 * The pre-check the fabric seams owe a caller once they publish a budget (#2069), and the reason it
 * is written against the **connection** rather than [us.tractat.kuilt.core.Seam.maxPayloadBytes]:
 * the seam's number is an aggregate that moves (a mesh reports the minimum across a live link set),
 * so checking it would leave a check-then-send window a tightening could slip through, whereas this
 * one is fixed for the life of the link. It is also the only number that knows which link the frame
 * is actually going down — on a mesh the seam-level minimum would refuse a payload the chosen link
 * could carry perfectly well.
 *
 * [reservedBytes] is what the *seam* spends out of the frame before the caller's payload starts.
 * `LinkSeam` spends nothing and passes `0`: the payload budget there *is* the frame ceiling. `MeshSeam`
 * spends `MeshWire.TYPE_BYTES` on the self-describing frame type (#2474) and passes that, so the byte
 * comes out of the caller's budget rather than being added to the wire — and is *named* on a refusal
 * rather than hidden inside an off-by-one. Reservation for layers further up (`RoomChannel`,
 * `SeamRoom`) happens there, against [us.tractat.kuilt.core.Seam.maxPayloadBytes].
 *
 * A link that names no ceiling returns `null` — unknown is not a refusal.
 */
internal fun Connection.oversizeOrNull(payload: ByteArray, reservedBytes: Int = 0): PayloadTooLarge? =
    oversizeOrNull(payload.size, reservedBytes)

/** The same for a payload of [payloadBytes]. */
internal fun Connection.oversizeOrNull(payloadBytes: Int, reservedBytes: Int): PayloadTooLarge? {
    val ceiling = traits.sends.bytesOrNull ?: return null
    val budget = (ceiling - reservedBytes).coerceAtLeast(0)
    return if (payloadBytes > budget) {
        PayloadTooLarge(payloadBytes = payloadBytes, budgetBytes = budget, reservedBytes = reservedBytes)
    } else {
        null
    }
}
