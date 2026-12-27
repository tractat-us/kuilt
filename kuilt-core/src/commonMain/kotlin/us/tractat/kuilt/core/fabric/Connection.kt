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
     * **Suspend rather than block the thread.** `MeshSeam` starts every link's send from the caller's
     * thread, so one that blocks there holds up the links after it.
     *
     * Not for concurrent use: `MeshSeam` and `LinkSeam` send one frame at a time on a link.
     */
    public suspend fun send(frame: ByteArray)

    /** Whole messages received from the peer, in order. Single-collection. */
    public val incoming: Flow<ByteArray>

    /**
     * The largest frame [send] accepts, or `null` when this link cannot name a ceiling.
     *
     * This is where a frame limit *enters* kuilt: a length-prefixed transport knows its own bound
     * (`:kuilt-stream`'s `framed()` takes `maxFrameSize` and throws `FrameTooLargeException` past
     * it), and publishing it here is what lets the seam above surface it as
     * [us.tractat.kuilt.core.Seam.maxPayloadBytes] and the layers above that reserve room for their
     * own headers (#2047). `null` means unknown, never "unbounded" — see
     * [us.tractat.kuilt.core.Seam.maxPayloadBytes] for what a caller may infer.
     *
     * A [Connection] decorator that adds no bytes to a frame delegates this unchanged; one that
     * adds bytes subtracts them, floored at zero.
     *
     * **Fixed for the life of the link.** Unlike [us.tractat.kuilt.core.Seam.maxPayloadBytes] — which
     * a mesh derives from a link set that grows and shrinks, so it moves — this number is a property
     * of one transport and must not change once the link exists. That is what makes it the sound
     * thing to pre-check a payload against: a seam reading it immediately before [send] cannot be
     * overtaken by a tightening it did not see (#2069). A transport whose real ceiling is negotiated
     * publishes the settled value, or `null` until it settles.
     */
    public val maxFrameBytes: Int? get() = null

    /**
     * The largest frame this end agrees to take in, or `null` when nothing here says.
     *
     * Not the same as [maxFrameBytes], which is what this end may send. A host can bound what it reads without the
     * far end knowing, as Ktor's `maxFrameSize` does. A mesh sends a frame in pieces and joins them again, so the
     * transport sees only the pieces, and the mesh is what has to keep this bound. A larger frame ends the link.
     *
     * A decorator forwards it.
     */
    public val maxReceivedFrameBytes: Int? get() = null

    /**
     * Wait, up to [timeout], until a [close] of this link goes out behind every frame whose [send] returned
     * before this call, so it cannot be what throws one away on this device.
     *
     * The link-level half of [us.tractat.kuilt.core.Seam.flush], with the same outcomes. **The default
     * is [FlushOutcome.Unsupported]:** this interface cannot know what a returning [send] means on a
     * transport nobody described to it. It may mean written, or queued in a library that a [close]
     * then discards, and a seam over this link passes the answer up rather than claim a drain.
     *
     * What to return:
     * - [send] does not return until the frame is handed over (a `flush` of the sink, an awaited send
     *   completion): report [FlushOutcome.Drained], or [FlushOutcome.Failed] once the link has closed.
     * - [send] returns with the frame still queued in the transport: ask the transport to wait, under
     *   [us.tractat.kuilt.core.flushWithin].
     * - The transport can drop a queued frame without saying so, as an OkHttp WebSocket session does:
     *   keep [FlushOutcome.Unsupported], however orderly its close looks.
     *
     * **This may run while another coroutine is inside [send]**, because the seam's writer moves on to
     * the next frame once it passes the barrier. A sink or stream that is not thread-safe must not be
     * touched from here.
     *
     * A pending flush must end when the link closes; [close] is how a caller gets out of a stall. The
     * only `CancellationException` allowed out is the caller's own — see
     * [us.tractat.kuilt.core.Seam.close]. [us.tractat.kuilt.core.flushWithin] handles both that and
     * the timeout.
     */
    public suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported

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
     * **The default is [close].** Override it when [close] flushes, blocks, or waits for the peer. A decorator
     * has to forward it: with a hand-written one that does not, this falls back to [close] without a word.
     *
     * A failure must **not** be reported as a cancellation, as for [close].
     */
    public suspend fun abort() {
        close()
    }
}

/** Await the first inbound frame (the identity preamble). */
internal suspend fun Connection.firstFrame(): ByteArray = incoming.first()

/**
 * [PayloadTooLarge] if [payload] will not fit this link's [maxFrameBytes], else `null`.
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
internal fun Connection.oversizeOrNull(payload: ByteArray, reservedBytes: Int = 0): PayloadTooLarge? {
    val ceiling = maxFrameBytes ?: return null
    val budget = (ceiling - reservedBytes).coerceAtLeast(0)
    return if (payload.size > budget) {
        PayloadTooLarge(payloadBytes = payload.size, budgetBytes = budget, reservedBytes = reservedBytes)
    } else {
        null
    }
}
