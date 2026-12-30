package us.tractat.kuilt.liveness

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.flushFromThisDevice
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.liveness.HeartbeatPartitionDetector")

/**
 * Application-level heartbeat-based implementation of [PartitionDetector].
 *
 * Runs a ping loop on [link], emitting [PartitionEvent]s as the peer transitions through
 * the Healthy → Unresponsive → Lost state machine.
 *
 * **State machine (per peer):**
 * ```
 * Healthy ──(nothing arrives for config.timeout)───────► Unresponsive
 * Healthy ──(onBackpressure called)────────────────────► Unresponsive(Backpressure)
 * Healthy ──(link closes)──────────────────────────────► Unresponsive(TransportClosed)
 * Unresponsive ──(something arrives)───────────────────► Healthy (PeerRecovered emitted)
 * Unresponsive ──(reconnectWindow elapsed)─────────────► Lost    (PeerLost emitted; stops)
 * ```
 *
 * **Heartbeat frame format:**
 * Ping frames carry the prefix `kuilt.heartbeat.ping`; pong frames carry `kuilt.heartbeat.pong`.
 * Both are consumed internally and never forwarded to the application's [Seam.incoming]
 * subscription. Applications must not emit frames with these prefixes.
 *
 * **A send that hangs.** On some fabrics [Seam.sendTo] waits for a peer that has stopped reading. No
 * ping or pong holds up anything here: the peer is still timed out, and its frames are still read.
 * At most one ping and one pong are on their way at a time, so a ping due while the last one is still
 * going out is skipped, and so is the answer to a ping. [stop] cancels both.
 *
 * **A large frame on a slow link** (#3620). Nothing else gets through while it is on its way. Where [Seam.arrivedFrom] can tell, its bytes are
 * a sign of life, and silence does not count while a ping of ours still waits behind a frame of this end. [HeartbeatConfig.timeout]
 * has the limits.
 *
 * Whether a ping waits, this end sees by its own [Seam.sendTo], which on a mesh and on a hub's room returns once the link has taken the
 * frame. A seam over a single link only queues it, as one that a TCP, WebSocket or WebRTC joiner gets does. Such a seam is asked with
 * [Seam.flush]. That is about every peer of the seam, so it is asked only on a seam of two. A mux, a composite and a tiered seam are as
 * good as what is below them.
 *
 * **A seam of more than two whose `sendTo` returns before its link has the frame gets no such excuse,** and a peer there is judged by
 * its silence while a large frame goes out to it. A composite or a tiered seam of more than two over single links is one.
 *
 * **Clock injection:** [clock] is never [kotlin.time.Clock.System] — it is injected by the
 * caller so tests can use a fixed value and [runTest] virtual time controls all delays.
 *
 * @param link The [Seam] to the monitored peer.
 * @param peerId The remote peer's [PeerId].
 * @param config Timing parameters.
 * @param clock Provides the current [Instant]; inject a fixed value in tests.
 */
