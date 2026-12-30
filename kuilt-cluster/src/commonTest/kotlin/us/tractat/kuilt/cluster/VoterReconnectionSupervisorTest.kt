@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.cluster

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.LinkReport
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.util.ExponentialBackoff
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Drives [superviseVoterReconnection] against a [FakeMesh] whose `peers` set the test controls
 * directly. The supervisor watches "is this dial-target present?" and, while absent, re-dials under
 * backoff; the fake's `addLink` optionally republishes the dialed peer so a successful redial ends the
 * loop. A seeded [ExponentialBackoff] keeps the redial cadence deterministic under virtual time.
 */
class VoterReconnectionSupervisorTest {
    private val self = PeerId("self")
    private val p = PeerId("p")
    private val q = PeerId("q")

    private fun backoff() = ExponentialBackoff(
        base = 100.milliseconds,
        cap = 1.seconds,
        random = Random(42),
    )

    @Test
    fun redialsADroppedPeerAndStopsWhenItReturns() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = FakeMesh(self, initialPeers = setOf(p))
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer -> FakeConnection(peer) },
            backoff = backoff(),
            dialTimeout = 10.seconds,
        )
        runCurrent()
        // While the peer is present the loop sits idle — no dial.
        assertEquals(0, mesh.addLinkCount)

        mesh.drop(p)
        advanceTimeBy(1.seconds)
        runCurrent()
        val afterRedial = mesh.addLinkCount
        assertAll(
            { assertTrue(afterRedial >= 1, "expected at least one redial, was $afterRedial") },
            { assertTrue(p in mesh.peers.value, "redial should have brought $p back") },
        )

        // Peer is back — the loop is cancelled by collectLatest and never dials again.
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(afterRedial, mesh.addLinkCount, "no further dials once the peer returned")

        job.cancel()
    }

    @Test
    fun keepsRetryingWhenAddLinkDoesNotBringThePeerBack() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // Lost-to-corpse: addLink does NOT republish the peer, so the redial loop must keep firing.
        val mesh = FakeMesh(self, initialPeers = setOf(p), republishOnAddLink = false)
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer -> FakeConnection(peer) },
            backoff = backoff(),
            dialTimeout = 10.seconds,
        )
        runCurrent()

        mesh.drop(p)
        advanceTimeBy(2.seconds)
        runCurrent()
        val firstBatch = mesh.addLinkCount
        assertTrue(firstBatch >= 1, "expected redials to have started, was $firstBatch")

        advanceTimeBy(5.seconds)
        runCurrent()
        val secondBatch = mesh.addLinkCount
        assertAll(
            { assertTrue(secondBatch > firstBatch, "retries should grow: $firstBatch -> $secondBatch") },
            { assertTrue(p !in mesh.peers.value, "$p never came back") },
        )

        job.cancel()
    }

    /** With no wait after the dial, and lost so soon that nobody who watches `peers` ever saw it back. */
    @Test
    fun aVoterThatIsLostAsSoonAsItIsBackIsDialledAgain() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val real = FakeMesh(self, initialPeers = setOf(p))
        var dials = 0
        val mesh = object : Mesh by real {
            override suspend fun addLink(conn: Connection, redialOf: PeerId?): AddedLink {
                // The first dial fails, so that the watch of `peers` has begun to wait by the second.
                if (++dials == 1) return AddedLink.Stale(p)
                // Queued before the roster changes, so it runs before anyone who waits for that.
                if (dials == 2) backgroundScope.launch { real.drop(p) }
                return real.addLink(conn)
            }
        }
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer -> FakeConnection(peer) },
            backoff = ExponentialBackoff(base = 100.milliseconds, cap = 1.seconds, random = Always(0.0, first = 0.5)),
            dialTimeout = 10.seconds,
        )
        runCurrent()
        real.drop(p)
        advanceTimeBy(60.seconds)
        assertAll(
            { assertEquals(3, dials) },
            { assertEquals(setOf(self, p), real.peers.value) },
        )
        job.cancel()
    }

    /** Every dial before then would be cut, so it is not made (#4572). */
    @Test
    fun aVoterThatIsKeptOutIsDialledOnlyOnceItMayComeBack() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = FakeMesh(self, initialPeers = setOf(p, q))
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p, q),
            dial = { peer -> FakeConnection(peer) },
            backoff = backoff(),
            dialTimeout = 10.seconds,
        )
        runCurrent()
        mesh.dropAndRefuse(p)
        advanceTimeBy(60.seconds)
        val whileKeptOut = mesh.addLinkCount
        mesh.drop(q)
        advanceTimeBy(1.seconds)
        val theOther = mesh.peers.value
        mesh.letBackIn(p)
        advanceTimeBy(1.seconds)
        assertAll(
            { assertEquals(0, whileKeptOut, "no dial in vain") },
            { assertEquals(setOf(self, q), theOther, "nobody else waits for it") },
            { assertEquals(setOf(self, p, q), mesh.peers.value) },
        )
        job.cancel()
    }

    /** It failed for minutes, so the next dial by the back-off is far off. What it is refused for has nothing to do with that. */
    @Test
    fun aVoterThatMayComeBackIsDialledAtOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = FakeMesh(self, initialPeers = setOf(p), republishOnAddLink = false)
        val dials = mutableListOf<Long>()
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer -> dials += testScheduler.currentTime; FakeConnection(peer) },
            backoff = ExponentialBackoff(base = 100.milliseconds, cap = 1.hours, random = Always(0.9)),
            dialTimeout = 10.seconds,
        )
        runCurrent()
        mesh.drop(p)
        advanceTimeBy(600.seconds)
        val before = dials.size
        mesh.refuse(p)
        // By the back-off the next dial would come after 137 s.
        advanceTimeBy(20.seconds)
        val whileRefused = dials.size
        val backAt = testScheduler.currentTime
        mesh.letBackIn(p)
        advanceTimeBy(1.seconds)
        assertAll(
            { assertEquals(before, whileRefused, "no dial in vain") },
            // 90 ms, then 180 ms, and so on.
            { assertEquals(listOf(0L, 90L, 270L, 630L), dials.drop(before).map { it - backAt }) },
        )
        job.cancel()
    }

    /** An address book that names this voter under another's id would otherwise be redialled for ever without a word. */
    @Test
    fun aDialThatLeadsBackToThisVoterIsReported() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = FakeMesh(self, initialPeers = setOf(p), republishOnAddLink = false, answer = { AddedLink.Itself })
        val failures = mutableListOf<Pair<PeerId, Throwable>>()
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer -> FakeConnection(peer) },
            backoff = backoff(),
            dialTimeout = 10.seconds,
            onDialFailure = { peer, failure -> failures += peer to failure },
        )
        runCurrent()
        mesh.drop(p)
        advanceTimeBy(1.seconds)
        assertAll(
            { assertTrue(failures.isNotEmpty()) },
            { assertEquals(setOf(p), failures.map { it.first }.toSet()) },
        )
        job.cancel()
    }

    @Test
    fun aHungDialIsBoundedAndDoesNotWedgeTheRedialLoop() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // Regression for #1463: a redial fired the instant a peer drops routinely lands on a peer still
        // unreachable in a byte-dropping way (a half-open corpse, a black-holing firewall), so the
        // WebSocket negotiation never completes. The redial loop is single-flight — it suspends INSIDE
        // dial(peer), before addLink, before delay(backoff) — so an unbounded hung dial wedges the whole
        // loop and the dropped edge never heals. dialTimeout must bound each negotiation so the loop
        // abandons a hung dial and retries. Here the FIRST dial hangs past dialTimeout; a later one
        // succeeds — proving the bound un-wedges the loop.
        val mesh = FakeMesh(self, initialPeers = setOf(p))
        val dialAttempts = atomic(0)
        val timeouts = atomic(0)
        val dialTimeout = 1.seconds
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer ->
                // First redial hangs far past dialTimeout (a black-holed negotiation); later redials
                // connect instantly (the "network" recovered).
                if (dialAttempts.incrementAndGet() == 1) kotlinx.coroutines.delay(1.hours)
                FakeConnection(peer)
            },
            backoff = backoff(),
            dialTimeout = dialTimeout,
            onDialFailure = { _, t -> if (t is DialTimeoutException) timeouts.incrementAndGet() },
        )
        runCurrent()

        mesh.drop(p)
        // Advance past the first dial's timeout + a backoff + the second (instant) dial.
        advanceTimeBy(3.seconds)
        runCurrent()

        assertAll(
            { assertTrue(dialAttempts.value >= 2, "the loop must retry after the hung dial, attempts=${dialAttempts.value}") },
            { assertTrue(timeouts.value >= 1, "the hung dial must surface a DialTimeoutException, was ${timeouts.value}") },
            { assertTrue(p in mesh.peers.value, "a bounded loop heals the edge; a wedged one never does") },
        )

        job.cancel()
    }

    @Test
    fun aDialedConnWhoseCloseMintsACancellationMustNotKillTheRedialLoop() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            // #2286 / #1834. A failed admit closes the dialed conn best-effort so a rejected redial does
            // not leak a live WebSocket session. If that close mints its own CancellationException — a
            // `withTimeout` inside the conn's own `close` — `runCatchingCancellable` re-throws it, and
            // because the escaping throwable IS a CancellationException this peer's redial coroutine is
            // *cancelled rather than failed*: silently, with `delay(backoff)` and every later redial
            // skipped. The peer never returns, so `mesh.peers` never emits again and nothing restarts the
            // loop — the drop is permanent. Eight lines above this guard the same function already uses
            // withTimeoutOrNull "so the timeout is a value, not a cancellation runCatchingCancellable
            // would re-throw"; the close guard reintroduced precisely that hazard.
            val mesh = FakeMesh(self, initialPeers = setOf(p), republishOnAddLink = false, addLinkFailure = { IllegalStateException("admit rejected") })
            val dials = atomic(0)
            val closes = atomic(0)
            val job = superviseVoterReconnection(
                mesh = mesh,
                dialTargets = setOf(p),
                dial = { peer ->
                    dials.incrementAndGet()
                    FakeConnection(peer) {
                        closes.incrementAndGet()
                        throw CancellationException("close timed out inside the conn")
                    }
                },
                backoff = backoff(),
                dialTimeout = 10.seconds,
            )
            runCurrent()

            mesh.drop(p)
            advanceTimeBy(2.seconds)
            runCurrent()
            val firstBatch = dials.value
            assertTrue(firstBatch >= 2, "the loop must redial past a conn that refuses to close, was $firstBatch")

            advanceTimeBy(5.seconds)
            runCurrent()
            assertAll(
                { assertTrue(dials.value > firstBatch, "retries must keep growing: $firstBatch -> ${dials.value}") },
                { assertEquals(dials.value, closes.value, "every failed admit must still close its dialed conn") },
            )

            job.cancel()
        }

    /**
     * A redial cancelled **mid-handshake** must still close the conn it dialed (#2587).
     *
     * The supervisor's own guard is `runCatchingCancellable { mesh.addLink(conn) }.onFailure { close }`,
     * which by construction rethrows a `CancellationException` before `onFailure` can run — so the close
     * covers a *throw* and not a *cancel*. The cancel is the ordinary path, not an exotic one:
     * `VoterMesh.close()` begins with `scope.cancel()`, and the supervisors run on that scope. Nothing
     * observes the leak either — `assembleVoterMesh` passes no `onDialFailure`, and neither file has a
     * logger.
     *
     * This arm uses a **real** [hubMesh] rather than [FakeMesh] deliberately: the obligation now lives
     * inside `handshakeLink`, so a fake `addLink` that merely suspends would stay red after the fix and
     * would be measuring the wrong frame. The far end of the pair is never driven, so the preamble
     * `send` completes and the `firstFrame` read suspends forever — exactly a peer that accepted the
     * connection and then went silent.
     *
     * Note this leak is **unreachable** on [SeverableInMemoryVoterFabric], whose severed `openLink`
     * suspends *before* `connectionPair()`: no conn is ever created there, so "nothing was closed" is
     * true of a rig that never fired. Hence the explicit precondition below.
     *
     * What this arm does **not** pin is the `NonCancellable` shield around that close:
     * [CloseRecordingConnection]'s `close` never suspends, so it completes on an already-cancelled job
     * whether or not the shield is there. `MeshHandshakeCancellationCloseTest` in `:kuilt-core` pins
     * the shield, with a recorder that suspends first; this arm pins the obligation reaching the
     * supervisor's own path.
     */
    @Test
    fun aRedialCancelledMidHandshakeClosesItsDialedConn() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            // A real, start-empty mesh: `p` is absent from t0, so the supervisor redials immediately and
            // then suspends inside the real greeting.
            val mesh = hubMesh(self, emptyList(), dispatcher, Random(7))
            val (mine, theirs) = connectionPair()
            val dialed = CloseRecordingConnection(mine)

            val job = superviseVoterReconnection(
                mesh = mesh,
                dialTargets = setOf(p),
                dial = { dialed },
                backoff = backoff(),
                dialTimeout = 10.seconds,
            )
            runCurrent()

            // Rig-fired precondition: a conn really exists, it really reached the wire, and the link was
            // never published — i.e. the redial is suspended inside the handshake right now.
            val preamble = theirs.incoming.first()
            assertAll(
                { assertTrue(preamble.isNotEmpty(), "the far end received the redial's greeting") },
                { assertTrue(p !in mesh.peers.value, "the handshake never completed, so $p is not in the roster") },
                { assertEquals(0, dialed.closeCalls, "nothing has closed the dialed conn yet") },
            )

            job.cancelAndJoin()

            assertTrue(
                dialed.closed.isCompleted,
                "a redial cancelled mid-handshake must close its dialed conn; the supervisor's own " +
                    "onFailure close is skipped because runCatchingCancellable rethrows the cancellation",
            )
        }

    /**
     * #3110. A peer that is still down refuses the dial, so [dial][superviseVoterReconnection] throws.
     * The loop must report it, back off and dial again. Before the fix the first throw ended the
     * supervisor and cancelled the scope it was launched on, which in production is the voter's own.
     */
    @Test
    fun aDialThatThrowsIsReportedAndRetriedAndLeavesTheOwnerAlive() =
        assertRedialsPast { IllegalStateException("connection refused") }

    /**
     * As above, for a dial whose own `withTimeout` expires. That throwable is a [CancellationException],
     * which would end this peer's redial silently, with the supervisor and its owner still looking alive.
     */
    @Test
    fun aDialThatMintsACancellationIsReportedAndRetried() =
        assertRedialsPast { CancellationException("the dial timed out inside the transport") }

    /** The step after the dial has the same hazard: the handshake can mint a cancellation of its own. */
    @Test
    fun anAdmitThatMintsACancellationIsReportedAndRetried() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val mesh = FakeMesh(
                self,
                initialPeers = setOf(p),
                addLinkFailure = { CancellationException("the handshake timed out inside the conn") },
            )
            val closes = atomic(0)
            val reported = atomic(0)
            val job = superviseVoterReconnection(
                mesh = mesh,
                dialTargets = setOf(p),
                dial = { peer -> FakeConnection(peer) { closes.incrementAndGet() } },
                backoff = backoff(),
                dialTimeout = 10.seconds,
                onDialFailure = { _, _ -> reported.incrementAndGet() },
            )
            runCurrent()

            mesh.drop(p)
            advanceTimeBy(5.seconds)
            runCurrent()

            assertAll(
                { assertTrue(mesh.addLinkCount >= 2, "the loop must redial, admits=${mesh.addLinkCount}") },
                { assertEquals(mesh.addLinkCount, reported.value, "every failed admit is reported") },
                { assertEquals(mesh.addLinkCount, closes.value, "and its dialed conn is closed") },
            )
            job.cancel()
        }

    /** An [Error] is not a failed dial. It must reach the owner rather than be retried for ever. */
    @Test
    fun anErrorFromADialStillReachesTheOwner() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val escaped = CompletableDeferred<Throwable>()
        val owner = CoroutineScope(
            StandardTestDispatcher(testScheduler) + Job() + CoroutineExceptionHandler { _, t -> escaped.complete(t) },
        )
        val dials = atomic(0)
        owner.superviseVoterReconnection(
            mesh = FakeMesh(self, initialPeers = emptySet()),
            dialTargets = setOf(p),
            dial = {
                dials.incrementAndGet()
                throw NotImplementedError("a bug, not a dead peer")
            },
            backoff = backoff(),
            dialTimeout = 10.seconds,
        )
        advanceTimeBy(5.seconds)
        runCurrent()

        assertAll(
            { assertEquals(1, dials.value, "an Error must not be retried") },
            { assertTrue(escaped.isCompleted, "the Error must reach the owner's handler") },
        )
    }

    /** The dials fail three times, then succeed: the loop must get there with its owner still running. */
    private fun assertRedialsPast(failure: () -> Exception): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val escaped = mutableListOf<Throwable>()
            val ownerJob = Job()
            val owner = CoroutineScope(
                StandardTestDispatcher(testScheduler) + ownerJob + CoroutineExceptionHandler { _, t -> escaped += t },
            )
            val mesh = FakeMesh(self, initialPeers = setOf(p))
            val dialTimes = mutableListOf<Long>()
            val reported = mutableListOf<Pair<PeerId, Throwable>>()
            val thrown = mutableListOf<Throwable>()
            owner.superviseVoterReconnection(
                mesh = mesh,
                dialTargets = setOf(p),
                dial = { peer ->
                    dialTimes += testScheduler.currentTime
                    if (dialTimes.size <= FAILED_DIALS) throw failure().also { thrown += it }
                    FakeConnection(peer)
                },
                backoff = backoff(),
                dialTimeout = 10.seconds,
                onDialFailure = { peer, t -> reported += peer to t },
            )
            runCurrent()

            mesh.drop(p)
            advanceTimeBy(10.seconds)
            runCurrent()

            assertAll(
                { assertEquals(FAILED_DIALS + 1, dialTimes.size, "three failed dials, then the one that lands") },
                { assertEquals(dialTimes.distinct(), dialTimes, "each retry must back off first") },
                { assertEquals(thrown.map { p to it.message }, reported.map { it.first to it.second.message }, "every failure is reported") },
                { assertTrue(p in mesh.peers.value, "the redial must bring $p back") },
                { assertTrue(ownerJob.isActive, "the owner must outlive a failed dial") },
                { assertEquals(emptyList(), escaped, "nothing may reach the owner's handler") },
            )
            ownerJob.cancel()
        }

    @Test
    fun neverDialsAPeerNotInDialTargets() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // Dial target is p (present the whole test); we drop a DIFFERENT peer q the supervisor ignores.
        val mesh = FakeMesh(self, initialPeers = setOf(p, q))
        val job = superviseVoterReconnection(
            mesh = mesh,
            dialTargets = setOf(p),
            dial = { peer -> FakeConnection(peer) },
            backoff = backoff(),
            dialTimeout = 10.seconds,
        )
        runCurrent()

        mesh.drop(q)
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(0, mesh.addLinkCount, "a non-dial-target drop must not trigger any dial")

        job.cancel()
    }
}

