package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamStateGate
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
 *
 * **It sends no greeting, so the link has no features.** Both ends must use it. No end learns from the link who the other is or
 * which kuilt it runs, and a far end that stops reading is not noticed. [greeted] opens a link that has all this.
 *
 * `broadcast` == `sendTo(remoteId)`. Woven at construction; Torn on conn EOF/error
 * or [close]. Concurrent sends are serialized through one queue and one writer, so wire order matches call order.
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
 * state off `Torn`. `broadcast`/`sendTo` read `state.value` first, and a teardown can still come
 * between that and the queue, or while the send waits for room. Then the queue says that the frame is lost, and
 * the caller gets the same [SeamTorn] as from the first check.
 *
 * **What waits for the app.** [policy] says how many frames may, and what becomes of the next one. Their bytes are limited
 * too, to 4 MiB with the default: see [DeliveryPolicy.capacity].
 *
 * **Outbox.** What waits to be sent is limited to [DEFAULT_MESH_MAX_QUEUED_BYTES], as it is for each peer of a mesh (#4834).
 * Each frame counts for 128 bytes more than its own. While the queue is full, `broadcast` and `sendTo` wait, and nothing is
 * dropped. A frame larger than the whole limit goes in once the queue is empty.
 *
 * @param dispatcher The scope for the seam's read/write loops. Production callers pass
 *   `Dispatchers.Default.limitedParallelism(1)`; test callers pass a
 *   `TestCoroutineDispatcher` derived from the test scheduler so that the seam's
 *   read/write loops share the same virtual clock as the test's `withTimeout`.
 * @param policy how much may wait for the app, in frames and in bytes, and what becomes of the next frame.
 *   Defaults to [DeliveryPolicy.Reliable], which makes the far end wait and drops nothing.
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
 *
 * It sends through a [PeerOutbox], as a mesh does for each peer, and a send returns once its frame has room there.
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

    private val _peers = MutableStateFlow(Roster(selfId, setOf(remoteId)))
    override val capability: StateFlow<TransportCapability> = link.asCapability(roles)
    override val peers: StateFlow<Roster> = _peers.asStateFlow()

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

    private val inbox = AppInbox(policy, unreadBytesFor(policy.capacity), AppProgress(scope, signEvery(link.stallBound)))
    override val incoming: Flow<Swatch> = inbox.incoming

    /** Guards [outbox]. */
    private val outboxLock = reentrantLock()

    /** What waits to be sent, for the one coroutine that sends it. It [ends][PeerOutbox.end] when nothing more is sent. */
    private val outbox = PeerOutbox(DEFAULT_MESH_MAX_QUEUED_BYTES)

    // Ends a flush that waits for `conn`: completed by the path that wins the tear, and by the writer's job if the
    // writer ends without one. Whether a flush may say `Drained` is decided by reading
    // `state`, for the reason `flush` gives.
    private val torn = CompletableDeferred<Unit>()

    // What the writer's last send threw, so a flush can say why rather than only that the seam closed.
    private val writeFailure = atomic<Throwable?>(null)

    /** Completed by the first send that fails. What the far end had sent by then is all that is left of the session. */
    private val sendsFailed = CompletableDeferred<Unit>()

    /** How many frames the link has given. More than [delivered] while one waits for room in the inbox. */
    private val seq = atomic(0L)

    /** How many frames have found room in the inbox. */
    private val delivered = atomic(0L)

    // Single-shot latch for `conn.close()`: whichever path flips it closes the conn, and completes
    // `connClosed` so a concurrent `close()` that lost the race can still wait for the close to land.
    private val connCloseClaimed = atomic(false)
    private val connClosed = CompletableDeferred<Unit>()

    init {
        // A cancellation minted by `conn.send` ends the writer with no tear, and nothing else would ever
        // reach a barrier behind it. On the job, so it covers every way the writer can end.
        scope.launch { writeLoop() }.invokeOnCompletion { cause ->
            writeFailure.compareAndSet(expect = null, update = cause)
            torn.complete(Unit)
            withOutbox { end(it) }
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

    /** Returns once [payload] has room in the queue. The writer sends it later. */
    private suspend fun enqueue(payload: ByteArray) {
        val frame = PeerOutbox.Frame(payload)
        withOutbox { offer(frame, it) }
        try {
            frame.queued.await()
        } catch (cancelled: CancellationException) {
            withOutbox { withdrawIfWaiting(frame, it) }
            throw cancelled
        }
        // The queue also ends when the far end has left and its last frames are still to be read. Then a frame is dropped
        // without a word, as `writeLoop` has it. `torn` is for a writer that has died and left the seam open.
        if (withOutbox { frame.lost } && (state.value is SeamState.Torn || torn.isCompleted)) throw SeamTorn(closedMessage)
    }

    /** One step on the [outbox] under its lock. Whom it wakes, it wakes after that. */
    private inline fun <T> withOutbox(step: PeerOutbox.(Wakeups) -> T): T {
        val wakes = Wakeups()
        return outboxLock.withLock { outbox.step(wakes) }.also { wakes.run() }
    }

    /**
     * Pass a barrier through the outbox, then ask [conn]: the writer has handed the frames ahead of the
     * barrier to [Connection.send], and only [conn] knows what a returning send means. So a connection
     * that cannot tell makes this report [FlushOutcome.Unsupported], with the outbox drained.
     *
     * The timer covers both steps. [conn] gets no second bound of its own, and it is cancellable.
     *
     * **Two reads of [state] guard `Drained`.** A connection may drop a frame after its own close and
     * return normally, so a send that returned does not show that its frame went. Every path calls [tearDown] before
     * it closes [conn], and [SeamStateGate.tear] returns to a path only with `Torn` already written, whether that path won
     * or lost. So a frame dropped that way means `Torn` is readable. The writer reads it before it takes the next entry, and ends the queue
     * instead of passing the barrier. This reads it last, for a tear since then. A tear after that closes behind those
     * frames, which is what `Drained` says.
     *
     * A flush can say `Failed` though its frames all went, if the far end leaves just after the barrier was reached.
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
     * `true` once the writer has passed on all that had room in the queue at this call. `false` if the seam tore first, or the far
     * end has left and frames are dropped. A sender that still waits for room is not waited for.
     *
     * A `true` does not mean that those frames went anywhere: see [flush].
     */
    private suspend fun outboxDrained(): Boolean {
        withOutbox { barrier(it) }.await()
        return !withOutbox { isOver }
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

    /**
     * Send what is queued, one frame after the other, until the seam ends or the far end has left. A far end that has left takes no
     * more, though its last frames may still be unread. So from there on what the app sends is dropped: the app that sends may be
     * the one that has to read.
     */
    private suspend fun writeLoop() {
        while (!link.streamEnded.isCompleted && state.value !is SeamState.Torn) {
            val frame = withOutbox { next(it) }
            when {
                frame == null -> outbox.awaitWork()
                sent(frame) -> withOutbox { finish(PeerOutbox.Fate.Sent, it) }
                else -> break
            }
        }
        withOutbox { end(it) }
        awaitTorn()
    }

    /** `false` if [conn] did not take [frame], and then not before the link has ended. */
    private suspend fun sent(frame: PeerOutbox.Frame): Boolean {
        // A frame can be on its way moments before the wire tears. `conn.send` then throws, and uncaught that would escape
        // into this seam's scope. Cancellation is rethrown by runCatchingCancellable, never swallowed.
        val refusal = runCatchingCancellable { conn.send(frame.bytes) }.exceptionOrNull() ?: return true
        writeFailure.value = refusal
        val loss = (refusal as? PacedLinkException)?.loss
        if (loss != null && loss !is LinkLoss.SendFailed) {
            // A stall fails the send in hand before `lost` is heard of. The reason has to be the same.
            tearDown(loss.asCloseReason())
            closeConnOnce(loss)
        } else {
            // The far end may have sent its last and gone. `readLoop` gives that to the app, and then knows whether the
            // stream was cut. Until then what the app sends waits.
            sendsFailed.complete(Unit)
            awaitEndOfLink()
        }
        return false
    }

    private suspend fun readLoop() {
        var reason: CloseReason = CloseReason.RemoteRequested
        var loss: LinkLoss? = null
        try {
            conn.incoming.collect { bytes ->
                if (state.value !is SeamState.Torn) {
                    // deliver suspends under SUSPEND-overflow policy — this is intentional: the
                    // readLoop pauses until the consumer drains, propagating backpressure from the
                    // inbox back to the wire. No lock is held here, so suspension is safe.
                    seq.incrementAndGet()
                    inbox.deliver(remoteId, bytes, onAppGoesOn = link::appGoesOn)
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
        // A large frame may wait while the app takes many small ones, and then nothing goes in.
        fun moves() = delivered.value + inbox.progress.takenSoFar
        var before = moves()
        var still = 0
        while (still < APP_SLICES) {
            if (withTimeoutOrNull(link.stallBound / APP_SLICES) { awaitTorn() } != null) return
            val now = moves()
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
    // the one-time closes below.
    //
    // A path that loses the latch returns from here and closes `conn` straight away, while the winner may
    // not have run another line. That is safe because the latch's return is what `flush` reads: see there.
    private fun tearDown(reason: CloseReason) {
        _peers.value = Roster(selfId)
        if (!stateGate.tear(reason)) return
        torn.complete(Unit)
        withOutbox { end(it) }
        inbox.close()
    }
}

/** The parts in which a seam counts how long the app has taken nothing, or a link has given nothing. */
internal const val APP_SLICES = 10

/** Why a seam ends with its link. */
private fun LinkLoss.asCloseReason(): CloseReason = CloseReason.Error(asThrowable())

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
