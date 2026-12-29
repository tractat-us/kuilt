@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A joiner whose first re-weave lands on a **draining** generation — one whose roster already shows
 * the host gone while its state still reads `Woven` — dials again the moment that generation tears,
 * not one `resumeTimeout` plus one `interval` later (#3151).
 *
 * The window is real: `MeshSeam.removePeer` publishes the drained roster before `tearDown` latches
 * `Torn`, and the joiner's detector starts a reconnect on the roster drop alone. `MuxClientLoom`
 * re-dials only a base that already reads `Torn`, so a re-weave inside that window hands back the
 * dying generation. Under real threads the window is a few instructions wide, so this test widens it
 * on purpose: [DrainingSeam] passes the roster drop through at once but holds the base's `Torn` until
 * the test releases it. That makes the race an ordering the test chooses rather than a scheduling
 * accident.
 *
 * Before the fix the Resume sent on the dying generation went nowhere, the flight waited out
 * `resumeTimeout`, the loop slept one `interval`, and only then did the second re-weave dial — 20 s at
 * the defaults, which is what tractat-us/fireworks-compose#7129 measured in CI.
 */
class DrainingGenerationReconnectTest {

    private companion object {
        /** How many re-weaves have their fresh generation killed in the tight-loop test. */
        const val KILLED_GENERATIONS = 8
    }

    private val config = HeartbeatConfig(
        interval = 100.milliseconds,
        timeout = 200.milliseconds,
        reconnectWindow = 2.seconds,
    )

    private val nameOf: (Rendezvous) -> String = { rv ->
        when (rv) {
            is Rendezvous.New -> rv.pattern.sessionName
            is Rendezvous.Existing -> rv.tag.sessionName
        }
    }

    @Test
    fun `a re-weave handed a draining generation dials again as soon as it tears`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = harness()

            h.hostRoom.roster.first { it.size == 1 }
            h.joinerRoom.roster.first { it.isNotEmpty() }
            assertNotNull(h.joinerRoom.roomId.value)
            assertEquals(1, h.dials(), "precondition: one base dial to join")

            val resumed = async {
                h.joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }
            }

            // The link closes from the remote end. The joiner's roster loses the host at once; its base
            // still reads Woven, because DrainingSeam holds the Torn back.
            h.cutFirstLink()
            runCurrent()

            // The rig fired: the joiner re-wove, and that re-weave was handed the dying generation
            // rather than dialling a fresh one.
            assertTrue(h.reweaves() >= 1, "the roster drop must have started a re-weave (re-weaves: ${h.reweaves()})")
            assertEquals(1, h.dials(), "the first re-weave must have reused the draining generation")
            assertFalse(resumed.isCompleted, "nothing can have resumed over the dying generation")
            // The rig fired: a resume flight began on the dying generation while its Torn was held,
            // and is waiting there for a host the drained roster no longer lists. It sends nothing:
            // a Resume goes to the host alone (#3165), so the old receipt — a frame broadcast into
            // the dead generation — cannot exist any more.
            assertAll(
                { assertTrue(h.joinerRoom.hasPendingResume(), "a resume flight must be waiting on the dying generation") },
                { assertEquals(1, h.joinerRoom.resumeFlightsStarted(), "exactly that one flight has begun") },
                { assertEquals(0, h.firstBase().deadBroadcasts, "nothing may be broadcast into the dead generation") },
            )

            // The dying generation now tears.
            h.firstBase().releaseTorn()
            advanceTimeBy(config.interval.inWholeMilliseconds / 2)
            runCurrent()

            // Half an interval later: well inside one interval, and far short of the
            // resumeTimeout + interval the unfixed loop spends before its next dial.
            assertEquals(2, h.dials(), "the joiner must dial again as soon as its generation tears")
            assertTrue(resumed.isCompleted, "the resume over the fresh generation must have landed")
            assertIs<MembershipEvent.Resumed>(resumed.await())
        }

    /**
     * The other interleaving (#3151): the dying generation tears just **after** the re-weave hands it
     * back, before the machine has seen it `Woven`. Nothing but a weave re-points the handle, so a
     * wait for `Woven` alone would sit out the whole reconnect window. The fireworks-compose CI run
     * that read `dials=1` 45 s after the cut fits this shape.
     */
    @Test
    fun `a generation that tears while the re-weave waits for Woven is dialled again at once`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = harness(releaseTornOnFirstReweave = true)

            h.hostRoom.roster.first { it.size == 1 }
            h.joinerRoom.roster.first { it.isNotEmpty() }
            assertNotNull(h.joinerRoom.roomId.value)
            assertEquals(1, h.dials(), "precondition: one base dial to join")

            val resumed = async {
                h.joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }
            }

            h.cutFirstLink()
            runCurrent()

            // The rig fired: the tear landed before the wait for Woven saw a value, so no resume flight
            // began on the dying generation — the one flight is the fresh generation's. Were it to land
            // during the flight instead, that is the first test's interleaving (two flights), and this
            // test would no longer pin `first { Woven }`.
            assertAll(
                {
                    assertEquals(
                        1,
                        h.joinerRoom.resumeFlightsStarted(),
                        "the tear must land before the machine sees the dying generation Woven",
                    )
                },
                { assertEquals(2, h.reweaves(), "the stale generation's re-weave, then one that dials (re-weaves: ${h.reweaves()})") },
                { assertEquals(2, h.dials(), "the joiner must dial again as soon as its generation tears") },
                { assertTrue(resumed.isCompleted, "the resume over the fresh generation must have landed") },
            )
            assertIs<MembershipEvent.Resumed>(resumed.await())
        }

    /**
     * The immediate retry is bounded: never two in a row. A base that dies on **every** dial
     * alternates an immediate retry with one an interval later — at most two dials per interval —
     * rather than redialling as fast as the network allows for the whole reconnect window.
     *
     * Every fresh generation through re-weave [KILLED_GENERATIONS] has its link cut the moment it is
     * handed back. An unbounded retry would run all of them in zero virtual time; the bounded one
     * re-weaves twice, the stale generation and one immediate dial, and then waits an interval.
     */
    @Test
    fun `a base that dies on every dial alternates an immediate retry with an interval wait`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = harness(releaseTornOnFirstReweave = true, killFreshGenerationsThrough = KILLED_GENERATIONS)

            h.hostRoom.roster.first { it.size == 1 }
            h.joinerRoom.roster.first { it.isNotEmpty() }
            assertNotNull(h.joinerRoom.roomId.value)

            val resumed = async {
                h.joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }
            }

            h.cutFirstLink()
            runCurrent()

            assertEquals(
                2,
                h.reweaves(),
                "with no virtual time passed, only the stale generation and one immediate dial may have run",
            )
            assertFalse(resumed.isCompleted, "every generation so far has died")

            // At two re-weaves per interval the last killed generation is passed well inside the
            // window, and the next dial survives.
            repeat(KILLED_GENERATIONS) { advanceTimeBy(config.interval.inWholeMilliseconds) }
            runCurrent()
            assertTrue(h.reweaves() > KILLED_GENERATIONS, "the loop must carry on past the killed generations")
            assertIs<MembershipEvent.Resumed>(resumed.await())
        }

    /**
     * The same tear one step earlier (#3156): the handle already reads `Torn` when the re-weave
     * returns it. It is still our handle, so the generation died rather than the loom having minted an
     * unrelated seam, and the episode dials again instead of ending `HostLost(Unrecoverable)`.
     */
    @Test
    fun `a generation that tears before the re-weave returns is dialled again at once`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = harness(releaseTornOnFirstReweave = true, returnOnlyOnceTorn = true)

            h.hostRoom.roster.first { it.size == 1 }
            h.joinerRoom.roster.first { it.isNotEmpty() }
            assertNotNull(h.joinerRoom.roomId.value)

            val ended = async {
                h.joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }
            }

            h.cutFirstLink()
            runCurrent()

            assertEquals(1, h.returnedTorn(), "the rig must have returned the first re-weave's handle already Torn")
            assertTrue(ended.isCompleted, "no virtual time is needed to dial again")
            assertIs<MembershipEvent.Resumed>(ended.await())
            assertAll(
                { assertEquals(2, h.reweaves(), "the torn generation's re-weave, then one that dials") },
                { assertEquals(2, h.dials(), "one dial to join, one to resume") },
            )
        }

    /** The retry above is under the same bound: never two in a row without an interval between. */
    @Test
    fun `generations that all tear before the re-weave returns are not dialled in a tight loop`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = harness(
                releaseTornOnFirstReweave = true,
                killFreshGenerationsThrough = KILLED_GENERATIONS,
                returnOnlyOnceTorn = true,
            )

            h.hostRoom.roster.first { it.size == 1 }
            h.joinerRoom.roster.first { it.isNotEmpty() }
            assertNotNull(h.joinerRoom.roomId.value)

            val ended = async {
                h.joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }
            }

            h.cutFirstLink()
            runCurrent()

            assertFalse(ended.isCompleted, "every generation so far has died, and the window is open")
            assertEquals(2, h.reweaves(), "with no virtual time passed, only one immediate retry may have run")

            repeat(KILLED_GENERATIONS) { advanceTimeBy(config.interval.inWholeMilliseconds) }
            runCurrent()
            assertEquals(KILLED_GENERATIONS, h.returnedTorn(), "the rig must have returned every killed handle Torn")
            assertIs<MembershipEvent.Resumed>(ended.await())
        }

    /**
     * A re-weave that throws waits an interval, and that wait re-arms the immediate retry (#3151): a
     * generation that tears right after it is dialled again at once, not a second interval later.
     */
    @Test
    fun `the interval waited after a failed re-weave re-arms the immediate retry`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            // Re-weave 1 tears and is retried at once, 2 throws, 3 dials a generation that dies, 4 survives.
            val h = harness(releaseTornOnFirstReweave = true, killFreshGenerationsThrough = 3, failingReweave = 2)

            h.hostRoom.roster.first { it.size == 1 }
            h.joinerRoom.roster.first { it.isNotEmpty() }
            assertNotNull(h.joinerRoom.roomId.value)

            val ended = async {
                h.joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }
            }

            h.cutFirstLink()
            runCurrent()
            assertEquals(2, h.reweaves(), "the immediate retry must have run, and thrown")

            advanceTimeBy(config.interval.inWholeMilliseconds)
            runCurrent()

            assertEquals(4, h.reweaves(), "one interval on: the killed generation, then an immediate retry")
            assertTrue(ended.isCompleted, "the fourth re-weave's generation survives")
            assertIs<MembershipEvent.Resumed>(ended.await())
        }

    // ── Harness ──────────────────────────────────────────────────────────────

    private class Harness(
        val hostRoom: SeamRoom,
        val joinerRoom: SeamRoom,
        val dials: () -> Int,
        val reweaves: () -> Int,
        val returnedTorn: () -> Int,
        val firstBase: () -> DrainingSeam,
        val cutFirstLink: suspend () -> Unit,
    )

    /**
     * A host room over a [MuxServerLoom] hub and a joiner over a [MuxClientLoom] whose base is a
     * [peerMesh] spoke — the topology `KtorMeshClientLoom` produces. Only the **first** base is wrapped
     * in a [DrainingSeam]; every later dial is a plain spoke.
     *
     * @param releaseTornOnFirstReweave release the draining base's `Torn` the moment the first
     *   re-weave hands that base back, so the handle tears after the machine has its seam but before
     *   it has seen `Woven`.
     * @param killFreshGenerationsThrough cut the link of every base a re-weave dials, up to and
     *   including this re-weave number, so each fresh generation dies as soon as it is handed back.
     *   Zero (the default) leaves every fresh generation alone.
     * @param returnOnlyOnceTorn hold each re-weave whose generation this harness kills until the
     *   handle it returns reads `Torn`, so the machine never sees that generation in any other state.
     * @param failingReweave the re-weave number that throws instead of weaving; `null` for none.
     */
    private suspend fun TestScope.harness(
        releaseTornOnFirstReweave: Boolean = false,
        killFreshGenerationsThrough: Int = 0,
        returnOnlyOnceTorn: Boolean = false,
        failingReweave: Int? = null,
    ): Harness {
        val dispatcher = coroutineContext[ContinuationInterceptor]
        checkNotNull(dispatcher) { "the test dispatcher must be present in the test coroutine context" }
        val source = InMemoryConnectionSource()
        val serverLoom = MuxServerLoom(
            source = source,
            scope = backgroundScope,
            selfId = PeerId("server"),
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = dispatcher,
            random = Random(13L),
        )
        val hostRoom = SeamRoom(
            seam = serverLoom.host(Pattern("table-7")),
            role = SessionRole.Host,
            memberName = "table-7",
            scope = backgroundScope,
            clock = { Instant.fromEpochMilliseconds(0L) },
            device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
            heartbeatConfig = config,
            roomId = RoomId("room-1"),
            admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
        ).also { it.start() }

        val clientId = PeerId("client")
        var dials = 0
        var first: DrainingSeam? = null
        var firstLink: Pair<Connection, Connection>? = null
        var latestLink: Pair<Connection, Connection>? = null
        val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam {
                dials++
                val (serverConn, clientConn) = connectionPair()
                source.offer(serverConn)
                latestLink = serverConn to clientConn
                val spoke = peerMesh(clientId, listOf(clientConn), dispatcher, Random(dials.toLong()))
                if (dials > 1) return spoke
                firstLink = serverConn to clientConn
                return DrainingSeam(spoke, backgroundScope).also { first = it }
            }
        }
        val muxClient = MuxClientLoom(base, Rendezvous.New(Pattern("base")), backgroundScope, nameOf)
        val tag = InMemoryTag("table-7")
        var reweaves = 0
        var returnedTorn = 0
        val joinerRoom = SeamRoom(
            seam = muxClient.join(tag),
            role = SessionRole.Joiner,
            memberName = "client",
            scope = backgroundScope,
            clock = { Instant.fromEpochMilliseconds(0L) },
            device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device),
            heartbeatConfig = config,
            roomId = null,
            reweave = {
                reweaves++
                if (reweaves == failingReweave) error("the base is not back yet")
                val dialsBefore = dials
                muxClient.join(tag).also { handle ->
                    val tearsFirst = releaseTornOnFirstReweave && reweaves == 1
                    val killsFresh = dials > dialsBefore && reweaves <= killFreshGenerationsThrough
                    if (tearsFirst) checkNotNull(first).releaseTorn()
                    if (killsFresh) {
                        val (serverConn, clientConn) = checkNotNull(latestLink)
                        serverConn.close()
                        clientConn.close()
                    }
                    if (returnOnlyOnceTorn && (tearsFirst || killsFresh)) {
                        handle.state.first { it is SeamState.Torn }
                        returnedTorn++
                    }
                }
            },
        ).also { it.start() }

        return Harness(
            hostRoom = hostRoom,
            joinerRoom = joinerRoom,
            dials = { dials },
            reweaves = { reweaves },
            returnedTorn = { returnedTorn },
            firstBase = { checkNotNull(first) { "the first base has not been dialled" } },
            cutFirstLink = {
                val (serverConn, clientConn) = checkNotNull(firstLink) { "the first base has not been dialled" }
                // Remote end first: the spoke learns of the close from its inbound completing. The
                // client end is closed too so the hub sees the drop and opens its resume window.
                serverConn.close()
                clientConn.close()
            },
        )
    }
}