/** How many dials [VoterReconnectionSupervisorTest] fails before one succeeds. */
private const val FAILED_DIALS = 3

/**
 * A [Connection] that carries the [PeerId] it dials, so [FakeMesh.addLink] knows whom to republish.
 * [onClose] lets a test make the close itself misbehave (default: a clean close).
 */
private class FakeConnection(
    val peer: PeerId,
    private val onClose: suspend () -> Unit = {},
) : Connection {
    override val traits: LinkTraits = testLinkTraits()

    override suspend fun send(frame: ByteArray) = Unit
    override val incoming: Flow<ByteArray> = emptyFlow()
    override suspend fun close() = onClose()

    override suspend fun abort(): Unit = close()
}

/** Draws the same share of every delay, but for the [first]. */
private class Always(private val share: Double, first: Double = share) : Random() {
    private var next = first
    override fun nextBits(bitCount: Int): Int = error("only nextDouble is drawn")
    override fun nextDouble(): Double = next.also { next = share }
}

/**
 * A minimal [Mesh] whose `peers` set the test drives directly. Only [peers] and [addLink] carry
 * behaviour: [addLink] bumps an atomic counter and (when [republishOnAddLink]) puts the dialed peer
 * back into [peers] — modelling a successful redial healing the mesh. Every other member is an inert
 * stub. Shared state is atomicfu/`MutableStateFlow`-guarded so it is correct under a multi-threaded
 * dispatcher.
 */
