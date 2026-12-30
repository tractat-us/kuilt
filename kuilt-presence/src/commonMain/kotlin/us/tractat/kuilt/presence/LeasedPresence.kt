package us.tractat.kuilt.presence

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.gossip.FullFanout
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.gossip.TopologyPolicy
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PresenceStatement
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger("us.tractat.kuilt.presence.LeasedPresence")

/**
 * Who is here right now, on a board such as `chess/lobby`: the list of people around you, kept
 * current while some of them walk away.
 *
 * Each device signs "I am here, good for 15 seconds" and says it again every 5. Devices pass each
 * other's word on, so a row reaches a phone with no link to its author. Each reader starts a timer when
 * a heartbeat first arrives, and drops the row when the timer runs out. Between honest devices a row
 * therefore goes one lease after its author's last heartbeat, plus the time that heartbeat took to come.
 *
 * **Presence is a hint, never a gate: admit nobody because of a row.** A row shows that its author
 * signed it, and not when. Someone who recorded a device's heartbeats can play them to a newcomer,
 * who then shows that device for up to one lease for each. A device that was already here is not
 * fooled, because it counts each heartbeat once.
 *
 * **A newcomer sees nobody at first.** No device hands over a list. The board fills as each device
 * next speaks, over about a third of a lease.
 *
 * **This device is not in [live]**, even when another device uses the same key.
 *
 * **Give it a channel of its own**, such as `NamedMux.channel("presence")`. It reads that channel,
 * drops every frame that is not a statement for its board, and closes it in [close]. Every device of
 * a board uses the same channel name and board name.
 *
 * **A neighbour that stops reading holds up only itself.** [publish] never waits for one, and [leave]
 * waits for a third of the lease at most.
 *
 * **Lifecycle.** It runs from [open] until [close], or until the scope it was given is cancelled.
 * After either, [live] is empty. Cancelling the scope does not close the channel, and a mux
 * channel that nobody reads can stall the others, so call [close].
 *
 * @sample us.tractat.kuilt.presence.sampleLeasedPresence
 */