/**
 * A base [Seam] caught **draining**: its [peers] follow the delegate at once, but its [state] holds
 * the delegate's [SeamState.Torn] back until [releaseTorn]. While held it is a seam that reads
 * `Woven` with nobody to send to, exactly as a `MeshSeam` with an empty link map does: a broadcast
 * is accepted and goes nowhere, and a directed send finds no such peer. Its [incoming] likewise completes only once the `Torn` is released.
 */
private class DrainingSeam(
    private val delegate: Seam,
    scope: CoroutineScope,
) : Seam {
    private val released = CompletableDeferred<Unit>()
    private val _peers = MutableStateFlow(Roster(delegate.selfId, delegate.peers.value))
    private val _state = MutableStateFlow(delegate.state.value)

    init {
        scope.launch { delegate.peers.collect { _peers.value = Roster(delegate.selfId, it) } }
        scope.launch {
            delegate.state.collect { next ->
                if (next is SeamState.Torn) released.await()
                _state.value = next
            }
        }
    }

    /**
     * Let the delegate's held `Torn` through: the draining generation is now visibly dead.
     *
     * Published here, synchronously, rather than left to the mirroring coroutine: one dispatch hop
     * fewer between the release and the channel view above this seam tearing. The second test in
     * [DrainingGenerationReconnectTest] depends on that hop count to land the tear before the
     * machine's wait for `Woven` sees its first value.
     */
    fun releaseTorn() {
        released.complete(Unit)
        delegate.state.value.let { if (it is SeamState.Torn) _state.value = it }
    }

    override val capability: StateFlow<TransportCapability> get() = delegate.capability
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Roster> = _peers.asStateFlow()
    override val state: StateFlow<SeamState> = _state.asStateFlow()
    override val incoming: Flow<Swatch> = delegate.incoming.onCompletion { released.await() }

    /**
     * Broadcasts that reached this base after its delegate had torn, whether or not the `Torn` was
     * still held: frames the joiner sent into the dead generation. The receipt that tells the two
     * interleavings apart — the `Resume` goes out here only when the machine saw this generation
     * `Woven` before it tore.
     */
    var deadBroadcasts: Int = 0
        private set

    override suspend fun broadcast(payload: ByteArray) {
        if (delegate.state.value is SeamState.Torn) {
            deadBroadcasts++
            return
        }
        delegate.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (delegate.state.value is SeamState.Torn) throw PeerNotConnected(peer)
        delegate.sendTo(peer, payload)
    }

    override suspend fun close(reason: CloseReason): Unit = delegate.close(reason)

    override fun arrivedFrom(peer: PeerId): Long? = null
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
