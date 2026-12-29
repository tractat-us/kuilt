package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamStateGate
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.flushWithin
import us.tractat.kuilt.core.internal.MappedStateFlow
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import us.tractat.kuilt.core.SeamTorn

/**
 * A byte-transparent 2-peer [Seam] over a [Connection] whose two identities are known.
 * `broadcast` == `sendTo(remoteId)`. Woven at construction; Torn on conn EOF/error
 * or [close]. Concurrent sends are serialized through an internal channel + single
 * writer so wire order matches call order.
 *
 * **The seam closes [conn] itself when the link ends (#2898)** — it does not wait for the
 * application to call [Seam.close]. A clean end of [Connection.incoming] tears the seam with
 * [CloseReason.RemoteRequested]; an `incoming` that throws (a stream cut mid-frame, an oversize
 * length prefix) tears it with [CloseReason.Error] carrying that exception, so a consumer can tell
 * the two apart. Either way [conn] is closed at once, without flushing frames still queued for the
 * writer: the peer has gone or been refused, so nothing more is sent. The close happens exactly
 * once across every path, and a [close] that arrives while another path's close is in flight waits for that one
 * rather than closing again.
 *
 * **A failed send ends the sending and not the reading (#3111).** The far end may have sent its last and closed,
 * and those frames are still the app's to read. So the seam ends where [Connection.incoming] does, and not before.
 * Until then nothing more is sent, and what the app sends waits. If the link has nothing more for a second and does not
 * end, or has not ended 10 s later, the seam ends with [CloseReason.Error].
 *
 * **To send and then close, call [Seam.flush] in between.** A close does not drain: a frame still
 * queued for the writer when it runs is lost.
 *
 * **Thread-safety.** This type is correct under a *multi-threaded* dispatcher — the
 * injected [dispatcher] is only the scope for the read/write loops (scheduling); it is
 * **not** a mutual-exclusion mechanism. Teardown is latched by a [SeamStateGate]: `close`
 * and `readLoop`'s `finally` both call `tear()`, which is single-shot, so teardown runs
 * exactly once regardless of which thread arrives first and no late write can move the
 * state off `Torn`. `readLoop`/`broadcast`/`sendTo` read `state.value`; because the
 * suspending `outbox.send()` is an inherent check-then-send TOCTOU against a concurrent
 * teardown that closes the channel, they convert a `ClosedSendChannelException` into the same
 * clean [SeamTorn] the pre-check produces — a closed seam never
 * leaks a raw channel exception.
 *
 * **Inbox backpressure.** Inbound frames are delivered through a [Spool] whose capacity
 * and overflow behaviour are governed by [policy] (default [DeliveryPolicy.Reliable],
 * capacity [DeliveryPolicy.DEFAULT_CAPACITY], overflow [us.tractat.kuilt.core.Overflow.SUSPEND]).
 * The old [Channel.UNLIMITED] inbox is gone: unbounded inbound queues are structurally
 * unrepresentable per the fabric-backpressure epic.
 *
 * **Outbox.** The outbound queue is a bounded [Channel] (capacity [DeliveryPolicy.DEFAULT_CAPACITY],
 * overflow [BufferOverflow.SUSPEND]). SUSPEND is the right strategy for an outbound queue:
 * `broadcast`/`sendTo` callers are backpressured when the wire cannot keep up, preserving FIFO
 * order without dropping frames. The outbox is distinct from the inbox policy because it is a
 * wire-output buffer, not an inbound delivery buffer; a per-call override of outbound capacity
 * is not useful at this primitive's level.
 *
 * @param dispatcher The scope for the seam's read/write loops. Production callers pass
 *   `Dispatchers.Default.limitedParallelism(1)`; test callers pass a
 *   `TestCoroutineDispatcher` derived from the test scheduler so that the seam's
 *   read/write loops share the same virtual clock as the test's `withTimeout`.
 * @param policy Governs the inbox [Spool]'s capacity and overflow behaviour.
 *   Defaults to [DeliveryPolicy.Reliable] (bounded, backpressured, lossless).
 */
