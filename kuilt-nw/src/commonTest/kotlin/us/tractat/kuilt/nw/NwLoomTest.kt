package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [NwLoom.weave] behaviour when no peer is discoverable.
 *
 * Fix (#7): a dead weave must surface as an [NwUnreachableException] — a plain exception — NOT the
 * raw [kotlinx.coroutines.TimeoutCancellationException]. The old code rethrew the timeout, a
 * `CancellationException` subtype, so a caller wrapping `weave` in [runCatchingCancellable] saw it as
 * its OWN structured cancellation and rethrew — an unreachable fabric masqueraded as caller cancel.
 */
class NwLoomTest {

    private companion object {
        const val TYPE = "_kuilt._tcp"

        /** Bounded pump: run current-virtual-time tasks until [cond] or the cap. Never hangs. */
        fun TestScope.pumpUntil(maxPumps: Int = 500, cond: () -> Boolean): Boolean {
            repeat(maxPumps) {
                if (cond()) return true
                testScheduler.runCurrent()
            }
            return cond()
        }
    }

    /**
     * #1513 Part B: after a peer drops, [NwLoom]'s redial loop dials the still-discoverable endpoint again
     * and the seam re-weaves — end-to-end proof that redial reconnects. Two looms (both joiners; roles are
     * symmetric) converge over one radio; a path-loss grace expiry evicts the peer AND tears the link (so
     * BOTH seams re-form to Weaving), then each loom's redial dials the peer again and both return to Woven.
     * Asserts a *second* connect was issued (the redial) and the seam recovered to Woven.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun redialReconnectsAfterAPeerDropReturningTheSeamToWoven() = runTest(StandardTestDispatcher()) {
        val grace = 1.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "peer-B")
        val loomA = NwLoom(apiA, serviceType = TYPE, selfId = PeerId("peer-A"), random = Random(0), weaveTimeout = 10.seconds, wovenPathGrace = grace)
        val loomB = NwLoom(apiB, serviceType = TYPE, selfId = PeerId("peer-B"), random = Random(1), weaveTimeout = 10.seconds, wovenPathGrace = grace)

        var seamA: Seam? = null
        var seamB: Seam? = null
        // Weave concurrently so the pair can discover + dial each other while each awaits its first peer.
        launch(start = CoroutineStart.UNDISPATCHED) { seamA = loomA.join(InMemoryTag(sessionName = "lobby", peerKey = "peer-A")) }
        launch(start = CoroutineStart.UNDISPATCHED) { seamB = loomB.join(InMemoryTag(sessionName = "lobby", peerKey = "peer-B")) }
        assertTrue(
            pumpUntil { seamA?.peers?.value?.size == 2 && seamB?.peers?.value?.size == 2 },
            "both looms wove to 2 peers: A=${seamA?.peers?.value} B=${seamB?.peers?.value}",
        )
        val a = seamA!!
        val connectsBefore = apiA.connectCalls

        // Drop A's live link via a path-loss grace expiry. A's link to B is one of A's two handles
        // (conn-dev-0-0 / conn-dev-0-1 — the other was the dedup loser, already gone); flag both so the
        // live one arms. onGraceExpired evicts B (A re-forms Weaving) AND disconnects the link, so B
        // observes the close and re-forms too — both then redial.
        apiA.emitConnectionViability(NwConnectionId("conn-dev-0-0"), viable = false)
        apiA.emitConnectionViability(NwConnectionId("conn-dev-0-1"), viable = false)
        testScheduler.runCurrent()
        // Advance past the grace so the timer fires: the peer is evicted (both seams re-form to Weaving)
        // and each loom's redial loop dials the still-discoverable endpoint again, re-weaving to Woven.
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds + 1)
        assertTrue(pumpUntil { a.state.value is SeamState.Woven && a.peers.value.size == 2 }, "A redialed and re-wove to 2 peers (state=${a.state.value}, peers=${a.peers.value})")

        assertAll(
            { assertTrue(a.state.value is SeamState.Woven, "A recovered to Woven via redial — was ${a.state.value}") },
            { assertEquals(setOf(PeerId("peer-A"), PeerId("peer-B")), a.peers.value, "A regained B") },
            { assertTrue(apiA.connectCalls > connectsBefore, "A issued a redial connect (was $connectsBefore, now ${apiA.connectCalls})") },
        )
    }

    /**
     * #1513 review Fix 1: cancelling `weave` WHILE it awaits the first peer must stop the redial loop.
     * `weave` builds the seam on a parentless SupervisorJob scope, so the caller cancelling does NOT cancel
     * that scope — only `weave` closing the seam does. Before the fix, cancelling the "wait for a friend"
     * back-out (user leaves the lobby / a `withTimeout` wrapper fires) left the seam unreturned and
     * uncloseable, and its `RedialCoordinator` kept dialling every discovered endpoint at the backoff
     * ceiling forever. The catch-all cleanup closes the seam on ANY exit, cancelling the redial loops.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellingWeaveMidWaitStopsTheRedialLoop() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A")
        // A bare advertiser A can discover + dial but that never handshakes back — so A's redialer stays
        // active (its endpoint never settles) and `weave` blocks awaiting the first peer.
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "peer-B")
        apiB.startListening("peer-B", TYPE)
        val loomA = NwLoom(apiA, serviceType = TYPE, selfId = PeerId("peer-A"), random = Random(0), weaveTimeout = 100.seconds)

        val weaveJob = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loomA.join(InMemoryTag(sessionName = "lobby", peerKey = "peer-A")) }
        }
        assertTrue(pumpUntil { apiA.connectCalls >= 1 }, "A discovered B and its redial loop dialed")
        testScheduler.advanceTimeBy(2.seconds.inWholeMilliseconds) // let a couple of backoff redials happen
        pumpUntil(maxPumps = 50) { false }
        assertTrue(apiA.connectCalls >= 2, "the redial loop is actively re-dialing before cancel (was ${apiA.connectCalls})")

        // Cancel the weave mid-wait; the catch-all must close the seam so the redial loop stops.
        weaveJob.cancel()
        assertTrue(pumpUntil { weaveJob.isCompleted }, "weave coroutine unwound")
        val callsAtCancel = apiA.connectCalls

        // Advance well past several backoff ceilings: a leaked redial loop would keep dialing here.
        testScheduler.advanceTimeBy(30.seconds.inWholeMilliseconds)
        pumpUntil(maxPumps = 200) { false }
        assertEquals(callsAtCancel, apiA.connectCalls, "no further connects after cancel — the redial loop was cancelled with the seam")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun weaveWithNoPeerFailsWithNwUnreachableAndDoesNotCancelCaller() = runTest(StandardTestDispatcher()) {
        // A lone device on the radio: it advertises and browses but finds no endpoint, so the seam
        // never resolves a peer and the injected (short) weave timeout fires.
        val radio = FakeNwRadio()
        val loom = NwLoom(
            FakeNwApi(radio, deviceId = "solo", serviceName = "solo"),
            serviceType = TYPE,
            random = Random(0),
            weaveTimeout = 1.seconds,
        )

        // Model a real caller: wrap weave in runCatchingCancellable in a child coroutine, so we can
        // prove (a) it fails with NwUnreachableException and (b) the caller is NOT cancelled — the
        // exact regression the fix targets.
        var result: Result<Seam>? = null
        val caller = launch(start = CoroutineStart.UNDISPATCHED) {
            result = runCatchingCancellable { loom.weave(Rendezvous.New(Pattern("solo"))) }
        }
        // Bounded virtual-time advance past the weave timeout (never advanceUntilIdle()).
        testScheduler.advanceTimeBy(1_001)
        testScheduler.runCurrent()

        assertAll(
            { assertTrue(caller.isCompleted && !caller.isCancelled, "caller completed normally, not cancelled") },
            { assertTrue(result?.isFailure == true, "weave failed") },
            { assertIs<NwUnreachableException>(result?.exceptionOrNull(), "failure is NwUnreachableException, not a CancellationException") },
        )
    }

    /**
     * Self-discovery must not become a self-dial nor a self-ghost in the lobby (#1493).
     *
     * A device weaving [Rendezvous.Existing] advertises its own [NwLoom.selfId] as the Bonjour service
     * name and browses the same type, so real Bonjour/mDNS — and [FakeNwRadio] (#1485) — delivers it its
     * OWN endpoint. [NwLoom] must (a) NOT dial that self-endpoint (no self-connection is even attempted)
     * and (b) NOT surface it in [NwLoom.visiblePeers] — the "wait for a friend" roster must stay empty
     * until an actual peer appears. Identity is by advertised service name: for Existing the loom
     * advertised `serviceName == selfId.value`, and selfIds are distinct UUIDs, so only self carries it.
     *
     * A lone device reaches no OTHER peer, so `weave` times out (harmless here — we only assert the
     * pre-timeout self-handling); we cancel it after the observation window.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun existingRendezvousNeitherDialsNorRostersItsOwnEndpoint() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val selfId = PeerId("self-uuid-1493")
        val api = FakeNwApi(radio, deviceId = "solo", serviceName = "solo")
        val loom = NwLoom(
            api,
            serviceType = TYPE,
            selfId = selfId,
            random = Random(0),
            weaveTimeout = 1.seconds,
        )

        // Spy the device's connectionOpened flow: a self-dial would open a connection and surface here.
        // Subscribe (UNDISPATCHED) BEFORE weaving so no opened event is missed.
        val opened = mutableListOf<NwConnectionOpened>()
        val spy = launch(start = CoroutineStart.UNDISPATCHED) {
            api.connectionOpened.collect { opened += it }
        }

        val weave = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loom.join(InMemoryTag(sessionName = "sess", peerKey = "self-uuid-1493")) }
        }
        // Bounded advance: enough for discovery (and, on a broken impl, a self-dial) to occur; never advanceUntilIdle().
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()

        assertAll(
            { assertTrue(loom.visiblePeers.value.isEmpty(), "self-endpoint never retained in visiblePeers, was ${loom.visiblePeers.value}") },
            { assertTrue(opened.isEmpty(), "no self-dial: no connection opened, was $opened") },
        )

        spy.cancel()
        weave.cancel()
    }

    /**
     * Root #1 of #1660 / the #1502 blind spot: under [Rendezvous.New] a peer must NOT self-dial.
     *
     * The symmetric election lobby used to have every peer advertise `serviceName =
     * pattern.sessionName` — a value shared by all peers, NOT this peer's identity — while stable
     * per-peer identity rode in the Bonjour **TXT record** (Option A): the advertised [NwEndpoint.id]
     * was the peer's `PeerId`, distinct per peer. The pre-dial self-filter therefore had to fire on
     * [NwEndpoint.id] (== [NwLoom.selfId]) rather than on `serviceName` alone, because under a shared
     * `serviceName` an id-less filter can never recognise self: the loom dialled its own endpoint dozens
     * of times per session, caught only post-connect by the `NwSeam` guard — the AWDL-only symptom of
     * #1502. ADR-005 (#2416) has since made the advertised name per-peer as well, so both clauses of the
     * filter now agree here; the id clause is still the one that carries a divergent TXT id, and
     * this test keeps it honest.
     *
     * The harness models the TXT PeerId ([FakeNwApi] `peerId` → the emitted endpoint id), so this
     * collision is visible on the JVM. Against the pre-fix `serviceName`-keyed self-filter this test
     * FAILS (self is rostered AND self-dialled); with the id-keyed filter it passes. A lone device
     * reaches no OTHER peer, so `weave` times out (harmless — we only assert the pre-timeout self-handling).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun newRendezvousNeitherDialsNorRostersItsOwnEndpoint() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val selfId = PeerId("self-uuid-1502")
        // The per-peer stable identity (selfId) rides in the TXT record → it is the advertised endpoint
        // id (Option A), independently of what the Bonjour instance name happens to be.
        val api = FakeNwApi(radio, deviceId = "solo", serviceName = "solo", peerId = selfId.value)
        val loom = NwLoom(api, serviceType = TYPE, selfId = selfId, random = Random(0), weaveTimeout = 1.seconds)

        // Spy the device's connectionOpened flow: a self-dial would open a connection and surface here.
        val opened = mutableListOf<NwConnectionOpened>()
        val spy = launch(start = CoroutineStart.UNDISPATCHED) {
            api.connectionOpened.collect { opened += it }
        }

        // Rendezvous.New with a session name that is NOT this peer's identity — the shared-lobby case
        // a serviceName-keyed self-filter cannot distinguish self from a real peer.
        val weave = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loom.weave(Rendezvous.New(Pattern(sessionName = "shared-lobby"))) }
        }
        // Bounded advance: enough for discovery (and, on a broken impl, a self-dial) to occur; never advanceUntilIdle().
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()

        assertAll(
            { assertTrue(loom.visiblePeers.value.isEmpty(), "self-endpoint never rostered under Rendezvous.New, was ${loom.visiblePeers.value}") },
            { assertTrue(opened.isEmpty(), "no self-dial under Rendezvous.New, was $opened") },
        )

        spy.cancel()
        weave.cancel()
    }

    /**
     * Regression for the JVM↔native-bridge divergence (#1539) the #1660-root-1 review caught: the
     * advertised TXT [NwEndpoint.id] and the [NwLoom.selfId] the filter compares against can be DISTINCT
     * UUIDs. On the bridge before #3954 the loom defaulted its `selfId` while the dylib's `RealNwApi`
     * published its OWN, and an older bridge build still does, so under [Rendezvous.Existing] self's own
     * advertisement arrives as
     * `(id = dylib-selfId, serviceName = loom-selfId)`. An id-ONLY self-filter misses it — reintroducing
     * the #1502 self-dial on the bridge — because `id != loom-selfId`. The self-filter must therefore
     * also match on `serviceName == selfId` (a safe backstop: under Existing the loom advertises
     * `serviceName = selfId.value`, and a real peer never advertises OUR selfId).
     *
     * This models the divergence directly: `peerId` (the TXT id) is a DIFFERENT value from the loom's
     * `selfId`, while the Existing weave advertises `serviceName = selfId.value`. Against an id-only
     * filter this FAILS (self rostered AND self-dialled); with the id-OR-serviceName filter it passes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun existingRendezvousFiltersSelfWhenTheTxtIdDivergesFromSelfId() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val selfId = PeerId("loom-self-1539")
        // The advertiser (bridge dylib) publishes a TXT PeerId that is NOT the loom's selfId — the two
        // defaulted to independent UUIDs across the JNI ABI before #3954, and still do on an older build. Under Existing
        // the loom still advertises serviceName = selfId.value, so the emitted self-endpoint is
        // (id = "dylib-self-divergent", serviceName = "loom-self-1539").
        val api = FakeNwApi(radio, deviceId = "solo", serviceName = "solo", peerId = "dylib-self-divergent")
        val loom = NwLoom(api, serviceType = TYPE, selfId = selfId, random = Random(0), weaveTimeout = 1.seconds)

        val opened = mutableListOf<NwConnectionOpened>()
        val spy = launch(start = CoroutineStart.UNDISPATCHED) {
            api.connectionOpened.collect { opened += it }
        }

        val weave = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loom.join(InMemoryTag(sessionName = "sess", peerKey = selfId.value)) }
        }
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()

        assertAll(
            { assertTrue(loom.visiblePeers.value.isEmpty(), "self-endpoint never rostered when TXT id diverges from selfId, was ${loom.visiblePeers.value}") },
            { assertTrue(opened.isEmpty(), "no self-dial when TXT id diverges from selfId, was $opened") },
        )

        spy.cancel()
        weave.cancel()
    }

    /**
     * #1447 item 2: [NwLoom.visiblePeers] must PRUNE a departed endpoint, not accumulate ghosts.
     *
     * Before the fix the roster only ever grew (`onDiscovered` added on `endpointFound`, nothing removed),
     * so a peer that stopped advertising lingered forever — a latent footgun for any lobby view reading it.
     * Here A discovers B into [NwLoom.visiblePeers]; when B stops advertising, A's browser reports the
     * removal ([NwApi.endpointLost]) and the ghost is pruned. B runs no loom, so A never handshakes and
     * `weave` blocks awaiting a peer — we only assert the discovery roster, then cancel.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun visiblePeersPrunesAnEndpointThatDeparts() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "peer-B")
        val loomA = NwLoom(apiA, serviceType = TYPE, selfId = PeerId("peer-A"), random = Random(0), weaveTimeout = 100.seconds)

        // A weaves (advertise + browse). B advertises so A discovers it; B runs no loom, so A never
        // handshakes and `weave` blocks awaiting a peer — we only care about the discovery roster here.
        val weave = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loomA.join(InMemoryTag(sessionName = "lobby", peerKey = "peer-A")) }
        }
        apiB.startListening("peer-B", TYPE)
        // No TXT peerId ⇒ the discovered endpoint id derives from the advertised serviceName (#1502).
        val bEndpoint = NwEndpoint(id = "peer-B", serviceName = "peer-B")
        assertTrue(
            pumpUntil { bEndpoint in loomA.visiblePeers.value },
            "A discovered B into visiblePeers, was ${loomA.visiblePeers.value}",
        )

        // B departs (stops advertising) → A's browser reports the removal → the ghost is pruned.
        apiB.stopListening()
        assertTrue(
            pumpUntil { bEndpoint !in loomA.visiblePeers.value },
            "B pruned from visiblePeers on departure, was ${loomA.visiblePeers.value}",
        )

        weave.cancel()
    }

    /**
     * #2416 / ADR-005: two peers weaving ONE [Rendezvous.New] session must advertise DISTINCT Bonjour
     * instance names.
     *
     * The browse result identifies a peer by its TXT `PeerId`, but the DIAL goes to the instance NAME,
     * which mDNS re-resolves at connect time. While two devices held the same name, resolving it could
     * land on either — so a dial armed for peer X reached peer Y, or self. On hardware that read as two
     * phones 30 cm apart, mutually discovered at -27 dBm, that could never form a session.
     *
     * Drives [NwLoom.weave] on both looms, so it pins the production naming decision rather than a helper.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun newRendezvousGivesEveryPeerItsOwnInstanceName() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val idA = PeerId("peer-a-2416")
        val idB = PeerId("peer-b-2416")
        val apiA = FakeNwApi(radio, deviceId = "dev-a", serviceName = "unused", peerId = idA.value)
        val apiB = FakeNwApi(radio, deviceId = "dev-b", serviceName = "unused", peerId = idB.value)
        val loomA = NwLoom(apiA, serviceType = TYPE, selfId = idA, random = Random(0), weaveTimeout = 5.seconds)
        val loomB = NwLoom(apiB, serviceType = TYPE, selfId = idB, random = Random(1), weaveTimeout = 5.seconds)

        // A's browser sees BOTH adverts (the radio returns self too, #1485).
        val seen = mutableListOf<NwEndpoint>()
        val spy = launch(start = CoroutineStart.UNDISPATCHED) { apiA.endpointFound.collect { seen += it } }

        val weaveA = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loomA.weave(Rendezvous.New(Pattern(sessionName = "quickplay"))) }
        }
        val weaveB = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loomB.weave(Rendezvous.New(Pattern(sessionName = "quickplay"))) }
        }
        repeat(20) { testScheduler.advanceTimeBy(100); testScheduler.runCurrent() }
        // Every advert has been delivered; unwind the collector and any still-awaiting weave so the
        // assertion below is the only thing that can end this test.
        spy.cancel()
        weaveA.cancel()
        weaveB.cancel()

        val names = seen.map { it.serviceName }.toSet()
        assertEquals(
            setOf(idA.value, idB.value),
            names,
            "each peer must advertise its own PeerId as the instance name; a shared name makes the " +
                "dial target ambiguous because mDNS re-resolves it at connect time",
        )
    }
}