public class LeasedPresence private constructor(
    private val gossip: GossipSeam,
    private val key: DeviceKey,
    private val board: String,
    private val config: PresenceConfig,
    private val scope: CoroutineScope,
    wallClock: Clock,
    timeSource: TimeSource,
) {
    /** What this device keeps saying. Compared by identity: publishing the same bytes again is new. */
    private class Said(val value: ByteArray)

    private val said = MutableStateFlow<Said?>(null)

    // One statement is signed and sent at a time, so a departure is never followed by a heartbeat
    // signed before it.
    private val speaking = Mutex()
    private val counter = OwnCounter(wallClock)

    // Whether the last statement went out with no neighbour to hear it. The relay finds its neighbours
    // a moment after it opens, so an app that opens and publishes at once is in this case.
    private val unheard = MutableStateFlow(false)

    // Guards [rows] and every write to [present], so an older view can't replace a newer one.
    private val rowsLock = reentrantLock()
    private val rows = PresenceBoard(config.maxLease, wallClock, timeSource)
    private val present = MutableStateFlow<Map<DidKey, PresentDevice>>(emptyMap())
    private val arrived = Channel<Unit>(Channel.CONFLATED)

    /**
     * The other devices that are present, by the key each signs with.
     *
     * It changes when a device arrives, leaves or publishes a different value. A heartbeat that says
     * the same again changes nothing here.
     */
    public val live: StateFlow<Map<DidKey, PresentDevice>> = present.asStateFlow()

    /**
     * Says this device is here with [value], now and again every third of the lease until [leave],
     * [close] or the next [publish]. Returns once the first is signed and queued for each neighbour, so a
     * [close] straight after can lose it.
     *
     * With no neighbour yet it sends nothing now, and speaks as soon as there is one.
     *
     * @throws IllegalArgumentException when [value] is longer than [PresenceConfig.maxValueBytes]; a
     *   [PayloadTooLarge] when the fabric cannot carry it.
     * @throws IllegalStateException when this is closed, its link is gone, or the key cannot sign. If
     *   the key cannot sign, what was published before stands.
     */
    public suspend fun publish(value: ByteArray) {
        require(value.size <= config.maxValueBytes) {
            "a value is at most ${config.maxValueBytes} bytes, was ${value.size}"
        }
        requireCarried(value)
        val next = Said(value.copyOf())
        speaking.withLock {
            val statement = sign(config.lease, next.value)
            said.value = next
            send(statement)
        }
    }

    /**
     * Says this device has left, once, and stops its heartbeats. Does nothing if it is not published.
     *
     * A device that misses this drops the row when the lease runs out. [publish] brings the device back.
     *
     * The heartbeats stop as soon as this is called, even if it is then cancelled. It then waits until
     * the departure is sent, so a [close] can follow. A slow neighbour can make that a third of the
     * lease, and no longer: after that this returns, and a [close] loses the departure for that neighbour.
     *
     * Sent means that closing the link itself cannot lose the departure any more. Where the link can't say what it still
     * holds, the neighbour's kuilt has read it by then. A link that can't tell either way isn't waited for, and
     * closing one straight after this can still lose the departure.
     *
     * @throws IllegalStateException when this is closed, its link is gone, or the key cannot sign.
     * @sample us.tractat.kuilt.presence.sampleLeavingPresence
     */
    public suspend fun leave() {
        val before = said.getAndUpdate { null }
        speaking.withLock {
            // Again: a publish under way when this was called has only now finished.
            val since = said.getAndUpdate { null }
            if (before == null && since == null) return
            send(sign(Duration.ZERO, ByteArray(0)))
        }
        // Outside the lock, so a publish that brings the device back need not wait for a slow neighbour.
        val sent = gossip.flush(config.lease / 3)
        if (sent is FlushOutcome.TimedOut || sent is FlushOutcome.Failed) {
            logger.info { "presence on $board: a neighbour has not confirmed the departure: $sent" }
        }
    }

    /**
     * Stops, empties [live] and closes the channel. It says nothing to the others, who show this device
     * until its lease runs out: call [leave] first to go at once.
     */
    public suspend fun close() {
        scope.cancel()
        gossip.close()
    }

    /** Refuses a value the fabric would drop without a word on every heartbeat. */
    private fun requireCarried(value: ByteArray) {
        val carried = gossip.maxPayloadBytes ?: return
        val overhead = statementOverhead(board)
        if (value.size + overhead > carried) {
            throw PayloadTooLarge(payloadBytes = value.size, budgetBytes = carried - overhead, reservedBytes = overhead)
        }
    }

    private suspend fun sign(
        lease: Duration,
        value: ByteArray,
    ): PresenceStatement {
        check(scope.isActive) { "this presence is closed" }
        return PresenceStatement.sign(key, board, counter.next(), lease.inWholeMilliseconds.toInt(), value)
    }

    /** Call under [speaking]. */
    private suspend fun send(statement: PresenceStatement) {
        unheard.value = gossip.activePeers.value.isEmpty()
        gossip.broadcast(statement.wire)
    }

    private fun start() {
        scope.coroutineContext.job.invokeOnCompletion { present.value = emptyMap() }
        val heartbeats = scope.launch { keepSaying() }
        scope.launch { dropLapsedRows() }
        val listening = gossip.incoming.pumpIn(
            scope = scope,
            onFailure = { phase, failure ->
                logger.warn(failure) { "presence on $board: $phase failed" }
                PumpVerdict.CONTINUE
            },
            name = "leased-presence",
        ) { hear(it.toByteArray()) }
        // The link is gone for good. The rows still run out in their own time.
        listening.invokeOnCompletion { heartbeats.cancel() }
    }

    private fun hear(payload: ByteArray) {
        val statement = PresenceStatement.decode(payload) ?: return
        if (statement.author == key.id) {
            // Said before this device restarted, with its clock set back since. The next heartbeat is above it.
            counter.passed(statement.counter)
            return
        }
        rowsLock.withLock {
            rows.hear(PresentDevice(statement.author, statement.value), statement.leaseMillis.milliseconds)
            refresh()
        }
        arrived.trySend(Unit)
    }

    /** Publishes the rows whose time is not up, and answers how long until the next one's is. Call under [rowsLock]. */
    private fun refresh(): Duration? {
        val nextLapse = rows.dropLapsed()
        present.value = rows.present()
        return nextLapse
    }

    private suspend fun dropLapsedRows() {
        while (true) {
            val nextLapse = rowsLock.withLock { refresh() }
            if (nextLapse == null) {
                arrived.receive()
            } else {
                // A wait does not count the device's sleep, and the rows do. So it is kept short.
                withTimeoutOrNull(minOf(nextLapse, LONGEST_WAIT)) { arrived.receive() }
            }
        }
    }

    private suspend fun keepSaying() {
        // Only the wait is there: a late heartbeat takes this device off the others' boards (#4978). It signs with the app's key, and that stays here.
        val timed = scope.coroutineContext.keepingTime().minusKey(Job)
        var failed = false
        while (true) {
            val current = said.filterNotNull().first()
            withContext(timed) {
                withTimeoutOrNull(config.lease / 3) {
                    combine(said, unheard, gossip.activePeers) { latest, nobodyHeard, neighbours ->
                        latest !== current || (nobodyHeard && !failed && neighbours.isNotEmpty())
                    }.first { it }
                }
            }
            // A key that is locked now is likely still locked at once, so a failure waits its full turn.
            failed = !sayAgain(current)
        }
    }

    /**
     * Sends a new heartbeat for [current], unless this device has said something else or left since.
     * False if it could not.
     */
    private suspend fun sayAgain(current: Said): Boolean =
        try {
            speaking.withLock {
                if (said.value === current) send(sign(config.lease, current.value))
            }
            true
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "presence on $board: a heartbeat was not sent; the next is due in ${config.lease / 3}" }
            false
        }

    public companion object {
        /** So a device that wakes drops the rows that ran out while it slept within this long. */
        private val LONGEST_WAIT = 1.seconds

        /**
         * Joins the board named [board] over [channel]. This device shows others at once, and is shown
         * by them once it calls [publish].
         *
         * @param channel a channel of its own, which this reads and [close] closes.
         * @param key signs what this device says. Others know the device by its [DeviceKey.id].
         * @param scope what this runs in, and so its dispatcher. It never outlives it.
         * @param random seeds the relay's choices. Seed it differently on each device.
         * @param wallClock numbers this device's statements, and counts time that passes while the
         *   device sleeps: `Clock.System`. It is compared with nothing but itself.
         * @param timeSource counts time that a change of clock can't touch: `TimeSource.Monotonic`.
         * @param topology which neighbours to pass each statement to. Keep the default unless every
         *   device is linked to every other: see [GossipSeam].
         */
        public fun open(
            channel: Seam,
            key: DeviceKey,
            board: String,
            scope: CoroutineScope,
            random: Random,
            wallClock: Clock,
            timeSource: TimeSource,
            config: PresenceConfig = PresenceConfig(),
            topology: TopologyPolicy = FullFanout,
        ): LeasedPresence = open(channel, key, KeyScheme.P256, board, scope, random, wallClock, timeSource, config, topology)

        /**
         * [open], checking signatures in [keyScheme]: the scheme [key] signs in. For kuilt's own tests,
         * whose fake keys sign and check without waiting on the platform.
         */
        @IdentityInternalApi
        public fun open(
            channel: Seam,
            key: DeviceKey,
            keyScheme: KeyScheme,
            board: String,
            scope: CoroutineScope,
            random: Random,
            wallClock: Clock,
            timeSource: TimeSource,
            config: PresenceConfig = PresenceConfig(),
            topology: TopologyPolicy = FullFanout,
        ): LeasedPresence {
            val gossip = GossipSeam(
                base = channel,
                random = random,
                clock = steadyClock(timeSource),
                topology = topology,
                relay = presenceRelay(board, config, keyScheme),
            )
            gossip.start(scope)
            return over(gossip, key, board, scope, wallClock, timeSource, config)
        }

        /** Runs on [gossip], which is started, and whose relay is [presenceRelay] for the same [board] and [config]. */
        internal fun over(
            gossip: GossipSeam,
            key: DeviceKey,
            board: String,
            scope: CoroutineScope,
            wallClock: Clock,
            timeSource: TimeSource,
            config: PresenceConfig,
        ): LeasedPresence {
            val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
            return LeasedPresence(gossip, key, board, config, own, wallClock, timeSource).also { it.start() }
        }

        /**
         * The relay's neighbour watch, on [timeSource]. A wall clock set back would leave a silent
         * neighbour unnoticed for as long, and one set forward would call them all silent at once.
         */
        private fun steadyClock(timeSource: TimeSource): () -> Instant {
            val start = timeSource.markNow()
            return { Instant.fromEpochMilliseconds(0) + start.elapsedNow() }
        }
    }
}