public fun identified(
    conn: Connection,
    selfId: PeerId,
    remoteId: PeerId,
    dispatcher: CoroutineContext,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
): Seam = LinkSeam(FormedLink.ungreeted(conn, remoteId), selfId, dispatcher, policy)

/**
 * What [identified] and [greeted] both weave: a session of two over a [FormedLink].
 *
 * A link that a feature finds lost ends the seam at once ([FormedLink.lost]). The read loop would not notice while the
 * app is not collecting. A far end that has stopped or broken the rules tears it with [CloseReason.Error]. A piece that
 * the transport refused is a failed send, as [identified] has it, and no lost link.
 *
 * A far end that leaves ends the seam once every frame that came before is in the inbox, where the app can still read it.
 * With more of them than the inbox holds, that waits for the app, and an app that has stopped reading would never get
 * there. So the seam ends as well when the app takes nothing for [FormedLink.stallBound] after that, with
 * [CloseReason.Error], since frames are lost.
 */
internal class LinkSeam(
    private val link: FormedLink,
    override val selfId: PeerId,
    dispatcher: CoroutineContext,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    roles: Set<TransportRole> = emptySet(),
) : Seam {
    private val conn: Connection = link.connection
    private val remoteId: PeerId = link.remoteId
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _peers = MutableStateFlow(setOf(selfId, remoteId))
    override val capability: StateFlow<TransportCapability> = link.asCapability(roles)
    override val peers: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    private val stateGate = SeamStateGate(SeamState.Woven)
    override val state: StateFlow<SeamState> = stateGate.state

    /**
     * The conn's own frame ceiling, unchanged: this seam writes the caller's `payload` to
     * [Connection.send] byte for byte — there is no per-frame header on this hop — so the payload
     * budget and the frame budget are the same number (#2047).
     *
     * **Enforced, not merely published** (#2069): [sendTo] refuses an over-budget payload with
     * [us.tractat.kuilt.core.PayloadTooLarge] and [broadcast] drops it, both before the frame can
     * reach [Connection.send]. See the note above the two methods for what used to happen instead.
     */
    override val maxPayloadBytes: Int? get() = conn.traits.sends.bytesOrNull

    override fun arrivedFrom(peer: PeerId): Long? = if (peer == remoteId && peer in _peers.value) link.arrived else null

    private val inbox = Spool<Swatch>(policy)
    override val incoming: Flow<Swatch> = inbox.incoming

    // Single-writer outbound queue: concurrent broadcast/sendTo enqueue here;
    // one coroutine drains in FIFO order to conn.send. Bounded with SUSPEND overflow so
    // callers are backpressured rather than producing unbounded frame accumulation.
    private val outbox = Channel<Outbound>(
        capacity = DeliveryPolicy.DEFAULT_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )

    /**
     * What the writer drains: a frame, or a [flush]'s marker.
     *
     * A marker in the queue itself rather than counters beside it, because the queue's order is what
     * "accepted before the flush" means. The channel send and a counter's increment are two steps, so
     * with counters a later frame could be counted while an earlier one is still queued, and the flush
     * would return with that earlier frame on the device.
     */
    private sealed interface Outbound {
        class Frame(val bytes: ByteArray) : Outbound
        class Barrier(val reached: CompletableDeferred<Boolean>) : Outbound
    }

    // Wakes a waiting flush: completed by the path that wins the tear, and by the writer's job if the
    // writer ends without one. Only a wake-up. Whether a flush may say `Drained` is decided by reading
    // `state`, for the reason `flush` gives.
    private val torn = CompletableDeferred<Unit>()

    // What the writer's last send threw, so a flush can say why rather than only that the seam closed.
    private val writeFailure = atomic<Throwable?>(null)

    /** Completed by the first send that fails. What the far end had sent by then is all that is left of the session. */
    private val sendsFailed = CompletableDeferred<Unit>()

    /** How many frames the link has given. More than [delivered] while one waits for room in the inbox. */
    private val seq = atomic(0L)

    /** How many frames have found room in the inbox. It stands still while the app takes nothing. */
    private val delivered = atomic(0L)

    // Single-shot latch for `conn.close()`: whichever path flips it closes the conn, and completes
    // `connClosed` so a concurrent `close()` that lost the race can still wait for the close to land.
    private val connCloseClaimed = atomic(false)
    private val connClosed = CompletableDeferred<Unit>()

    init {
        // A cancellation minted by `conn.send` ends the writer with no tear, and nothing else would ever
        // reach a marker behind it. On the job, so it covers every way the writer can end.
        scope.launch { writeLoop() }.invokeOnCompletion { cause ->
            writeFailure.compareAndSet(expect = null, update = cause)
            torn.complete(Unit)
        }
        scope.launch { readLoop() }
        if (link.canTellLoss) scope.launch { endWhenLost() }
        scope.launch { endWhenTheRestStopsComing() }
    }

    private val closedMessage get() = "Seam for $selfId is closed"

    // Both sends pre-check against the conn's own ceiling (#2069). Enqueuing an over-budget frame
    // instead is destructive out of all proportion to the mistake: this call returns SUCCESS, and
    // the frame then fails in `writeLoop`, which cannot tell an oversize frame from a dead wire and
    // tears the whole seam down — a whole session lost, asynchronously, to one bad payload the
    // caller was told had been accepted. The wire is fine; `framed().send` checks before writing.

    override suspend fun broadcast(payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
        // Best-effort by contract: an over-budget payload is dropped, not reported. Its most common
        // caller is a timer-driven replication loop a throw would kill.
        if (conn.oversizeOrNull(payload) != null) return
        enqueue(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
        // A 2-peer link's roster is { selfId, remoteId } and its wire has exactly one addressee, so
        // without this the frame went to the REMOTE — a misdelivery, reported as success (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        if (peer !in _peers.value) throw PeerNotConnected(peer)
        conn.oversizeOrNull(payload)?.let { throw it }
        enqueue(payload)
    }

    // Outside any guard, since it suspends. So a teardown can close the channel between the pre-check and the send, or
    // while the send waits for room. Either way the caller gets the same closed-seam error as from the pre-check. The
    // second needs `torn`: `Channel.close` wakes no waiting sender (#3101).
    private suspend fun enqueue(payload: ByteArray) {
        val queued = try {
            select {
                outbox.onSend(Outbound.Frame(payload)) { true }
                torn.onAwait { false }
            }
        } catch (_: ClosedSendChannelException) {
            false
        }
        if (!queued) throw SeamTorn(closedMessage)
    }

    /**
     * Pass a marker through the outbox, then ask [conn]: the writer has handed the frames ahead of the
     * marker to [Connection.send], and only [conn] knows what a returning send means. So a connection
     * that cannot tell makes this report [FlushOutcome.Unsupported], with the outbox drained.
     *
     * The timer covers both steps. [conn] gets no second bound of its own, and it is cancellable.
     *
     * **`Drained` is decided by reading [state] last, and by nothing else.** A connection may drop a
     * frame after its own close and return normally, so the writer can walk past a close and reach a
     * marker with the frames ahead of it gone. Every path calls [tearDown] before it closes [conn], and
     * [SeamStateGate.tear] returns to a path only with `Torn` already written, whether that path won or
     * lost. So a frame dropped that way means `Torn` is readable here, and a seam still not torn at this
     * read has dropped nothing the marker passed. A tear after the read closes behind those frames, which
     * is what `Drained` says.
     *
     * [torn] cannot carry this. A `CompletableDeferred` with two or more waiters goes through an
     * intermediate state, and a second `complete` returns `false` while the first is still inside it, with
     * `isCompleted` still `false` (the coroutines library's `tryMakeCompletingSlowPath`, version 1.11.0).
     * Measured on the deferred alone: 304 of 2,000,000 races with three handlers, 0 of 2,000,000 with one.
     * A path that lost that race would close [conn] while a flush saw [torn] open, and report `Drained` for
     * frames it had just dropped.
     */
    override suspend fun flush(timeout: Duration): FlushOutcome = flushWithin(timeout) {
        val answer = if (outboxDrained()) connectionFlushUnlessTorn() else ended()
        if (answer == FlushOutcome.Drained && state.value is SeamState.Torn) ended() else answer
    }

    private fun ended() = FlushOutcome.Failed(writeFailure.value ?: SeamTorn(closedMessage))

    /**
     * [conn]'s answer, or [ended] once the seam tears. A close from elsewhere ends a pending flush at
     * this stage too, whether or not [conn] keeps its own obligation to end one.
     */
    private suspend fun connectionFlushUnlessTorn(): FlushOutcome = coroutineScope {
        val answer = async { conn.flush(Duration.INFINITE) }
        select<FlushOutcome> {
            torn.onAwait { ended() }
            answer.onAwait { it }
        }.also { answer.cancel() }
    }

    /**
     * `true` once the writer reached a marker queued now; `false` if the seam tore first, or if the writer had begun
     * to drop frames because the far end has left. A `true` does
     * not mean the frames ahead of the marker went anywhere: see [flush].
     *
     * **Both selects watch [torn], so that a tear ends the wait.** The first cannot wait on the channel
     * alone. `Channel.close` wakes no suspended sender, so a marker parked behind a full outbox would stay
     * parked on a torn seam, with the writer that would have made room already gone. [enqueue] watches it for
     * the same reason. The second covers a writer stuck in [Connection.send] that a close has not yet unstuck.
     */
    private suspend fun outboxDrained(): Boolean {
        val reached = CompletableDeferred<Boolean>()
        val queued = try {
            select {
                torn.onAwait { false }
                outbox.onSend(Outbound.Barrier(reached)) { true }
            }
        } catch (_: ClosedSendChannelException) {
            false
        }
        return queued && select {
            torn.onAwait { false }
            reached.onAwait { it }
        }
    }

    override suspend fun close(reason: CloseReason) {
        tearDown(reason)
        // A local close does not drain the outbox: closing the conn now is also what unsticks a writer
        // suspended in `conn.send` on a peer that has stopped reading. A caller that wants the frames
        // gone first calls `flush`. If the link already closed itself, wait for that close rather than
        // closing twice.
        if (!connCloseClaimed.compareAndSet(expect = false, update = true)) return connClosed.await()
        closeConn()?.let { throw it }
    }

    /**
     * Close [conn] for a path the remote or the wire ended, once. Best effort: there is no caller to
     * report a failure to, so it is absorbed. Shielded, so it runs even when the path ending is a
     * cancellation; inside the shield every cancellation is one `conn.close()` minted, so the catch in
     * [closeConn] is plain (#1803/#1824).
     *
     * With a [loss] that needs it, such as a far end that stopped, it cuts instead. A polite close could wait for that
     * far end, on the very thread that [PacedConnection] needs for its own cut.
     */
    private suspend fun closeConnOnce(loss: LinkLoss? = null) {
        val cut = loss?.needsCut == true
        if (connCloseClaimed.compareAndSet(expect = false, update = true)) closeConn(cut)
    }

    /** End [conn] under [NonCancellable]; returns the failure, if any, and always settles [connClosed]. */
    private suspend fun closeConn(cut: Boolean = false): Throwable? = withContext(NonCancellable) {
        try {
            if (cut) conn.abort() else conn.close()
            null
        } catch (failure: Throwable) {
            failure
        } finally {
            connClosed.complete(Unit)
        }
    }

    private suspend fun writeLoop() {
        var over = false
        for (item in outbox) {
            // The far end's frames may still be unread, and it takes no more of ours.
            over = over || link.streamEnded.isCompleted
            when (item) {
                is Outbound.Barrier -> item.reached.complete(!over)
                is Outbound.Frame -> if (!over) {
                    // A frame can be enqueued moments before the wire tears (a broadcast racing a remote
                    // drop). `conn.send` then throws (e.g. "Sink is closed"); left uncaught it escapes into
                    // this seam's scope and leaks across into a later coroutine. Cancellation is rethrown by
                    // runCatchingCancellable, never swallowed.
                    val refusal = runCatchingCancellable { conn.send(item.bytes) }.exceptionOrNull() ?: continue
                    writeFailure.value = refusal
                    val loss = (refusal as? PacedLinkException)?.loss
                    if (loss != null && loss !is LinkLoss.SendFailed) {
                        // A stall fails the send in hand before `lost` is heard of. The reason has to be the same.
                        tearDown(loss.asCloseReason())
                        closeConnOnce(loss)
                        return
                    }
                    // The far end may have sent its last and gone. `readLoop` gives that to the app, and then knows
                    // whether the stream was cut. What the app sends waits only until the link has ended: from there
                    // on it is dropped, since the app that sends may be the one that has to read.
                    sendsFailed.complete(Unit)
                    awaitEndOfLink()
                    over = true
                }
            }
        }
    }

    private suspend fun readLoop() {
        var reason: CloseReason = CloseReason.RemoteRequested
        var loss: LinkLoss? = null
        try {
            conn.incoming.collect { bytes ->
                if (state.value !is SeamState.Torn) {
                    // deliver suspends under SUSPEND-overflow policy — this is intentional: the
                    // readLoop pauses until the consumer drains, propagating backpressure from the
                    // inbox spool back to the wire. No lock is held here, so suspension is safe.
                    inbox.deliver(Swatch(payload = bytes, sender = remoteId, sequence = seq.incrementAndGet()))
                    delivered.incrementAndGet()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The read failed rather than ended: a cut or refused stream, not a clean close (#2898).
            reason = CloseReason.Error(e)
            loss = (e as? PacedLinkException)?.loss
        } finally {
            tearDown(reason)
            // The remote is gone or refused, so this side closes now and sends nothing more
            // (`docs/tcp-wire.md` §§ 5–6). No flush first: a writer stuck in `conn.send` on a peer
            // that has stopped reading would never finish one, and the socket would stay open (#2898).
            // Closing unsticks it instead — its send fails and its own teardown is a no-op. Shielded so
            // the close still lands if this loop is cancelled.
            withContext(NonCancellable) { closeConnOnce(loss) }
        }
    }

    private suspend fun endWhenLost() {
        val loss = merge(
            flow<LinkLoss?> { torn.await(); emit(null) },
            flow<LinkLoss?> { emit(link.awaitLost()) },
        ).first() ?: return
        // The writer has it as well, and what the far end sent can still be read.
        if (loss is LinkLoss.SendFailed) return
        tearDown(loss.asCloseReason())
        closeConnOnce(loss)
    }

    /**
     * The far end has left, or this end can send no more. The read loop ends the seam behind the last frame, and this
     * ends it where that cannot: the app takes none, or the link does not say that it has ended.
     *
     * Counted in slices, so that a device that slept through the whole time does not wake up to a seam that ends before
     * its app can run.
     */
    private suspend fun endWhenTheRestStopsComing() {
        val closedFirst = merge(
            flow { awaitTorn(); emit(true) },
            flow { link.streamEnded.join(); emit(false) },
            flow { sendsFailed.await(); emit(false) },
        ).first()
        if (closedFirst) return
        if (!linkEndsAfterAFailedSend()) return endWithout("took no more of what this end sent, and its link did not end")
        var before = delivered.value
        var still = 0
        while (still < APP_SLICES) {
            if (withTimeoutOrNull(link.stallBound / APP_SLICES) { awaitTorn() } != null) return
            val now = delivered.value
            still = if (now == before) still + 1 else 0
            before = now
        }
        endWithout("has left, and the app took none of its last frames for ${link.stallBound}")
    }

    /**
     * Wait for the end of a link that took a send no more. Not for long: a far end that is still there hears nothing from
     * this one. So `false` once it has had nothing to give for a slice, or after one stall bound.
     */
    private suspend fun linkEndsAfterAFailedSend(): Boolean {
        repeat(APP_SLICES) {
            val before = seq.value
            if (withTimeoutOrNull(link.stallBound / APP_SLICES) { awaitEndOfLink() } != null) return true
            if (seq.value == before && delivered.value == before) return false
        }
        return false
    }

    /** End the seam though frames of the far end's may be lost, and say [why]. */
    @OptIn(CoreInternalApi::class)
    private suspend fun endWithout(why: String) {
        tearDown(CloseReason.Error(IllegalStateException("${remoteId.forLog()} $why", writeFailure.value)))
        closeConnOnce()
    }

    /** Until the far end's stream has been read to its end, or the seam has ended without that. */
    private suspend fun awaitEndOfLink() {
        merge(flow { emit(link.streamEnded.join()) }, flow { awaitTorn(); emit(Unit) }).first()
    }

    private suspend fun awaitTorn(): SeamState = state.first { it is SeamState.Torn }

    // Collapse the roster BEFORE publishing Torn (peers-before-state: a consumer observing Torn must
    // already see the collapsed roster). The `_peers.update` is idempotent (always setOf(selfId)), so
    // running it on a losing caller is harmless; `stateGate.tear` is the single-shot latch that gates
    // the one-time channel closes.
    //
    // A path that loses the latch returns from here and closes `conn` straight away, while the winner may
    // not have run another line. That is safe because the latch's return is what `flush` reads: see there.
    private fun tearDown(reason: CloseReason) {
        _peers.update { setOf(selfId) }
        if (!stateGate.tear(reason)) return
        torn.complete(Unit)
        outbox.close()
        inbox.close()
    }
}

/** The parts in which a seam counts how long the app has taken nothing, or a link has given nothing. */
internal const val APP_SLICES = 10

/** Why a seam ends with its link. */
private fun LinkLoss.asCloseReason(): CloseReason = when (this) {
    is LinkLoss.Transport -> CloseReason.Error(cause)
    LinkLoss.Stalled, LinkLoss.PathOut, is LinkLoss.BrokenRules, is LinkLoss.SendFailed -> CloseReason.Error(PacedLinkException("the link is lost: $this", loss = this))
}

/** What a seam of two has of each feature over this link. */
private fun FormedLink.features(): LinkFeatures = LinkFeatures.of { feature ->
    when (feature) {
        is AcrossLinks -> FeatureSupport.None("a session of two has one link")
        is OnOneLink -> when (feature) {
            in connection.traits.native -> FeatureSupport.Native
            in offered -> FeatureSupport.Shared
            else -> FeatureSupport.None("this end did not offer it when the link opened")
        }
    }
}

/** What a seam over this one link says: the link's own claims, and its path where it watches one. */
private fun FormedLink.asCapability(roles: Set<TransportRole>): StateFlow<TransportCapability> {
    val traits = connection.traits
    val features = features()
    fun with(availability: FabricAvailability) = TransportCapability(
        roles = roles,
        availability = availability,
        encrypted = traits.encrypted,
        confirmsFlush = traits.flush.claim,
        watchesPath = traits.path.claim,
        reach = Reach.DIRECT,
        features = features,
    )
    return when (val path = traits.path) {
        is Path.No -> MutableStateFlow(with(FabricAvailability.Unknown("no live path observer on this fabric"))).asStateFlow()
        is Path.Watched -> MappedStateFlow(path.availability, ::with)
    }
}