public class HeartbeatPartitionDetector(
    private val link: Seam,
    private val peerId: PeerId,
    private val config: HeartbeatConfig = HeartbeatConfig(),
    private val clock: () -> Instant,
) : PartitionDetector {
    private val eventChannel = Channel<PartitionEvent>(capacity = Channel.UNLIMITED)
    override val events: Flow<PartitionEvent> = eventChannel.receiveAsFlow()

    // Epoch-ms of the last inbound activity from the peer, or of [start]; `Long.MIN_VALUE` before
    // that. Written by the inbound collector and by [observedPeer], on whatever thread the caller's
    // fabric delivers on, and read by the heartbeat loop and by [lastHeard]'s callers on theirs. An
    // atomic, not a plain `var`: a plain field promises a reader on another thread nothing. A
    // write per inbound frame, and no lock.
    private val lastSeenEpochMs = atomic(Long.MIN_VALUE)

    /**
     * When the monitored peer was last heard from: the instant of the latest inbound frame of any
     * kind, ping, pong or application, or a look that found more of an unfinished one, or of [start] if nothing has arrived since. `null` before
     * [start].
     *
     * A detector already watches every frame from its peer, so this is the cheapest record of last
     * contact there is. A room reads it to tell which of several silent seats was heard from most
     * recently, and the order differs from the order in which their silences were noticed: a closed
     * transport is noticed at once, a quiet one only after [HeartbeatConfig.timeout].
     */
    public val lastHeard: Instant?
        get() = lastSeenEpochMs.value.takeIf { it != Long.MIN_VALUE }?.let(Instant::fromEpochMilliseconds)

    // Count of inbound observations from the peer. This — not [lastSeenEpochMs] — is what
    // [awaitRecoveryOrLoss] tests for evidence of life (#1966), because the question there is
    // "did a frame arrive?", and a *timestamp* answers that only as well as the clock's
    // resolution allows: two frames inside one millisecond, or an injected fixed clock, leave
    // [lastSeenEpochMs] unchanged while frames are demonstrably flowing. Only ever compared for
    // inequality against a snapshot, so a lost concurrent increment cannot make it read backwards.
    private val inboundCount = atomic(0L)

    // How many whole frames have come, or were reported through [observedPeer]. Written by the inbound collector and read by the
    // heartbeat loop. Bytes alone do not count here: only so many of them are a sign of life between two of these.
    private val wholeFrames = atomic(0L)

    // Touched only by the heartbeat loop.
    private val arrivingBytes = ArrivingBytes()

    // Set by onBackpressure; consumed at the next evaluation cycle. Atomic for the reason
    // [inboundCount] above is: onBackpressure is called by the consumer on whatever thread its own
    // fabric callback runs on, while the consumer is the heartbeat loop — a plain `var` gives the
    // loop no guarantee of ever observing the write, and the read-then-clear is a check-then-set
    // with no primitive under it (#2328). `compareAndSet(true, false)` makes "consume the signal"
    // one step, so a second backpressure raised mid-consume is not silently swallowed.
    private val backpressurePending = atomic(false)

    private var heartbeatJob: Job? = null
    private var incomingJob: Job? = null

    // #1618 diagnostics: one-shot latch so the FIRST inbound frame from this peer logs (proving the
    // per-peer link routes frames to this detector at all — i.e. pongs are stamped with the right
    // sender and pass the caller's per-peer filter), while the every-`interval` traffic stays unlogged.
    // Touched only from the single [collectIncoming] coroutine.
    private var everObservedInbound: Boolean = false

    override fun start(scope: CoroutineScope) {
        lastSeenEpochMs.value = clock().toEpochMilliseconds()
        // What came before the start is no sign of life after it.
        arrivingBytes.grew(link.arrivedFrom(peerId), wholeFrames.value, lastSeenEpochMs.value)
        logger.info {
            "heartbeat.start peer=${peerId.value} interval=${config.interval} " +
                "timeout=${config.timeout} window=${config.reconnectWindow}"
        }
        incomingJob = scope.launch { collectIncoming() }
        heartbeatJob = scope.launch { runHeartbeatLoop(timed = scope.coroutineContext.keepingTime().minusKey(Job)) }
    }

    override suspend fun stop() {
        heartbeatJob?.cancelAndJoin()
        incomingJob?.cancelAndJoin()
        closeChannel()
    }

    override fun observedPeer(peerId: PeerId) {
        if (peerId == this.peerId) {
            wholeFrames.incrementAndGet()
            heard()
        }
    }

    private fun heard() {
        lastSeenEpochMs.value = clock().toEpochMilliseconds()
        inboundCount.incrementAndGet()
    }

    /** Takes what has come of a frame that is still on its way as a sign of life (#3620). */
    private fun lookForBytes() {
        if (arrivingBytes.grew(link.arrivedFrom(peerId), wholeFrames.value, clock().toEpochMilliseconds())) heard()
    }

    override fun onBackpressure(peerId: PeerId) {
        if (peerId == this.peerId) {
            backpressurePending.value = true
        }
    }

    // ── Incoming frame collection ─────────────────────────────────────────────

    private suspend fun collectIncoming() = coroutineScope {
        val pongs = OneAtATime(this, pongPayload())
        link.incoming.collect { frame ->
            // Any inbound frame is proof of liveness — [link] is the per-peer view, so
            // every frame it carries is from the monitored peer, as [HeartbeatConfig.timeout]
            // says. Pings additionally get a pong reply so the peer's own
            // detector sees us as live.
            if (!everObservedInbound) {
                everObservedInbound = true
                // #1618 suspect 2: the FIRST frame reached this detector through the per-peer link,
                // so routing is healthy for this peer. If this never logs but heartbeat.start did,
                // no frame from the peer ever passed the caller's sender filter → the NW pong is
                // mis-stamped or not delivered, and the detector will inevitably time out on Timeout.
                logger.debug {
                    "heartbeat.first-inbound peer=${peerId.value} ping=${isPingFrame(frame)} pong=${isPongFrame(frame)}"
                }
            }
            observedPeer(peerId)
            if (isPingFrame(frame)) pongs.send()
        }
        // Flow completed — the link was closed.
        logger.info { "heartbeat.link-closed peer=${peerId.value} → PeerUnresponsive(TransportClosed)" }
        emitIfOpen(PartitionEvent.PeerUnresponsive(peerId, clock(), PartitionEvent.Reason.TransportClosed))
        coroutineContext.cancelChildren()
    }

    // ── Heartbeat loop ────────────────────────────────────────────────────────

    /**
     * @param timed where the loop waits for its next ping, since a late one costs this end its place at the peer (#4978). Only the wait is there. The
     *   loop goes on on its scope's own dispatcher: it calls [link] and [clock], which may be an app's. And a device that is too busy to
     *   take in what its peers send must not judge them in time.
     */
    private suspend fun runHeartbeatLoop(timed: CoroutineContext) = coroutineScope {
        val queue = OwnQueue(this)
        watch(pings = OneAtATime(this, pingPayload(), hadToWait = queue::pingIsThrough), queue, timed)
        // The peer is lost. A ping still on its way to it would keep this scope open.
        coroutineContext.cancelChildren()
    }

    /** Pings and checks, once an interval, until [PartitionEvent.PeerLost]. */
    private suspend fun watch(pings: OneAtATime, queue: OwnQueue, timed: CoroutineContext) {
        val silence = Silence()
        var observedPresent = false
        var pingWasHeldUp = false
        while (true) {
            if (refreshObservedPresent(observedPresent)) observedPresent = true

            // Wait up to one interval, but wake immediately if the target leaves the
            // peer set after having been seen — a definitive transport close.
            withContext(timed) {
                withTimeoutOrNull(config.interval.inWholeMilliseconds) {
                    link.peers.first { observedPresent && peerId !in it }
                }
            }
            if (refreshObservedPresent(observedPresent)) observedPresent = true

            if (observedPresent && peerId !in link.peers.value) {
                if (!handleUnresponsive(PartitionEvent.Reason.TransportClosed, pings, timed)) return
                continue
            }

            if (backpressurePending.compareAndSet(expect = true, update = false)) {
                if (!handleUnresponsive(PartitionEvent.Reason.Backpressure, pings, timed)) return
                continue
            }

            val pinged = pings.send()
            // The last ping got out since the last check, after being held up through it. Its answer
            // may be on its way, so silence is not held against the peer until the next check (#3620).
            val pingJustGotOut = pinged && pingWasHeldUp
            pingWasHeldUp = !pinged
            lookForBytes()
            val canTell = link.arrivedFrom(peerId) != null
            // Also at a look that says nothing itself, since the silence starts again at the one that finds the ping gone.
            val pingWaits = canTell && !queue.hasLetPingGo && (!pinged || queue.isWaiting)
            val silenceMs = silence.at(clock().toEpochMilliseconds(), lastSeenEpochMs.value, pingWaits, canTell)
            if (pingJustGotOut) continue

            // Only once the peer has been silent for longer than an answer takes: a flush asks every link of the seam.
            if (canTell && silenceMs > config.interval.inWholeMilliseconds) queue.watch()
            if (silenceMs >= config.timeout.inWholeMilliseconds) {
                if (!handleUnresponsive(PartitionEvent.Reason.Timeout, pings, timed)) return
            }
        }
    }

    /** True if the peer has now been seen in the roster (idempotent latch helper). */
    private fun refreshObservedPresent(alreadyObserved: Boolean): Boolean =
        !alreadyObserved && peerId in link.peers.value

    /**
     * Emit [PartitionEvent.PeerUnresponsive] for [reason], then poll the recovery window.
     * Returns `true` if the peer recovered (resume the loop), `false` if [PartitionEvent.PeerLost]
     * was emitted (the loop should return).
     */
    private suspend fun handleUnresponsive(
        reason: PartitionEvent.Reason,
        pings: OneAtATime,
        timed: CoroutineContext,
    ): Boolean {
        // #1618: the measured silence at the moment of the Healthy→Unresponsive transition. Logged HERE
        // (at the transition), never every loop, so the reader sees exactly how stale the peer's last
        // inbound frame was when the detector gave up — distinguishing a genuine `timeout`-length silence
        // (pongs stopped) from a `TransportClosed`/`Backpressure` edge that fired with lastSeen still fresh.
        val inboundAtUnresponsive = inboundCount.value
        val silenceMs = clock().toEpochMilliseconds() - lastSeenEpochMs.value
        logger.info {
            "heartbeat.unresponsive peer=${peerId.value} reason=$reason silenceMs=$silenceMs " +
                "timeoutMs=${config.timeout.inWholeMilliseconds} inboundCount=$inboundAtUnresponsive → PeerUnresponsive"
        }
        emitIfOpen(PartitionEvent.PeerUnresponsive(peerId, clock(), reason))
        return awaitRecoveryOrLoss(inboundAtUnresponsive, pings, timed)
    }

    /**
     * Polls until the peer recovers or the reconnect window expires.
     *
     * Recovery requires **evidence**, not merely elapsed time: [inboundAtUnresponsive] is the
     * [inboundCount] captured at the Healthy→Unresponsive transition, and a frame must have arrived
     * *since* then before [PartitionEvent.PeerRecovered] fires. That is the contract
     * [PartitionEvent.PeerRecovered] already documents ("has resumed sending frames") and the one
     * the elapsed-time test alone did not hold (#1966): the edge-triggered reasons
     * [PartitionEvent.Reason.TransportClosed] and [PartitionEvent.Reason.Backpressure] fire with
     * `lastSeen` still fresher than [HeartbeatConfig.timeout], so `silenceMs < timeoutMs` was
     * *already true* at the first poll and announced a recovery that never happened. On real
     * hardware the outer loop then re-observed the same absence and re-fired within microseconds,
     * flapping presence once per [HeartbeatConfig.interval] and re-arming the consumer's reconnect
     * window each cycle.
     *
     * The silence bound is kept as the second conjunct: a frame heard before a dispatch stall
     * longer than [HeartbeatConfig.timeout] — the iOS-backgrounding shape the `suspected_suspension`
     * diagnostics below exist for — is stale evidence, not a recovery.
     *
     * [PartitionEvent.Reason.Timeout] is unaffected: that lane fires *because* of silence, so the
     * only thing that can drop the silence back under the timeout is an inbound frame — which
     * bumps [inboundCount] by construction.
     *
     * Returns `true` if the peer recovered (the outer loop should resume normal monitoring).
     * Returns `false` if [PartitionEvent.PeerLost] was emitted (the outer loop should stop).
     */
    private suspend fun awaitRecoveryOrLoss(
        inboundAtUnresponsive: Long,
        pings: OneAtATime,
        timed: CoroutineContext,
    ): Boolean {
        val windowMs = config.reconnectWindow.inWholeMilliseconds
        val pollMs = config.interval.inWholeMilliseconds
        val timeoutMs = config.timeout.inWholeMilliseconds
        var elapsed = 0L
        // Wall-clock anchor for suspension detection (#1618). The loop credits `elapsed += pollMs`
        // per iteration on the assumption that `delay(pollMs)` costs ~pollMs of real time. If the
        // process/dispatch is suspended (iOS backgrounding), the injected clock jumps by far more
        // than pollMs in one iteration — the loop under-counts `elapsed` while `silenceMs` races
        // ahead, and the window can read un-expired long after the peer is truly gone.
        var prevClockMs = clock().toEpochMilliseconds()

        while (elapsed < windowMs) {
            withContext(timed) { delay(pollMs) }
            elapsed += pollMs
            lookForBytes()

            val nowMs = clock().toEpochMilliseconds()
            val silenceMs = nowMs - lastSeenEpochMs.value
            val inboundNow = inboundCount.value
            val heardSinceUnresponsive = inboundNow > inboundAtUnresponsive
            val clockDeltaMs = nowMs - prevClockMs
            prevClockMs = nowMs
            logger.debug {
                "awaitRecoveryOrLoss.poll peer=${peerId.value} elapsedMs=$elapsed windowMs=$windowMs " +
                    "silenceMs=$silenceMs timeoutMs=$timeoutMs pollMs=$pollMs clockDeltaMs=$clockDeltaMs " +
                    "heardSinceUnresponsive=$heardSinceUnresponsive inboundCount=$inboundNow " +
                    "suspected_suspension=${clockDeltaMs > pollMs * 2}"
            }
            if (heardSinceUnresponsive && silenceMs < timeoutMs) {
                logger.debug {
                    "awaitRecoveryOrLoss.recovered peer=${peerId.value} silenceMs=$silenceMs elapsedMs=$elapsed " +
                        "inboundCount=$inboundNow wasInboundCount=$inboundAtUnresponsive"
                }
                emitIfOpen(PartitionEvent.PeerRecovered(peerId, clock()))
                return true
            }

            pings.send()
        }

        logger.info {
            "awaitRecoveryOrLoss.emit PeerLost peer=${peerId.value} elapsedMs=$elapsed windowMs=$windowMs " +
                "silenceMs=${clock().toEpochMilliseconds() - lastSeenEpochMs.value}"
        }
        emitIfOpen(PartitionEvent.PeerLost(peerId, clock()))
        closeChannel()
        return false
    }

    // ── Channel helpers ───────────────────────────────────────────────────────

    /**
     * Closes [eventChannel]. [Channel.close] is itself atomic and idempotent, so this needs no
     * `stopped` flag beside it — the flag it used to keep was a plain `var` shadow of state the
     * channel already holds correctly, and shadowing it was the defect rather than an optimisation
     * (#2328). Reachable concurrently from [stop] (the caller's thread) and from
     * [awaitRecoveryOrLoss] (the heartbeat loop).
     */
    private fun closeChannel() {
        eventChannel.close()
    }

    /**
     * Offers [event] to [eventChannel], dropping it if the channel has already closed.
     *
     * [Channel.trySend] rather than a `stopped` check around [Channel.send]: that check was a
     * check-then-act on a flag the *other* coroutine could flip in between, and losing that race
     * threw [kotlinx.coroutines.channels.ClosedSendChannelException] out of whichever coroutine was
     * mid-emit — reachable for real, because [collectIncoming]'s link-closed emission runs on
     * `incomingJob` while [awaitRecoveryOrLoss] closes the channel on `heartbeatJob` (#2328). The
     * throw is not observable as a failure either: it kills that loop while the detector still
     * looks healthy.
     *
     * Dropping is the behaviour the old flag was reaching for, and [Channel.UNLIMITED] means a drop
     * can only ever mean "closed", never "full".
     */
    private fun emitIfOpen(event: PartitionEvent) {
        eventChannel.trySend(event)
    }

    // ── Ping / pong frame encoding ────────────────────────────────────────────

    /**
     * Sends [payload] to the peer without making the caller wait, one send at a time (#4477).
     *
     * A failure is swallowed: the timeout fires regardless, and a send failure typically means the
     * link is already closed. A cancellation that [link] throws of its own accord ends this one send
     * and nothing else, because the send is a coroutine of its own.
     *
     * Used by one coroutine, the one whose [scope] it is given.
     *
     * @param hadToWait called when a send is through that did not return at once.
     */
    private inner class OneAtATime(
        private val scope: CoroutineScope,
        private val payload: ByteArray,
        private val hadToWait: () -> Unit = {},
    ) {
        private var sending: Job? = null

        /** False, and nothing sent, if the last one is still on its way. */
        fun send(): Boolean {
            if (sending?.isActive == true) return false
            // Undispatched, so a fabric that takes the frame at once has it before this returns.
            val waited = atomic(false)
            sending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                runCatchingCancellable { link.sendTo(peerId, payload) }
                if (waited.value) hadToWait()
            }
            waited.value = true
            return true
        }
    }

    /**
     * The first wait of a ping in this end's own queue since the last sign of life (#3620). Later pings that wait change nothing, and a
     * sign of life begins anew.
     *
     * A send that returns says little on a seam over one link: it returns once the queue has room, and up to 4 MiB can still be ahead of the
     * ping there. So **a ping has gone once a flush that was begun right behind its send has ended.**
     *
     * **Only a seam of two is flushed.** A flush waits for every link of the seam, so on a larger one it may be another peer's queue that
     * is full. There a ping has gone when its send returns, since a mesh and a hub return once the link has taken the frame. On a mesh of
     * two the flush also waits for what is queued behind the ping, so a peer that has died is kept longer there: by 4 MiB at most, or by one
     * frame that is larger.
     *
     * @param scope where the flushes run.
     */
    private inner class OwnQueue(private val scope: CoroutineScope) {
        /** @param signs [inboundCount] when it began. @param flush `null` if there is nothing to wait for. */
        private inner class Wait(private val signs: Long, private val flush: Job?) {
            val isLatest: Boolean get() = signs == inboundCount.value
            val isOver: Boolean get() = flush?.isActive != true

            fun cancel() = flush?.cancel()
        }

        // Set by a ping's own coroutine and by the heartbeat loop.
        private val latest = atomic<Wait?>(null)

        private val wait: Wait? get() = latest.value?.takeIf { it.isLatest }

        /** A ping, or what is ahead of it, is still on this device. */
        val isWaiting: Boolean get() = wait?.isOver == false

        /** A ping that waited has gone, and nothing has been heard since. */
        val hasLetPingGo: Boolean get() = wait?.isOver == true

        private val canAsk: Boolean get() = link.peers.value.size <= 2 && link.arrivedFrom(peerId) != null

        /**
         * The send of a ping has returned, and not at once. The ping's own coroutine calls this, and not the next look, or up to an interval
         * of later frames would be ahead of the flush.
         */
        fun pingIsThrough() {
            if (wait == null) begin(inboundCount.value, if (canAsk) flushing() else null)
        }

        /** The ping had room at once, and may still wait there. A flush that ends at once says that it did not. */
        fun watch() {
            if (wait != null || !canAsk) return
            val signs = inboundCount.value
            flushing().let { if (it.isActive) begin(signs, it) }
        }

        private fun begin(signs: Long, flush: Job?) {
            latest.getAndSet(Wait(signs, flush))?.cancel()
        }

        private fun flushing(): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { link.flushFromThisDevice(Duration.INFINITE) }
        }
    }

    public companion object {
        /** Reserved prefix for kuilt heartbeat ping frames. Applications must not use this namespace. */
        public const val PING_PREFIX: String = "kuilt.heartbeat.ping"

        /** Reserved prefix for kuilt heartbeat pong frames. Applications must not use this namespace. */
        public const val PONG_PREFIX: String = "kuilt.heartbeat.pong"

        internal fun pingPayload(): ByteArray = PING_PREFIX.encodeToByteArray()

        internal fun pongPayload(): ByteArray = PONG_PREFIX.encodeToByteArray()

        // The prefixes compared as bytes, never by decoding the frame (#3617). Every inbound frame
        // passes through here, and decoding an 8.5 MB replicated state to a `String` just to read
        // its first 20 characters allocated 16 MB per frame. The byte compare is the same test, not
        // an approximation: both prefixes are ASCII, an ASCII byte decodes to exactly its own char,
        // and a malformed sequence decodes to U+FFFD, never to an ASCII char.
        private val PING_PREFIX_BYTES: ByteArray = PING_PREFIX.encodeToByteArray()
        private val PONG_PREFIX_BYTES: ByteArray = PONG_PREFIX.encodeToByteArray()

        internal fun isPingFrame(frame: Swatch): Boolean = frame.startsWith(PING_PREFIX_BYTES)

        internal fun isPongFrame(frame: Swatch): Boolean = frame.startsWith(PONG_PREFIX_BYTES)

        private fun Swatch.startsWith(prefix: ByteArray): Boolean =
            payloadSize >= prefix.size && prefix.indices.all { byteAt(it) == prefix[it] }

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

        /**
         * Returns true if [bytes] is a heartbeat frame (ping or pong).
         *
         * Used by [us.tractat.kuilt.session.SeamRoom] to filter heartbeat frames
         * from the application layer — they are consumed by the per-peer detectors
         * and must not be forwarded to [us.tractat.kuilt.session.Room.incoming].
         */
        public fun isHeartbeatFrame(bytes: ByteArray): Boolean =
            bytes.startsWith(PING_PREFIX_BYTES) || bytes.startsWith(PONG_PREFIX_BYTES)
    }
}
