package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FrameOverflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FabricStanding
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.fabric.HelloFormatException
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.MeshDisplacement
import us.tractat.kuilt.core.fabric.MeshEvent
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.fabricMesh
import us.tractat.kuilt.core.fabric.forLog
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.NwSeam")

/**
 * One session over an [NwApi]: kuilt's shared mesh ([fabricMesh]), and what only this fabric knows.
 *
 * **The mesh does** who is there, which of two links to a peer stays, order, slow peers, and peers that come back. `docs/architecture/link-layer.md`
 * has its rules.
 *
 * **This class does the rest:**
 *
 *  - It gives each connection of the binding to the mesh, whoever dialled ([NwConnection]).
 *  - It hands each chunk of the binding's one byte stream to its own connection.
 *  - It keeps which endpoint led to which peer, so that `NwLoom` knows whom not to dial ([dials]).
 *  - It ends the binding's session with its own ([close]).
 *
 * @param scope where this seam's coroutines run. The seam owns it, and cancels it as it closes.
 * @param wovenPathGrace how long one outage of a connection's path may last before the connection is given up.
 * @param staticRoles what this fabric can do on any device. The live path adds the kind of radio ([interfaceRoles]).
 */
@OptIn(CoreInternalApi::class) // [forLog], since a far end chose its id, and [keepingTime].
internal class NwSeam private constructor(
    private val mesh: Mesh,
    override val selfId: PeerId,
    private val api: NwApi,
    private val scope: CoroutineScope,
    private val maxFrameBytes: Int,
) : Seam by mesh {

    constructor(
        selfId: PeerId,
        api: NwApi,
        scope: CoroutineScope,
        random: Random = Random.Default,
        policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        wovenPathGrace: Duration = DEFAULT_WOVEN_PATH_GRACE,
        staticRoles: Set<TransportRole> = NwLoom.NW_ROLES,
        maxFrameBytes: Int = DEFAULT_MAX_FRAME_SIZE,
        maxQueuedBytes: Int = DEFAULT_MAX_QUEUED_BYTES,
        stallBound: Duration = DEFAULT_STALL_BOUND,
        replacementBound: Duration = DEFAULT_REPLACEMENT_BOUND,
    ) : this(
        mesh = fabricMesh(
            selfId = selfId,
            fabric = Projection(api.pathState) { it.standing(staticRoles) },
            whenEmpty = EmptyRoster.Waits,
            // Without the job, or the mesh would end with [scope], before it could close its links.
            dispatcher = scope.coroutineContext.minusKey(Job),
            random = random,
            policy = policy,
            limits = MeshLimits(
                stallBound = stallBound,
                maxQueuedBytes = maxQueuedBytes,
                drainLimit = replacementBound,
                pathBound = wovenPathGrace,
            ),
            largestFrame = maxFrameBytes,
            onEvent = { logEvent(selfId, it) },
        ),
        selfId = selfId,
        api = api,
        scope = scope,
        maxFrameBytes = maxFrameBytes,
    )

    /** A connection that the binding has, from when this seam first hears of it until the binding has hung up. Guarded by [lock]. */
    private class Tracked(val conn: NwConnection) {
        /** What was dialled. It stays `null` for a connection that the far end opened, and until the binding has said. */
        var endpoint: NwEndpoint? = null

        /** What became of it in the mesh. */
        var answer: AddedLink? = null

        /** Whether the mesh is still greeting on it. */
        var isOpening = true

        /** Whether the binding has said that it is closed. */
        var isClosed = false
    }

    /** Asked of the binding once, here. A binding that fails to answer so fails the weave, and costs no session that is up (#3031). */
    private val connectionStates = api.connectionStates

    private val lock = reentrantLock()
    private val tracked = mutableMapOf<NwConnectionId, Tracked>()

    /** Connections that are over, so that a late chunk or event does not bring one back (#1528). Guarded by [lock]. */
    private val over = ArrayDeque<NwConnectionId>()

    /** Who answered last at each endpoint that was dialled, by the endpoint's id. Not always who it is for: [speaksFor]. Guarded by [lock]. */
    private val reached = mutableMapOf<String, PeerId>()

    /** The endpoints that lead back to this very peer. Guarded by [lock]. */
    private val ownEndpoints = mutableSetOf<String>()

    /** The endpoints whose id is known to be a peer's. Guarded by [lock]. */
    private val identified = mutableSetOf<String>()

    /** Endpoints whose last dial was [AddedLink.Stale], until they are dialled again. Guarded by [lock]. */
    private val stale = mutableSetOf<String>()

    /** [close] has begun. Guarded by [lock]. */
    private var isClosing = false

    private val _dials = MutableStateFlow(Dials())

    /** What there is to know before the next dial of an endpoint. */
    val dials: StateFlow<Dials> = _dials.asStateFlow()

    /** [Dials.settled] alone. */
    val settledEndpoints: StateFlow<Set<String>> = Projection(_dials) { it.settled }

    /**
     * Endpoints by their ids, for whoever dials.
     *
     * @property settled those with nothing to dial for: their peer is in [Seam.peers], or is kept out for now ([Mesh.refused]), or is this very one.
     * @property opening those that were dialled and whose link is still opening. A second dial would only make a second link.
     * @property stale those to dial again at once ([AddedLink.Stale]).
     */
    data class Dials(
        val settled: Set<String> = emptySet(),
        val opening: Set<String> = emptySet(),
        val stale: Set<String> = emptySet(),
    )

    private val _tornDown = CompletableDeferred<Unit>()

    /**
     * Completes once [close] is through and everything that this seam started has ended. The binding is then free for another session.
     */
    val tornDown: Deferred<Unit> get() = _tornDown

    /** The parent of every [startRole] in progress. */
    private val roleStarts = SupervisorJob(scope.coroutineContext.job)

    // ── the binding's connections ───────────────────────────────────────────────

    /**
     * The connection [id], and the mesh begins to open it if it is new here. `null` if it is over, or this seam is.
     *
     * Its first chunk may come before the event that it opened, since the binding tells them on two streams. So either one begins it.
     */
    private fun track(id: NwConnectionId): Tracked? {
        var isNew = false
        val connection = lock.withLock {
            if (isClosing) return null
            tracked[id] ?: if (id in over) {
                return null
            } else {
                isNew = true
                Tracked(NwConnection(id, api, connectionStates, maxFrameBytes, onHungUp = { forget(id) })).also { tracked[id] = it }
            }
        }
        if (isNew) {
            // Undispatched, so that the mesh owns the connection before a cancellation can come between.
            // If it closed before this seam heard of it, the state does not change again (#1522). But then the hello fails to go out.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { open(connection) }
        }
        return connection
    }

    private fun forget(id: NwConnectionId) {
        lock.withLock {
            tracked.remove(id)
            bury(id)
        }
    }

    /** MUST be called with [lock] held. */
    private fun bury(id: NwConnectionId) {
        if (id in over) return
        over.addLast(id)
        if (over.size > MOST_BURIED) over.removeFirst()
    }

    private suspend fun open(connection: Tracked) {
        val answer = try {
            mesh.addLink(connection.conn)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val id = connection.conn.id.value
            // It did say something, and this build cannot read it. The two will never meet, and nothing else says why.
            if (failure is HelloFormatException && failure !is HelloAbsentException) {
                log.warn { "nw.seam.link-not-opened connId=$id self=${selfId.value}: $failure" }
            } else {
                log.info { "nw.seam.link-not-opened connId=$id self=${selfId.value}: $failure" }
            }
            null
        }
        if (answer != null) log.info { "nw.seam.link connId=${connection.conn.id.value} self=${selfId.value}: $answer" }
        lock.withLock {
            connection.isOpening = false
            connection.answer = answer
            learn(connection)
            refresh()
        }
    }

    private fun opened(event: NwConnectionOpened) {
        val connection = track(event.connectionId) ?: return
        val endpoint = event.endpoint ?: return
        lock.withLock {
            connection.endpoint = endpoint
            learn(connection)
            refresh()
        }
    }

    private fun received(event: NwBytesReceived) {
        val connection = track(event.connectionId) ?: return
        val why = connection.conn.received(event.bytes) ?: return
        // The mesh hears it from the connection, and cuts it.
        log.warn { "nw.seam.link-cut connId=${event.connectionId.value} self=${selfId.value}: $why" }
    }

    private fun hearStates() {
        val states = connectionStates.value
        val closed = lock.withLock {
            tracked.values.mapNotNull { connection -> (states[connection.conn.id] as? NwConnState.Closed)?.let { connection to it.reason } }
        }
        closed.forEach { (connection, reason) -> closed(connection, reason) }
    }

    private fun closed(event: NwConnectionClosed) {
        val connection = lock.withLock { tracked[event.connectionId].also { if (it == null) bury(event.connectionId) } } ?: return
        closed(connection, event.reason)
    }

    /** The binding says so on two streams, and the bytes come on a third. So the last of them are waited for a little. */
    private fun closed(connection: Tracked, reason: String?) {
        lock.withLock {
            if (connection.isClosed) return
            connection.isClosed = true
        }
        log.info { "nw.seam.closed connId=${connection.conn.id.value} self=${selfId.value} reason=$reason" }
        // Until then a peer that comes back is held up: what its new link brings goes to the app only behind this one's end (#4978).
        reading.launch {
            delay(LAST_BYTES)
            connection.conn.ended(reason)
        }
    }

    // ── whom not to dial ────────────────────────────────────────────────────────

    /** Discovery has seen [endpoint]. If its id is a peer's, that is enough to know whether there is anything to dial for. */
    fun sighted(endpoint: NwEndpoint) {
        if (!endpoint.identityResolved) return
        lock.withLock {
            identified += endpoint.id
            refresh()
        }
    }

    /** [endpointId] is about to be dialled. */
    fun dialling(endpointId: String) {
        lock.withLock {
            stale -= endpointId
            refresh()
        }
    }

    /** Keep who answered at the endpoint that was dialled, once both are known. MUST be called with [lock] held. */
    private fun learn(connection: Tracked) {
        val dialled = connection.endpoint ?: return
        when (val answer = connection.answer) {
            is AddedLink.Live -> reached(dialled, answer.peer)
            is AddedLink.Duplicate -> reached(dialled, answer.peer)
            is AddedLink.Refused -> reached(dialled, answer.peer)
            is AddedLink.Stale -> {
                reached(dialled, answer.peer)
                stale += dialled.id
            }
            is AddedLink.Itself -> reachedSelf(dialled)
            else -> Unit
        }
    }

    /**
     * The dial of [dialled] led back here. The dial goes by a Bonjour name, and the id comes from the TXT record. While two devices hold
     * one name, a dial meant for another peer can end here. That peer must stay dialable, so only an endpoint whose id can be this
     * one's is settled (#2416). An id that came from no TXT record is a name, and may be.
     */
    private fun reachedSelf(dialled: NwEndpoint) {
        val canBeOurs = !dialled.identityResolved || dialled.id == selfId.value
        if (canBeOurs) ownEndpoints += dialled.id
        log.warn { "nw.seam.self-connection self=${selfId.value} dialled=${dialled.id}${if (canBeOurs) "" else ", which is another peer's: it stays to be dialled"}" }
    }

    private fun reached(dialled: NwEndpoint, peer: PeerId) {
        reached[dialled.id] = peer
        if (dialled.identityResolved && dialled.id != peer.value) {
            log.warn {
                "nw.seam.dialled-mismatch self=${selfId.value} dialled=${dialled.id} answered=${peer.forLog()}: " +
                    "the dial led to another device (#2416). It is dialled again once that device has been seen under its own id"
            }
        }
    }

    /**
     * Work out [dials] again. MUST be called with [lock] held.
     *
     * [Seam.peers] is read before [Mesh.refused]. A peer that is let go for a stall is in the second before it leaves the first, so
     * this order cannot miss it in both.
     */
    private fun refresh() {
        if (isClosing) return // Nobody is to be dialled again.
        val listed = mesh.peers.value
        val keptOut = mesh.refused.value
        fun hasLink(peer: PeerId) = peer != selfId && (peer in listed || peer in keptOut)
        _dials.value = Dials(
            settled = ownEndpoints + reached.filter { (id, peer) -> hasLink(peer) && speaksFor(id, peer) }.keys + identified.filter { hasLink(PeerId(it)) },
            opening = tracked.values.filter { it.isOpening }.mapNotNullTo(mutableSetOf()) { it.endpoint?.id },
            stale = stale.toSet(),
        )
    }

    /**
     * Whether nobody else is to be looked for at [endpointId], now that [peer] has answered there. A dial goes by a name, so one that was meant for
     * another peer can end at [peer] (ADR-005), and that other one must stay dialable. It is known to be another's once both ids are known to
     * be peers'. An id that came from no TXT record is a name, and may be [peer]'s. MUST be called with [lock] held.
     */
    private fun speaksFor(endpointId: String, peer: PeerId): Boolean =
        endpointId == peer.value || endpointId !in identified || peer.value !in identified

    /** One line's worth of state for `NwLoom.dumpFormationState()` (#2420). It changes nothing. */
    fun formationSnapshot(): NwSeamSnapshot {
        val states = connectionStates.value
        val links = mesh.links()
        val capability = capability.value
        return lock.withLock {
            NwSeamSnapshot(
                state = state.value.toString(),
                peers = peers.value.map { it.value },
                refused = mesh.refused.value.map { it.value },
                settled = _dials.value.settled.sorted().map { "$it(${whySettled(it)})" },
                connections = tracked.values.sortedBy { it.conn.id.value }.map { connection ->
                    NwConnectionSnapshot(
                        connId = connection.conn.id.value,
                        dialled = connection.endpoint?.id ?: INBOUND_LINK,
                        answer = connection.answer?.toString() ?: if (connection.isOpening) "OPENING" else "FAILED",
                        connState = states[connection.conn.id]?.toString() ?: "unknown",
                    )
                },
                links = links.sortedBy { it.peer.value },
                roles = capability.roles.map { it.toString() },
                availability = capability.availability.toString(),
            )
        }
    }

    /** MUST be called with [lock] held. */
    private fun whySettled(endpointId: String): String =
        if (endpointId in ownEndpoints) "self" else "peer=${reached[endpointId]?.value ?: endpointId}"

    // ── the end ─────────────────────────────────────────────────────────────────

    /**
     * Run [start], which starts listening or browsing, on the binding. Every start for this session goes through here, so that none can
     * follow [close]'s stops (#4374).
     *
     * Once this seam is closed it does nothing and returns, and a start in progress is cancelled: [state] says why. Throws what [start] throws.
     */
    suspend fun startRole(start: suspend NwApi.() -> Unit) {
        val starting = scope.async(roleStarts) { api.start() }
        try {
            starting.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // This caller was not cancelled. So it was [close] that ended the start, or the binding, which has to say so.
            if (!lock.withLock { isClosing }) throw cancelled
            log.debug { "nw.seam.start-refused self=${selfId.value}: closed" }
        } finally {
            starting.cancel()
        }
    }

    /**
     * Hangs up and stops both roles before it returns, even if its caller is cancelled (#4378): a listener or browser left running would
     * outlive the session. So a `withTimeout` around this does not cut it short, and it takes as long as the binding's calls do. See
     * *Closing a seam* in [NwLoom].
     */
    override suspend fun close(reason: CloseReason) {
        val connections = lock.withLock {
            if (isClosing) return
            isClosing = true
            // Those that are still greeting too: the far end may list us already (#4367).
            tracked.values.map { it.conn }
        }
        log.info { "nw.seam.TORN self=${selfId.value} reason=$reason peers-were=${peers.value.map { it.forLog() }}" }
        try {
            withContext(NonCancellable) { release(connections, reason) }
        } finally {
            // `finally`, so that a failure in there cannot leave the next weave waiting for this session.
            scope.coroutineContext.job.invokeOnCompletion { _tornDown.complete(Unit) }
        }
    }

    /** Called once and shielded, so a `CancellationException` in here is the binding's own. It may keep none of what follows from happening. */
    private suspend fun release(connections: List<NwConnection>, reason: CloseReason) {
        try {
            coroutineScope {
                // Undispatched, so that the seam is `Torn` before anything that depends on it ends.
                launch(start = CoroutineStart.UNDISPATCHED) { mesh.close(reason) }
                scope.cancel()
                connections.forEach { launch { it.close() } }
            }
        } finally {
            // A start in progress ends first (#4374): `RealNwApi` cannot be stopped halfway through one, and would put its new
            // listener in place after the stop. An un-stopped one keeps the radio up and is never freed (#1419).
            roleStarts.join()
            lastCall("stopListening") { stopListening() }
            lastCall("stopBrowsing") { stopBrowsing() }
        }
    }

    private suspend fun lastCall(name: String, call: suspend NwApi.() -> Unit) {
        try {
            api.call()
        } catch (failure: Throwable) {
            log.debug { "nw.seam.close.$name-failed self=${selfId.value}: $failure" }
        }
    }

    /** The one stream of bytes is broken, so this seam is deaf. It would not look it, so it closes. */
    private fun onBytesFailure(failure: PumpFailure, cause: Throwable): PumpVerdict {
        try {
            log.error(cause) { "nw.seam.bytes.failed self=${selfId.value} at=$failure peers=${peers.value.map { it.forLog() }} → closing" }
        } finally {
            // [close] cancels [scope], which this runs on, and has work to do after that.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { close(CloseReason.Error(cause)) }
        }
        return PumpVerdict.STOP
    }

    // The clock of each link keeps time (#4978), so what brings its reports has to as well. So does what ends the link of
    // a connection that has closed: the word itself, and the wait behind it. None of it blocks or calls the app.
    private val reading = CoroutineScope(scope.coroutineContext.keepingTime())

    // This block stays last. A coroutine that is started above a property could run before that property is there (#2462), and
    // `NwSeamConstructionOrderTest` has the case.
    //
    // All that listens to the binding is undispatched, so it is listening before this constructor returns: nothing there is told twice.
    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { api.connectionOpened.collect { opened(it) } }
        api.bytesReceived.pumpIn(reading, ::onBytesFailure, "nw-seam-bytes[${selfId.value}]", CoroutineStart.UNDISPATCHED) { received(it) }
        reading.launch(start = CoroutineStart.UNDISPATCHED) { api.connectionClosed.collect { closed(it) } }
        reading.launch(start = CoroutineStart.UNDISPATCHED) { connectionStates.collect { hearStates() } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { mesh.peers.collect { lock.withLock { refresh() } } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { mesh.refused.collect { lock.withLock { refresh() } } }
    }

    internal companion object {
        /** How a link the far end opened is named in a dump: it carries no dialled endpoint. */
        const val INBOUND_LINK: String = "<inbound>"

        /** Default for how long one outage of a connection's path may last (#1478). */
        val DEFAULT_WOVEN_PATH_GRACE: Duration = 10.seconds

        /** Default limit on what may wait for one peer (#4368). A starting value to tune, not a derived one. */
        const val DEFAULT_MAX_QUEUED_BYTES: Int = 4 * 1024 * 1024

        /** Default time a peer may show no sign of reading (#4368). A starting value to tune, not a derived one. */
        val DEFAULT_STALL_BOUND: Duration = 10.seconds

        /** Default time a replaced link is kept at most (#4368). A starting value to tune, not a derived one. */
        val DEFAULT_REPLACEMENT_BOUND: Duration = 30.seconds

        /** How long the bytes of a closed connection may still come. They are on their way through this process, and not the network. */
        val LAST_BYTES: Duration = 100.milliseconds

        /** How many connections that are over are remembered. What comes late for one comes within milliseconds. */
        const val MOST_BURIED: Int = 1024
    }
}

/** What the fabric says of itself for this reading of the path. `null` is no reading, so it says nothing of the path (#1712). */
private fun NwPathState?.standing(staticRoles: Set<TransportRole>): FabricStanding =
    if (this == null) {
        FabricStanding(staticRoles, FabricAvailability.Unknown(NO_PATH_MONITOR), Claim.No(NO_PATH_MONITOR))
    } else {
        FabricStanding(staticRoles + interfaceRoles(), toAvailability(), Claim.Yes)
    }

private const val NO_PATH_MONITOR = "no path monitor has reported on this binding"

/** An event names its peer as a log line may. */
private fun logEvent(selfId: PeerId, event: MeshEvent) {
    when (event) {
        is MeshEvent.Stalled -> log.warn { "nw.seam.stalled self=${selfId.value}: $event" }
        is MeshEvent.FramesLost -> log.warn { "nw.seam.frames-lost self=${selfId.value}: $event" }
        is MeshEvent.LinkLost -> {
            val line = { "nw.seam.link-lost self=${selfId.value}: $event" }
            // The app chose a buffer that fails, and this is all that it hears of the frame.
            if (event.why is FrameOverflow) log.warn(line) else log.info(line)
        }
        is MeshDisplacement.OrderingHoldOverflowed -> log.warn { "nw.seam.drain.hold-overflow self=${selfId.value}: $event" }
        is MeshDisplacement.Drained -> log.info { "nw.seam.drain-end self=${selfId.value}: $event" }
        else -> log.info { "nw.seam.event self=${selfId.value}: $event" }
    }
}