private class FakeMesh(
    override val selfId: PeerId,
    initialPeers: Set<PeerId>,
    private val republishOnAddLink: Boolean = true,
    private val addLinkFailure: (() -> Exception)? = null,
    private val answer: (PeerId) -> AddedLink = { AddedLink.Stale(it) },
) : Mesh {
    private val _peers = MutableStateFlow(Roster(selfId, initialPeers))
    override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
    override val peers: StateFlow<Roster> = _peers.asStateFlow()

    private val _addLinkCount = atomic(0)
    val addLinkCount: Int get() = _addLinkCount.value

    override val state: StateFlow<SeamState> = MutableStateFlow<SeamState>(SeamState.Woven).asStateFlow()
    override val incoming: Flow<Swatch> = emptyFlow()
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>> =
        MutableStateFlow<Map<PeerId, Principal>>(emptyMap()).asStateFlow()
    private val _refused = MutableStateFlow(emptySet<PeerId>())
    override val refused: StateFlow<Set<PeerId>> = _refused.asStateFlow()

    fun drop(peer: PeerId) = _peers.update { Roster(selfId, it.others - peer) }

    fun refuse(peer: PeerId) = _refused.update { it + peer }

    /** Let [peer] go for its second stall in a row, as a mesh does. */
    fun dropAndRefuse(peer: PeerId) {
        refuse(peer)
        drop(peer)
    }

    fun letBackIn(peer: PeerId) = _refused.update { it - peer }

    override suspend fun addLink(conn: Connection, redialOf: PeerId?): AddedLink {
        _addLinkCount.incrementAndGet()
        addLinkFailure?.let { throw it() }
        val peer = (conn as FakeConnection).peer
        if (!republishOnAddLink) return answer(peer)
        _peers.update { Roster(selfId, it.others + peer) }
        return AddedLink.Live(peer)
    }

    override fun links(): List<LinkReport> = emptyList()

    override suspend fun broadcast(payload: ByteArray) = Unit
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) = Unit
    override suspend fun close(reason: CloseReason) = Unit

    override fun arrivedFrom(peer: PeerId): Long? = null
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
