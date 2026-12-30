@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler.advanceTimeBy for the #1478 grace-timer tests

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FrameOverflow
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * TCK for [NwSeam]: N `NwSeam`s over ONE [FakeNwRadio], forming a full mesh by direct
 * dialling (the seam does not auto-dial — that is `NwLoom`'s job in Task 2.7, so the
 * test dials every endpoint itself). Runs under `runTest`'s virtual clock: distinct
 * per-node [PeerId]s (lexicographically ordered so the dedup tiebreak is deterministic),
 * seam coroutines on [TestScope.backgroundScope], and BOUNDED pumping only — never
 * `advanceUntilIdle()`.
 */
class NwSeamTest {

    private class Device(val peerId: PeerId, val api: FakeNwApi, val seam: NwSeam) {
        val received = mutableListOf<Swatch>()
    }

    private companion object {
        const val TYPE = "_kuilt._tcp"

        /** [DeliveryPolicy.Reliable] has room for 256. */
        const val MORE_THAN_AN_INBOX = 300

        /**
         * Bounded pump until [read] STOPS MOVING for [stableFor] consecutive pumps; returns the
         * settled value. Never hangs (capped at [maxPumps]).
         *
         * Deliberately quiesces rather than waiting for an expected value: a wait keyed to the
         * number the caller is about to assert makes its failing arm an uninformative timeout,
         * whereas this returns whatever the mesh actually settled on and lets `assertEquals` print
         * both sides. Advances no virtual time — `runCurrent` only drains the current instant — so
         * what it observes is the settled handshake state, not a later timer's doing.
         */
        fun TestScope.pumpUntilStable(stableFor: Int = 5, maxPumps: Int = 500, read: () -> Int): Int {
            var last = read()
            var stable = 0
            repeat(maxPumps) {
                testScheduler.runCurrent()
                val now = read()
                if (now == last) {
                    stable += 1
                    if (stable >= stableFor) return now
                } else {
                    stable = 0
                    last = now
                }
            }
            return read()
        }
    }

    /** Endpoint the radio maps back to device `dev-<i>` (see FakeNwRadio's `ep-<deviceId>`). */
    private fun endpointFor(i: Int) = NwEndpoint(id = "ep-dev-$i", serviceName = "svc-$i")

    /** All radios off (airplane mode) — the device path the #1618 Track A self-loss hook keys on. */
    private fun airplaneDown() = NwPathState(
        status = NwPathStatus.Unsatisfied,
        interfaces = emptySet(),
        isExpensive = false,
        isConstrained = false,
        unsatisfiedReason = NwUnsatisfiedReason.NotAvailable,
    )

    /** A satisfied peer-to-peer Wi-Fi path — the recovery the false-positive-safety test drives. */
    private fun wifiUp() = NwPathState(
        status = NwPathStatus.Satisfied,
        interfaces = setOf(NwInterfaceType.WifiDirect),
        isExpensive = false,
        isConstrained = false,
        unsatisfiedReason = null,
    )

    /**
     * Build an N-node full mesh over one radio and wait for every node's `peers` to converge to
     * all N ids. Each unordered pair is dialled from BOTH ends (a double-dial), so dedup runs.
     *
     * [radio] is supplied only by the tests that need to read the switchboard's link accounting
     * afterwards ([FakeNwRadio.liveLinkCount] / [FakeNwRadio.openedLinkCount]); every other caller
     * takes a fresh one. Exactly `n * (n - 1)` dials are issued here and the seam itself never
     * dials, so `openedLinkCount` is a closed-form receipt that the double-dial happened.
     */
    private fun TestScope.buildMesh(
        n: Int,
        policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        radio: FakeNwRadio = FakeNwRadio(),
    ): List<Device> {
        val devices = (0 until n).map { i ->
            val api = FakeNwApi(radio, deviceId = "dev-$i", serviceName = "svc-$i")
            // Each seam gets its OWN scope so one seam's teardown doesn't cancel the others. A
            // per-node SEEDED Random gives distinct nonces so the canonical-nonce dedup is deterministic.
            Device(PeerId("peer-$i"), api, NwSeam(PeerId("peer-$i"), api, seamScope(), Random(i.toLong()), policy))
        }
        // Single-collection: collect each seam's incoming exactly once — into backgroundScope
        // (NOT the seam's own scope), so the collector can only terminate because spool.close()
        // completed incoming, never because the seam cancelled its scope.
        for (d in devices) {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                d.seam.incoming.collect { d.received += it }
            }
        }
        testScheduler.runCurrent()
        // Full-mesh direct dial: every ordered (i, j) dials → both ends of each pair dial (double-dial).
        for (i in devices.indices) {
            for (j in devices.indices) {
                if (i != j) {
                    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        devices[i].api.connect(endpointFor(j))
                    }
                }
            }
        }
        assertTrue(
            pumpUntil { devices.all { it.seam.peers.value.size == n } },
            "mesh did not converge to $n peers: ${devices.map { it.peerId to it.seam.peers.value }}",
        )
        return devices
    }

    @Test
    fun broadcastReachesEveryPeerAttributedToTheSender() = nwTest {
        val (a, b, c) = buildMesh(3)
        a.seam.broadcast("hello".encodeToByteArray())
        pumpUntil { b.received.isNotEmpty() && c.received.isNotEmpty() }

        assertAll(
            { assertEquals(1, b.received.size, "B receives exactly one frame") },
            { assertEquals(1, c.received.size, "C receives exactly one frame") },
            { assertEquals("hello", b.received.single().decodeToString()) },
            { assertEquals("hello", c.received.single().decodeToString()) },
            // Direct-mesh delivery: sender is A itself, not a relay/hub id.
            { assertEquals(a.peerId, b.received.single().sender, "B sees A as sender") },
            { assertEquals(a.peerId, c.received.single().sender, "C sees A as sender") },
        )
    }

    @Test
    fun sendToDeliversToTheAddressedPeerOnly() = nwTest {
        val (a, b, c) = buildMesh(3)
        a.seam.sendTo(c.peerId, "direct".encodeToByteArray())
        pumpUntil { c.received.isNotEmpty() }

        assertAll(
            { assertEquals(1, c.received.size, "C receives the directed frame") },
            { assertEquals("direct", c.received.single().decodeToString()) },
            { assertEquals(a.peerId, c.received.single().sender, "C sees A as sender") },
            { assertEquals(0, b.received.size, "B does NOT receive a directed A→C frame") },
        )
    }

    /** The far end hangs up in good order, and the app here has read none of what it sent. It is gone all the same (#4913). */
    @Test
    fun aPeerThatHangsUpLeavesAlthoughTheAppHasNoRoomForItsFrames() = nwTest {
        val radio = FakeNwRadio()
        val (here, far) = (0..1).map { i ->
            val api = FakeNwApi(radio, deviceId = "dev-$i", serviceName = "svc-$i")
            Device(PeerId("peer-$i"), api, NwSeam(PeerId("peer-$i"), api, seamScope(), Random(i.toLong())))
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { far.api.connect(endpointFor(0)) }
        val met = pumpUntil { here.seam.peers.value.size == 2 && far.seam.peers.value.size == 2 }
        repeat(MORE_THAN_AN_INBOX) { far.seam.broadcast(byteArrayOf(it.toByte())) }
        pumpUntilStable { radio.liveLinkCount }
        far.seam.close()
        pumpUntil { here.seam.peers.value.size == 1 }
        val alone = here.seam.peers.value
        val state = here.seam.state.value
        backgroundScope.launch { here.seam.incoming.collect { here.received += it } }
        pumpUntil { here.received.size == MORE_THAN_AN_INBOX }
        assertAll(
            { assertTrue(met, "rig: they met") },
            { assertEquals(setOf(here.peerId), alone) },
            { assertEquals(SeamState.Weaving, state) },
            { assertEquals(List(MORE_THAN_AN_INBOX) { it.toByte() }, here.received.map { it.byteAt(0) }, "and the app gets them all") },
        )
    }

    @Test
    fun sendToAbsentPeerThrowsPeerNotConnected() = nwTest {
        val (a, _, _) = buildMesh(3)
        assertFailsWith<PeerNotConnected> {
            a.seam.sendTo(PeerId("peer-absent"), "nope".encodeToByteArray())
        }
    }

    @Test
    fun doubleDialCollapsesToOneConnectionWithExactlyOnceDelivery() = nwTest {
        // A 2-node mesh double-dials (A→B and B→A). Dedup must keep exactly ONE connection so
        // a broadcast is delivered exactly once — not duplicated over both underlying links.
        //
        // #2390: until this test read [FakeNwRadio.liveLinkCount] it proved only the exactly-once
        // half of its own name. Delivery cannot see the collapse: broadcast/sendTo use one
        // link to each peer, so a duplicate link the mesh FAILED to close
        // carries no frames — it is a wasted socket, not a duplicating one — and `peers` is a Set,
        // which a second link cannot change either. A seam that kept both left every other test
        // in this module green.
        val radio = FakeNwRadio()
        val (a, b) = buildMesh(2, radio = radio)

        a.seam.broadcast("a-says".encodeToByteArray())
        b.seam.broadcast("b-says".encodeToByteArray())
        pumpUntil { a.received.isNotEmpty() && b.received.isNotEmpty() }
        val liveLinks = pumpUntilStable { radio.liveLinkCount }

        assertAll(
            // The rig fired: BOTH ends dialled, so the pair really did produce two links for dedup
            // to choose between. Without this the live-link assertion below would be satisfied by a
            // mesh that never double-dialled at all.
            { assertEquals(2, radio.openedLinkCount, "the one pair was dialled from both ends") },
            { assertEquals(1, liveLinks, "dedup disconnected the loser, leaving one live link") },
            { assertEquals(setOf(a.peerId, b.peerId), a.seam.peers.value) },
            { assertEquals(setOf(a.peerId, b.peerId), b.seam.peers.value) },
            // Exactly-once each way over the single surviving connection.
            { assertEquals(1, b.received.size, "B received A's broadcast exactly once") },
            { assertEquals("a-says", b.received.single().decodeToString()) },
            { assertEquals(a.peerId, b.received.single().sender) },
            { assertEquals(1, a.received.size, "A received B's broadcast exactly once") },
            { assertEquals("b-says", a.received.single().decodeToString()) },
            { assertEquals(b.peerId, a.received.single().sender) },
        )
    }

    @Test
    fun everyMeshSizeSettlesAtExactlyOneLiveLinkPerPeerPair() = nwTest {
        // The #2390 property at the sizes that can distinguish it. A 2-node mesh alone cannot: it
        // settles at 1 link, and `n - 1`, `n / 2` and the constant 1 all yield 1 there too, so a
        // wrong formula reads as correct. Sweeping n = 2, 3, 4 pins the count to 1, 3, 6 — the
        // quadratic n*(n-1)/2 and nothing else of lower degree — and at n = 4 the deduped and
        // un-deduped counts are 6 against 12 rather than 1 against 2.
        //
        // Each size is measured on its OWN radio, so the counters describe that mesh only.
        val observed = (2..4).map { n ->
            val radio = FakeNwRadio()
            buildMesh(n, radio = radio)
            Triple(n, pumpUntilStable { radio.liveLinkCount }, radio.openedLinkCount)
        }

        assertAll(
            *observed.flatMap { (n, live, opened) ->
                val pairs = n * (n - 1) / 2
                listOf(
                    // Rig receipt per size: every unordered pair was dialled from both ends, so
                    // twice the settled count was opened. A mesh whose links all survived would
                    // report `live == opened`; one that never double-dialled, `opened == pairs`.
                    { assertEquals(2 * pairs, opened, "n=$n: every one of $pairs pairs double-dialled") },
                    { assertEquals(pairs, live, "n=$n: settles at one live link per pair") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun everyNodePeersConvergesToAllIds() = nwTest {
        val devices = buildMesh(4)
        val allIds = devices.map { it.peerId }.toSet()
        assertAll(
            *devices.map { d ->
                { assertEquals(allIds, d.seam.peers.value, "${d.peerId} converged to all ids") }
            }.toTypedArray(),
        )
    }

    @Test
    fun closeDrivesTornAndCollapsesPeers() = nwTest {
        val (a, _, _) = buildMesh(3)
        a.seam.close()
        pumpUntil { a.seam.state.value is SeamState.Torn }

        assertAll(
            { assertEquals(SeamState.Torn(CloseReason.Normal), a.seam.state.value, "A is Torn(Normal)") },
            { assertEquals(setOf(a.peerId), a.seam.peers.value, "A's peers collapse to {A}") },
        )
    }

    @Test
    fun closeStopsAdvertisingAndBrowsing() = nwTest {
        // #1419 (I3): NwSeam owns the close lifecycle and holds the NwApi that NwLoom.weave started
        // advertising/browsing on — so close() MUST stop the advertiser and the browser. On a real device
        // an un-stopped NWListener/NWBrowser keeps the Bonjour advertiser + AWDL up and retains RealNwApi
        // via the ObjC block captures. Assert close() invokes stopListening/stopBrowsing exactly once.
        val (a, _, _) = buildMesh(3)
        a.seam.close()
        pumpUntil { a.seam.state.value is SeamState.Torn }

        assertAll(
            { assertEquals(1, a.api.stopListeningCalls, "close() stops advertising exactly once") },
            { assertEquals(1, a.api.stopBrowsingCalls, "close() stops browsing exactly once") },
        )
    }

    @Test
    fun closeConcurrentWithARemoteDepartureAlwaysEndsTornNeverReformsToWeaving() = nwTest {
        // #1513 review Fix 2: latchTorn writes _state=Torn UNDER the seam lock, so a concurrent locked
        // eviction (evictPeerLocked's Woven→Weaving reform) can never clobber terminal Torn back to Weaving.
        // A single-thread test dispatcher can't reproduce the true multi-threaded window, but this asserts
        // the observable invariant across the interleavings the scheduler produces: A's own close() issued
        // together with B's departure (which drives A's eviction/reform path) must ALWAYS end Torn — never
        // a re-formed Weaving with incoming already completed.
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        apiB.connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // Issue A's close and B's departure "together": B's close delivers connectionClosed to A (the
        // eviction→reform path) while A tears itself. Whichever the scheduler runs first, A must end Torn —
        // close-first: the eviction sees closed=true and is a no-op; evict-first: latchTorn's under-lock
        // Torn write follows the Weaving write; a post-Torn writer reads Torn (not Woven) and makes no flip.
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.close() }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.close() }
        assertTrue(pumpUntil { seamA.state.value is SeamState.Torn }, "A latched Torn")
        pumpUntil(steps = 100) { false } // let any (wrong) reform-to-Weaving surface

        assertAll(
            { assertTrue(seamA.state.value is SeamState.Torn, "A stays Torn — a concurrent eviction never un-tears it to Weaving (was ${seamA.state.value})") },
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
        )
    }

    @Test
    fun incomingCompletesOnClose() = nwTest {
        // Per-seam scopes: closing seamA cancels only ITS scope, not the collector below. So the
        // collector can only terminate because spool.close() completed incoming — proving the
        // completion contract, not that a shared scope was cancelled out from under it.
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        var completed = false
        // Collector lives in backgroundScope (a scope seamA does NOT cancel); it sets `completed`
        // only AFTER collect returns NORMALLY, so the flag distinguishes completion from cancellation.
        val collectJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            completed = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        pumpUntil { seamA.peers.value.size == 2 }

        seamA.close()
        pumpUntil { completed }
        assertAll(
            { assertTrue(completed, "A.incoming completed (collect returned) when the seam tore") },
            { assertTrue(collectJob.isCompleted && !collectJob.isCancelled, "completed NORMALLY, not by cancellation") },
        )
    }

    @Test
    fun selfConnectionIsDroppedAndSelfNeverJoinsTheRoster() = nwTest {
        // #1466 root cause. Real Bonjour returns a device's OWN advertisement to its own browser — and
        // in the election mesh both peers advertise the SAME Rendezvous.New service name, so NwLoom
        // discovers self and dials it. (FakeNwRadio omits self from discovery, which is exactly why this
        // shipped uncaught — so we drive the self-dial explicitly here.) NwSeam MUST NOT register that
        // self-connection: registering self puts selfId in the roster, and when the self-link
        // later fails, the seam lets self go — dropping this peer from its OWN roster with no
        // Torn (peers → [otherPeer], state stays Woven), silently wedging every consumer keying on
        // peers/host. The self-link must be dropped: self stays alone, no remote resolves.
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val self = PeerId("peer-self")
        val seam = NwSeam(self, api, seamScope(), Random(0))
        testScheduler.runCurrent()

        api.connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0")) // dev-0 dials its OWN endpoint
        repeat(50) { testScheduler.runCurrent() } // let the self-hello exchange settle

        assertAll(
            { assertEquals(setOf(self), seam.peers.value, "self must never join its own roster as a remote") },
            {
                assertTrue(
                    seam.state.value is SeamState.Weaving,
                    "no real remote resolved → still Weaving (pre-fix wrongly resolved self and went Woven)",
                )
            },
        )
    }

    @Test
    fun aMisresolvedDialNeverMarksTheDialledPeersEndpointAsSelf() = nwTest {
        // #2416, observed on hardware 2026-08-15 (two iPhone 17 Pro, kuilt 0.7.0-dev.1248). Under
        // Rendezvous.New identity comes from the TXT PeerId but the DIAL goes to a shared Bonjour name
        // that mDNS re-resolves at connect time — so a dial armed FOR a real peer can land on the local
        // device. The self-connection guard correctly drops that link (its `remoteId == selfId` operand
        // is the id the far end asserts in its own hello, so it cannot false-positive). What it must NOT
        // do is record the DIALLED endpoint id as a self endpoint: here that id is the REAL peer's.
        //
        // Why that is fatal rather than untidy: selfEndpointIds feeds settledEndpoints, and
        // NwLoom.redialLoop parks on a settled endpoint (`settledEndpoints.first { id !in it }`) until it
        // un-settles — but selfEndpointIds is cleared ONLY on full seam teardown, never per entry. So
        // poisoning the real peer's id blacklists that peer for the seam's whole lifetime, turning a
        // one-shot mDNS race into permanent formation failure. On hardware this read as "the two phones
        // never saw each other" with a perfectly healthy radio at -27 dBm.
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val self = PeerId("peer-self")
        val seam = NwSeam(self, api, seamScope(), Random(0))
        testScheduler.runCurrent()

        // The id the browse result carried — the REAL peer's TXT PeerId, not this device's endpoint.
        val realPeerEndpointId = "peer-remote"
        radio.injectDialLandingOnSelf("dev-0", realPeerEndpointId, identityResolved = true)
        repeat(50) { testScheduler.runCurrent() }

        assertAll(
            { assertEquals(setOf(self), seam.peers.value, "self must never join its own roster as a remote") },
            {
                assertFalse(
                    realPeerEndpointId in seam.settledEndpoints.value,
                    "the dialled REAL peer's endpoint was marked settled-as-self — NwLoom.redialLoop then " +
                        "parks on it forever (selfEndpointIds is never pruned), starving reconnection to " +
                        "that peer for the seam's lifetime",
                )
            },
        )
    }

    @Test
    fun aGenuineSelfDialStillSettlesSoTheLoomStopsRedialingIt() = nwTest {
        // POSITIVE CONTROL for the #2416 guard above. That fix narrows WHEN a self-resolved connection
        // settles its dialled endpoint, and before it no test pinned the settling at all — the only other
        // `settledEndpoints` assertions in this file concern a PEER's endpoint (#1513 departure). An
        // un-pinned branch is how the poisoning shipped, so both surviving settle-cases are pinned here.
        //
        // Settling must still happen when the dialled endpoint CAN be ours, in both provenances:
        //  - identityResolved=true  and id == selfId  → our own TXT-resolved advertisement.
        //  - identityResolved=false                   → the fallback id is the serviceName, which under
        //    Rendezvous.New is the shared name and may be ours (#1709). Safe to settle: the key is a name,
        //    not a peer identity, so a later resolved sighting arms a fresh redialer under a different key.
        // Without this, NwLoom.redialLoop would spin on its own advertisement forever (#1513).
        val self = PeerId("peer-self")

        val txtRadio = FakeNwRadio()
        val txtApi = FakeNwApi(txtRadio, deviceId = "dev-0", serviceName = "svc-0")
        val txtSeam = NwSeam(self, txtApi, seamScope(), Random(0))
        testScheduler.runCurrent()
        txtRadio.injectDialLandingOnSelf("dev-0", self.value, identityResolved = true)
        repeat(50) { testScheduler.runCurrent() }

        val fallbackRadio = FakeNwRadio()
        val fallbackApi = FakeNwApi(fallbackRadio, deviceId = "dev-0", serviceName = "svc-0")
        val fallbackSeam = NwSeam(self, fallbackApi, seamScope(), Random(0))
        testScheduler.runCurrent()
        fallbackRadio.injectDialLandingOnSelf("dev-0", "shared-session-name", identityResolved = false)
        repeat(50) { testScheduler.runCurrent() }

        assertAll(
            {
                assertTrue(
                    self.value in txtSeam.settledEndpoints.value,
                    "our OWN TXT-resolved endpoint must settle, or NwLoom redials its own advertisement forever",
                )
            },
            {
                assertTrue(
                    "shared-session-name" in fallbackSeam.settledEndpoints.value,
                    "an unresolved fallback id must still settle (#1709) — it is a name key, not a peer identity",
                )
            },
            { assertEquals(setOf(self), txtSeam.peers.value, "self never joins its own roster") },
            { assertEquals(setOf(self), fallbackSeam.peers.value, "self never joins its own roster") },
        )
    }

    @Test
    fun sendFailureOnLastPeerReformsToWeavingNotTorn() = nwTest {
        // #1513: a send failure that evicts the LAST remote re-forms the seam to Weaving (recoverable) —
        // NOT Torn — and keeps incoming OPEN, so NwLoom can redial. (Pre-#1513 this tore to
        // Torn(RemoteRequested) and completed incoming.)
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        var completed = false
        val collectJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            completed = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        pumpUntil { seamA.peers.value.size == 2 }

        // Make A's next send fail → the single remote is evicted via the send-failure path.
        apiA.failSend = true
        seamA.broadcast("boom".encodeToByteArray())
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "A evicted B via send failure")
        pumpUntil(steps = 50) { false } // give a wrong Torn/incoming-completion a chance to surface

        assertAll(
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-forms to Weaving, NOT Torn — was ${seamA.state.value}") },
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
            { assertTrue(!completed && !collectJob.isCompleted, "A.incoming stays OPEN after a send-failure eviction") },
        )
    }

    @Test
    fun aSendOntoALinkTheRemoteAlreadyDestroyedEvictsThePeer() = nwTest {
        // #2455, the REACTION half. The field shape behind #2425: the remote destroyed its end of the link
        // and no close ever reached this side, so the seam still holds the connection and writes the next
        // frame onto it. That write must fail, and the failure must EVICT — not merely be raised.
        //
        // Distinct from `sendFailureOnLastPeerReformsToWeavingNotTorn` above, which reaches the same eviction
        // through `FakeNwApi.failSend` — a flag that fails EVERY send regardless of which handle it names,
        // and which therefore cannot tell "the fabric reports a dead handle" from "the fabric was told to
        // break". Here nothing is rigged to fail: the link is genuinely gone, and the send discovers it.
        // That is the case `RealNwApi` could not reach at all before #2455 (it logged the dead id at debug
        // and returned), which is why this test needs `NwSendFailurePathTest` beside it — this one proves
        // the seam evicts when the fabric reports; that one proves the fabric reports.
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        var aIncomingCompleted = false
        val aCollect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            aIncomingCompleted = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // B's end of the link is destroyed and NOTHING is delivered to A — no close event, no Closed STATE.
        radio.severLinksSilently("dev-1")
        // Rig check: A must still believe B is present, or the eviction below would have a second possible
        // cause (the close/STATE routes) and this test would pass without the send path ever running.
        pumpUntil(steps = 50) { false } // let any other teardown route this sever might trip surface first
        assertEquals(
            setOf(PeerId("peer-0"), PeerId("peer-1")),
            seamA.peers.value,
            "rig check: a silent sever must leave A holding B — otherwise some other route is doing the eviction",
        )

        assertFailsWith<PeerNotConnected> { seamA.sendTo(PeerId("peer-1"), "onto-a-dead-connection".encodeToByteArray()) }

        assertTrue(
            pumpUntil { seamA.peers.value == setOf(seamA.selfId) },
            "A must evict B once the send onto the destroyed link fails — was ${seamA.peers.value}",
        )
        pumpUntil(steps = 50) { false } // give a wrong Torn / incoming-completion a chance to surface
        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "a last-remote send-failure eviction re-forms to Weaving, not Torn — was ${seamA.state.value}") },
            { assertTrue(!aIncomingCompleted && !aCollect.isCompleted, "A.incoming stays OPEN so NwLoom can redial") },
            {
                assertEquals(
                    setOf(PeerId("peer-0"), PeerId("peer-1")),
                    seamB.peers.value,
                    "B is untouched — the sever is one-sided, so the eviction is A's own send discovering the loss",
                )
            },
        )
    }

    @Test
    fun remotePeerDepartureCollapsesPeersAndReformsToWeavingNotTorn() = nwTest {
        // #1513 policy: a peer loss is RECOVERABLE, not terminal. A 2-node mesh forms (A.peers == {A,B},
        // Woven). B departs — its close() disconnects B's connections, so the radio delivers
        // connectionClosed to A's surviving link. A must remove B (peers → {A}) and RE-FORM
        // Woven→Weaving — NOT latch Torn — keeping incoming OPEN so NwLoom can redial and rejoin.
        // (Pre-#1513 this latched Torn(RemoteRequested); reverting evictPeerLocked's reform makes this fail.)
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        var aIncomingCompleted = false
        val aCollect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            aIncomingCompleted = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        apiB.connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // B departs: closing B disconnects B's links; the radio delivers connectionClosed to A.
        seamB.close()
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "A evicted B, peers collapse to {A}")
        // Give any (wrongly) latched Torn / incoming completion a chance to surface — must NOT happen.
        pumpUntil(steps = 50) { false }

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-forms to Weaving (recoverable), NOT Torn — was ${seamA.state.value}") },
            { assertTrue(!aIncomingCompleted && !aCollect.isCompleted, "A.incoming stays OPEN — a reforming seam does not complete incoming") },
        )
    }

    @Test
    fun pathLossThatRecoversWithinGraceKeepsThePeerAndDoesNotTear() = nwTest {
        // #1478: a Network.framework connection that loses its path goes ready→waiting (NOT failed),
        // firing NO close. NwSeam arms a grace timer on viable=false; if the path recovers (viable=true)
        // before the grace expires, the timer is cancelled and the peer STAYS — no tear.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1")) // A dials → A's handle is conn-dev-0-0
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // Path lost on A's live link to B. Advance to JUST before the grace expiry, then recover.
        apiA.emitConnectionViability(NwConnectionId("conn-dev-0-0"), viable = false)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds - 1)
        testScheduler.runCurrent()
        apiA.emitConnectionViability(NwConnectionId("conn-dev-0-0"), viable = true)
        testScheduler.runCurrent()
        // Advance well PAST the original expiry: proves the timer was cancelled, not merely deferred.
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds * 2)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(setOf(seamA.selfId, PeerId("peer-1")), seamA.peers.value, "B stays in A's peers") },
            { assertTrue(seamA.state.value is SeamState.Woven, "A stays Woven — the recovered path did not tear") },
        )
    }

    @Test
    fun pathLossThatExhaustsGraceReformsToWeavingNotTorn() = nwTest {
        // #1478 + #1513: a path loss that does NOT recover within the grace evicts the peer, but that is
        // now RECOVERABLE — the last-remote eviction re-forms Woven→Weaving (peers → {self}) and keeps
        // incoming OPEN so NwLoom redials. (Pre-#1513 this latched Torn(Unreachable) and completed incoming.)
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        var completed = false
        val collectJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            completed = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // Path lost and never recovers: advance just past the grace so the timer fires.
        apiA.emitConnectionViability(NwConnectionId("conn-dev-0-0"), viable = false)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds + 1)
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "grace exhausted → A evicted B")
        pumpUntil(steps = 50) { false }

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-forms to Weaving, NOT Torn(Unreachable) — was ${seamA.state.value}") },
            { assertTrue(!completed && !collectJob.isCompleted, "A.incoming stays OPEN after the grace-expiry eviction") },
        )
    }

    @Test
    fun devicePathUnsatisfiedDrivesFastSelfLossAndReformsAfterGrace() = nwTest {
        // #1618 Track A: on a 2-phone airplane drop, the dropped phone's radios go off and its device-wide
        // NWPathMonitor reports `unsatisfied` — but its per-connection `ready→waiting` signal may not fire
        // promptly, so the phone used to learn of the loss only from the peer's 15s silence. This wires the
        // device-path-unsatisfied event to drive EVERY live connection to PathLost, reusing the SAME #1478
        // grace pipeline: the phone self-observes near the grace window instead of 15–75s later. Detection ≈
        // grace (false-positive-safe by construction — a recovering blip within grace is a no-op, see the
        // companion test below), NOT an immediate 1s tear.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        var completed = false
        val collectJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            completed = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // A's radios drop: the device path goes unsatisfied. This must demote A's live connection(s) to
        // PathLost and arm the grace timer — WITHOUT the peer's own connectionClosed/waiting ever firing.
        apiA.emitPathState(airplaneDown())
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds + 1)
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "device-path grace exhausted → A evicted B")
        pumpUntil(steps = 50) { false }

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-forms to Weaving (recoverable), NOT Torn — was ${seamA.state.value}") },
            { assertTrue(!completed && !collectJob.isCompleted, "A.incoming stays OPEN after the device-path self-loss eviction") },
        )
    }

    @Test
    fun devicePathUnsatisfiedThenSatisfiedWithinGraceDoesNotTear() = nwTest {
        // #1618 Track A false-positive safety: NWPathMonitor fires `unsatisfied` on every transient path
        // reshuffle (a brief total-loss blip, Wi-Fi↔cellular churn). An UNgraced tear would evict healthy
        // sessions. Reusing the #1478 grace makes a recovering blip a no-op: the device path going back to
        // satisfied within the grace restores viability and cancels the tear — the peer STAYS, no eviction.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // Device path blips down, then recovers JUST before the grace expiry.
        apiA.emitPathState(airplaneDown())
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds - 1)
        testScheduler.runCurrent()
        apiA.emitPathState(wifiUp())
        testScheduler.runCurrent()
        // Advance well past the original expiry: proves the grace timer was cancelled, not merely deferred.
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds * 2)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(setOf(seamA.selfId, PeerId("peer-1")), seamA.peers.value, "B stays in A's peers") },
            { assertTrue(seamA.state.value is SeamState.Woven, "A stays Woven — the recovered device path did not tear") },
        )
    }

    @Test
    fun reconnectAfterReformFlipsWeavingBackToWoven() = nwTest {
        // #1513 test 2: after a peer loss re-forms the seam to Weaving, a fresh connection to the same
        // peer must flip it back Woven (the existing addPeerLocked path). A 2-seam pair forms over a
        // single dial (A's live link to B is deterministically conn-dev-0-0); a path-loss grace expiry
        // evicts B and disconnects the link (so B re-forms too), then A re-dials and both re-weave.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1")) // single dial → A's link is conn-dev-0-0
        assertTrue(pumpUntil { seamA.peers.value.size == 2 && seamB.peers.value.size == 2 }, "wove to 2 peers")

        // Drop A's live path; grace expiry evicts B AND api.disconnect tears the link → B re-forms too.
        apiA.emitConnectionViability(NwConnectionId("conn-dev-0-0"), viable = false)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds + 1)
        assertTrue(pumpUntil { seamA.state.value is SeamState.Weaving && seamB.state.value is SeamState.Weaving }, "both re-form to Weaving")

        // Reconnect: a fresh dial to the same peer must flip Weaving → Woven and regain the remote.
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A re-wove after reconnect")

        assertAll(
            { assertTrue(seamA.state.value is SeamState.Woven, "A flips Weaving → Woven on reconnect — was ${seamA.state.value}") },
            { assertEquals(setOf(seamA.selfId, PeerId("peer-1")), seamA.peers.value, "A regains B") },
        )
    }

    @Test
    fun viabilityLossObservedBeforeConnIsTrackedIsReconciledOnRegistrationNoZombie() = nwTest {
        // #1509 lost-wakeup race: viability is latest-value STATE that never re-emits an unchanged value.
        // If a `viable=false` for a connection is observed BEFORE the seam has registered that conn in
        // `conns` (the common startup window — a path drops right after `ready`, and the viability collector
        // runs before the connectionOpened loop), the arm is skipped; nothing re-runs reconciliation when
        // `conns` catches up, so the grace timer never arms and the dead peer lingers Woven forever (the
        // #1478 zombie — no `connectionClosed` fires for a path-lost `waiting` conn). The fix re-reconciles
        // the latest viability whenever a conn first enters `conns`.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()

        val live = NwConnectionId("conn-dev-0-0") // A's first-dial handle, allocated below
        // 1) Path loss lands BEFORE the connection is tracked: `conns` is still empty here, so the seam's
        //    viability collector arm-skips it (connId not in conns) — the lost-wakeup window.
        apiA.emitConnectionViability(live, viable = false)
        testScheduler.runCurrent()
        // 2) Now `conns` catches up: A dials B → connectionOpened(conn-dev-0-0) registers the conn and the
        //    greeting weaves A→B. On registration the seam must re-reconcile the LATEST viability
        //    (still {conn-dev-0-0=false}, unchanged so the StateFlow never re-emits it) and arm the timer.
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")
        // 3) Advance past the grace: with the pending loss reconciled, the timer fires and evicts the peer.
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds + 1)
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "grace armed on registration → A evicted B")

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A} — the pre-registration loss was not lost") },
            // #1513: the eviction re-forms to Weaving (recoverable), not Torn — the anti-zombie point holds
            // either way (no lingering Woven peer), the terminal state just became recoverable.
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-forms to Weaving — no zombie Woven peer, and recoverable") },
        )
    }

    @Test
    fun latestViabilityRecoveryIsNeverLostUnderBufferPressureNoSpuriousTear() = nwTest {
        // #1509: viability is per-connection STATE, not a fire-and-forget event. Under buffer pressure the
        // OLD tryEmit event stream could DROP a `viable=true` recovery, stranding NwSeam's armed grace timer
        // → a spurious tear of a healthy, recovered peer ~grace later. Represented as drop-tolerant
        // latest-value state, the LATEST value (true) is always observable, so the seam reconciles the
        // recovery and never tears.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1")) // A dials → A's handle is conn-dev-0-0
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        val live = NwConnectionId("conn-dev-0-0")
        // 1) Path lost on A's live link to B → the seam arms its grace timer.
        apiA.emitConnectionViability(live, viable = false)
        testScheduler.runCurrent()
        // 2) Recovery under buffer pressure: a filler signal (a DIFFERENT connection) fills the 1-slot
        //    buffer, then the recovery `viable=true` for the live link is emitted while the buffer is full.
        //    Under the OLD event stream that recovery is DROPPED (tryEmit returns false) and the grace timer
        //    strands; as drop-tolerant latest-value state the recovery is retained and reconciled.
        apiA.emitConnectionViability(NwConnectionId("conn-filler"), viable = false) // fills the 1-slot buffer
        apiA.emitConnectionViability(live, viable = true) // recovery — dropped by the old event design
        testScheduler.runCurrent()
        // 3) Advance well PAST the grace expiry: a stranded timer would fire and spuriously tear here.
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds * 2)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(setOf(seamA.selfId, PeerId("peer-1")), seamA.peers.value, "B stays in A's peers — recovery reconciled") },
            { assertTrue(seamA.state.value is SeamState.Woven, "A stays Woven — no spurious tear from a stranded grace timer") },
        )
    }

    @Test
    fun tornStaysTornAndSendsThrowAfterClose() = nwTest {
        val (a, b, _) = buildMesh(3)
        a.seam.close()
        pumpUntil { a.seam.state.value is SeamState.Torn }

        // A late remote close (e.g. B tears its own side) must not un-tear A.
        b.seam.close()
        pumpUntil(steps = 50) { false }

        assertAll(
            { assertTrue(a.seam.state.value is SeamState.Torn, "still Torn after churn") },
            { assertEquals(CloseReason.Normal, (a.seam.state.value as SeamState.Torn).reason) },
        )
        assertFailsWith<IllegalStateException> { a.seam.broadcast("x".encodeToByteArray()) }
        assertFailsWith<IllegalStateException> { a.seam.sendTo(b.peerId, "x".encodeToByteArray()) }
    }

    /** #1528. A late chunk of a connection that is over must neither bring it back nor be read as the greeting of a new one. */
    @Test
    fun whatComesLateOnAConnectionThatIsOverIsDropped() = nwTest {
        val pair = Pair(this)
        val over = pair.bare.dial("dev-0")
        testScheduler.runCurrent()
        val here = pair.apiA.connectionStates.value.keys.last()
        pair.radio.disconnect("dev-0", here)
        assertTrue(pumpUntil { here.value !in pair.a.seam.formationSnapshot().connections.map { it.connId } }, "still known")

        pair.apiA.emitBytesReceived(NwBytesReceived(here, encodeFrame(byteArrayOf(1))))
        pair.apiA.emitConnectionOpened(NwConnectionOpened(here, endpoint = null))
        testScheduler.runCurrent()

        assertFalse(here.value in pair.a.seam.formationSnapshot().connections.map { it.connId }, "$over came back")
        pair.assertStillTalking(this)
    }

    /** #1528. A far end that says no kuilt greeting costs its own connection and nothing else. */
    @Test
    fun aFirstFrameThatIsNoGreetingCostsOnlyItsConnection() = nwTest {
        val pair = Pair(this)
        val bad = pair.bare.dial("dev-0")
        pair.bare.send(bad, encodeFrame(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F, 0x7F, 0x7F)))

        assertTrue(pumpUntil { !pair.radio.isLive(bad) }, "the connection is still open")
        pair.assertStillTalking(this)
    }

    /** #1528. A length that no frame may have leaves that connection's bytes unreadable for good. */
    @Test
    fun aBadLengthOnALiveConnectionCostsOnlyThatConnection() = nwTest {
        val radio = FakeNwRadio()
        val (a, b, c) = buildMesh(3, radio = radio)
        val toB = radio.liveEndBetween("dev-0", "dev-1")
        a.api.emitBytesReceived(NwBytesReceived(toB, byteArrayOf(0x7F, -1, -1, -1)))

        assertTrue(pumpUntil { !radio.isLive(toB) }, "the connection is still open")
        c.seam.broadcast("still here".encodeToByteArray())
        assertTrue(pumpUntil { a.received.any { it.decodeToString() == "still here" } }, "the seam is deaf")
        assertAll(
            { assertFalse(b.peerId in a.seam.peers.value) },
            { assertTrue(c.peerId in a.seam.peers.value) },
        )
    }

    /** The binding tells of openings and of closings on two streams, so the end of a connection may be heard of first. */
    @Test
    fun aConnectionThatIsHeardOfAfterItsEndIsNotTakenUp() = nwTest {
        val api = FakeNwApi(FakeNwRadio(), deviceId = "dev-0", serviceName = "svc-0").also { it.reportsCloseStates = false }
        val said = mutableListOf<NwConnectionId>()
        api.beforeSend = { id, _ -> said += id }
        val seam = NwSeam(PeerId("peer-0"), api, seamScope(), Random(0))
        val conn = NwConnectionId("over-already")
        api.emitConnectionClosed(NwConnectionClosed(conn, reason = null))
        testScheduler.runCurrent()
        api.emitConnectionOpened(NwConnectionOpened(conn, endpoint = null))
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(emptyList(), seam.formationSnapshot().connections) },
            { assertEquals(emptyList(), said, "nobody is greeted on it") },
        )
    }

    /** `NwApi` is public, so a binding may fail where kuilt's own do not. It is asked for its states once, as the seam is made (#3031). */
    @Test
    fun aBindingThatNoLongerSaysHowItsConnectionsAreCostsNothing() = nwTest {
        val radio = FakeNwRadio()
        val api = object : NwApi by FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0") {
            private val states = MutableStateFlow<Map<NwConnectionId, NwConnState>>(emptyMap())
            var asked = 0
            override val connectionStates: StateFlow<Map<NwConnectionId, NwConnState>>
                get() = if (asked++ == 0) states else error("the binding's state read failed")
        }
        val seam = NwSeam(PeerId("peer-0"), api, seamScope(), Random(0))
        val far = NwSeam(PeerId("peer-1"), FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1"), seamScope(), Random(1))

        radio.connect("dev-1", endpointFor(0))
        pumpUntil { seam.peers.value.size == 2 }

        assertAll(
            { assertEquals(setOf(PeerId("peer-0"), PeerId("peer-1")), seam.peers.value) },
            { assertEquals(setOf(PeerId("peer-0"), PeerId("peer-1")), far.peers.value) },
            { assertEquals(1, api.asked) },
        )
    }

    // ── #1522: closed connections as reconciled MONOTONE STATE ──────────────────────────────────

    @Test
    fun droppedCloseEventStillEvictsPeerViaClosedState() = nwTest {
        // #1522 HEADLINE. The connectionClosed EVENT is a lossy tryEmit; a dropped `failed`/`cancelled`
        // close used to strand a permanent zombie peer (its viability key already cleared, so no grace timer
        // ever arms — nothing evicts it). Model closure as drop-tolerant MONOTONE STATE (closedConnections):
        // even with A's close EVENT dropped, B's departure marks the STATE, and A's fifth collector reconciles
        // it — evicting B, re-forming to Weaving, and dropping B's endpoint from settledEndpoints.
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        var aIncomingCompleted = false
        val aCollect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            aIncomingCompleted = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        // Double-dial so A learns B's endpoint (settledEndpoints must contain it pre-departure).
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        apiB.connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")
        assertTrue("ep-dev-1" in seamA.settledEndpoints.value, "A's settledEndpoints holds B's endpoint pre-departure")

        // DROP every close EVENT A would observe — the lossy-buffer scenario the fix must survive.
        apiA.dropCloseEvents = true
        // B departs: closing B disconnects B's link; the radio marks the close STATE on A (both sides) but the
        // close EVENT to A is swallowed. Pre-fix A never evicts B (permanent zombie); post-fix the STATE evicts.
        seamB.close()
        assertTrue(
            pumpUntil { seamA.peers.value == setOf(seamA.selfId) },
            "A evicted B via the connectionStates Closed STATE despite the dropped close EVENT (pre-fix: permanent zombie)",
        )
        pumpUntil(steps = 50) { false } // let any wrong Torn / incoming completion surface

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "A's peers collapse to {A}") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-forms to Weaving (recoverable), NOT Torn — was ${seamA.state.value}") },
            { assertFalse("ep-dev-1" in seamA.settledEndpoints.value, "B's endpoint left settledEndpoints so NwLoom redials it") },
            { assertTrue(!aIncomingCompleted && !aCollect.isCompleted, "A.incoming stays OPEN — a reforming seam does not complete incoming") },
        )
    }

    /** Up to version 33 of the room protocol nw had a greeting of its own. It is not misread: the two refuse each other. */
    @Test
    fun aPeerThatGreetsAsAnOlderBuildDidIsHungUpOn() = nwTest {
        val radio = FakeNwRadio()
        val seam = NwSeam(PeerId("peer-0"), FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0"), seamScope(), Random(0))
        val old = BareDevice(radio, "dev-9")
        val link = old.dial("dev-0")
        testScheduler.runCurrent()
        check(radio.liveLinkCount == 1) { "rig: no link" }

        // Its type and version, the id "alice", 16 bytes of its own choice, and a count.
        // not wire vectors: what builds before protocol 35 sent, which nothing writes or reads any more
        old.send(link, encodeFrame("010200000005616c696365000102030405060708090a0b0c0d0e0f0000000000000003".hexToByteArray()))
        // end of wire vectors
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(0, radio.liveLinkCount) },
            { assertEquals(setOf(PeerId("peer-0")), seam.peers.value) },
        )
    }

    /** #1522. The state does not change again, so nothing would tell of an end that came before the connection was known here. */
    @Test
    fun aConnectionThatHadClosedBeforeItWasHeardOfIsLetGo() = nwTest {
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val seam = NwSeam(PeerId("peer-0"), api, seamScope(), Random(0))
        api.dropCloseEvents = true
        api.holdOpened = { true }
        val far = BareDevice(radio, "dev-9").dial("dev-0")
        radio.disconnect("dev-9", far)
        testScheduler.runCurrent()
        assertEquals(1, api.heldOpenedCount)

        api.releaseOpened()
        testScheduler.runCurrent()
        assertTrue(pumpUntil { seam.formationSnapshot().connections.isEmpty() }, "${seam.formationSnapshot().connections}")
    }

    /** One stream carries the bytes of every connection. Without it the seam would look healthy and hear nobody. */
    @Test
    fun aBrokenStreamOfBytesClosesTheSeamAndSaysWhy() = nwTest {
        val radio = FakeNwRadio()
        val broken = IllegalStateException("the binding's stream of bytes broke")
        val breaking = CompletableDeferred<Unit>()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val deaf = object : NwApi by api {
            override val bytesReceived: Flow<NwBytesReceived> = merge(api.bytesReceived, flow { breaking.await(); throw broken })
        }
        val seam = NwSeam(PeerId("peer-0"), deaf, seamScope(), Random(0))
        val far = NwSeam(PeerId("peer-1"), FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1"), seamScope(), Random(1))
        radio.connect("dev-0", NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        check(pumpUntil { seam.peers.value.size == 2 && far.peers.value.size == 2 }) { "rig: the two never met" }

        breaking.complete(Unit)
        pumpUntil { seam.tornDown.isCompleted && far.peers.value.size == 1 }

        assertAll(
            {
                val reason = assertIs<CloseReason.Error>(assertIs<SeamState.Torn>(seam.state.value).reason)
                assertEquals(broken.message, reason.throwable.message) // The JVM may hand on a copy.
            },
            { assertEquals(setOf(PeerId("peer-1")), far.peers.value, "the far end hears of it") },
            { assertEquals(listOf(1, 1), listOf(api.stopListeningCalls, api.stopBrowsingCalls), "and nobody finds this device any more") },
        )
    }

    @Test
    fun eventAndStateBothFiringEvictsExactlyOnce() = nwTest {
        // #1522 double-fire safety. In the normal case BOTH signals fire (close EVENT + close STATE). Whichever
        // is heard first ends the connection; the second finds it ended. Assert a
        // single clean eviction (peers → {A}, one Woven→Weaving reform, incoming still open) — no double-tear,
        // no Weaving flap, no spurious re-eviction.
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        var aIncomingCompleted = false
        val aCollect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            seamA.incoming.collect { }
            aIncomingCompleted = true
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        apiB.connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // Normal departure: both the close EVENT (dropCloseEvents == false) and the close STATE fire on A.
        seamB.close()
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "A evicted B")
        pumpUntil(steps = 50) { false } // let any double-tear / Weaving flap surface

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "B stays evicted exactly once — no re-eviction flap") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-formed to Weaving once, NOT Torn — was ${seamA.state.value}") },
            { assertTrue(!aIncomingCompleted && !aCollect.isCompleted, "A.incoming stays OPEN — no spurious tear from the second signal") },
        )
    }

    /** #1522. The end of an old link says nothing of the one that its peer is on now. */
    @Test
    fun theLateEndOfAnOldLinkDoesNotCostThePeerItsNewOne() = nwTest {
        val radio = FakeNwRadio()
        val (a, b) = buildMesh(2, radio = radio)
        val old = radio.liveEndBetween("dev-0", "dev-1")
        radio.disconnect("dev-0", old)
        assertTrue(pumpUntil { a.seam.peers.value.size == 1 && b.seam.peers.value.size == 1 }, "the old link still counts")
        a.api.connect(endpointFor(1))
        assertTrue(pumpUntil { a.seam.peers.value.size == 2 }, "no new link")

        a.api.markConnectionClosed(old, reason = "late")
        a.api.emitConnectionClosed(NwConnectionClosed(old, reason = "late"))
        pumpUntil { false }
        assertEquals(setOf(a.peerId, b.peerId), a.seam.peers.value)
    }

    @Test
    fun dialingConnAbsentFromBothMapsIsNeverEvicted() = nwTest {
        // #1522 no-absence-inference invariant. The seam acts ONLY on a POSITIVE closure marker (a key's
        // presence in closedConnections) — never on a key being ABSENT. A live conn absent from both
        // closedConnections and connectionViability must never be evicted, even as time passes.
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0))
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1))
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        apiB.connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0"))
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        // Nobody closed; advance well past any conceivable grace window.
        testScheduler.advanceTimeBy(60.seconds.inWholeMilliseconds)
        testScheduler.runCurrent()
        pumpUntil(steps = 50) { false }

        // B's live link carries NO positive closure marker (the map holds only the dedup-loser's defunct
        // connId, if any). B is retained purely because a conn's ABSENCE from closedConnections is never
        // inferred as closure — were absence read as closure, B would have been evicted here.
        assertAll(
            { assertEquals(setOf(seamA.selfId, PeerId("peer-1")), seamA.peers.value, "B stays — absence from connectionStates is never read as closure") },
            { assertTrue(seamA.state.value is SeamState.Woven, "A stays Woven — no eviction from an absent marker") },
        )
    }

    @Test
    fun closedStateCancelsArmedGraceTimerAndTearsImmediately() = nwTest {
        // #1522 × #1478. A path loss (viable=false) arms a grace timer. If a terminal closed-state then lands,
        // the seam must tear IMMEDIATELY (closure is terminal — no grace) and cancel the armed timer, so no
        // later spurious grace fire re-touches state.
        val grace = 10.seconds
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1")
        val seamA = NwSeam(PeerId("peer-0"), apiA, seamScope(), Random(0), wovenPathGrace = grace)
        val seamB = NwSeam(PeerId("peer-1"), apiB, seamScope(), Random(1), wovenPathGrace = grace)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamA.incoming.collect { } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seamB.incoming.collect { } }
        testScheduler.runCurrent()
        apiA.connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1")) // A's live link = conn-dev-0-0
        assertTrue(pumpUntil { seamA.peers.value.size == 2 }, "A wove to 2 peers")

        val live = NwConnectionId("conn-dev-0-0")
        // Path lost → grace armed. Advance PARTWAY, not to expiry.
        apiA.emitConnectionViability(live, viable = false)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds / 2)
        testScheduler.runCurrent()
        assertEquals(setOf(seamA.selfId, PeerId("peer-1")), seamA.peers.value, "B still present mid-grace")

        // A terminal closed-state lands: tear IMMEDIATELY, cancelling the armed grace timer.
        apiA.markConnectionClosed(live, reason = "failed")
        assertTrue(pumpUntil { seamA.peers.value == setOf(seamA.selfId) }, "closed-state evicts B immediately, before grace would expire")
        // Advance past where the (now-cancelled) grace timer would have fired: no spurious re-fire.
        testScheduler.advanceTimeBy(grace.inWholeMilliseconds)
        testScheduler.runCurrent()
        pumpUntil(steps = 50) { false }

        assertAll(
            { assertEquals(setOf(seamA.selfId), seamA.peers.value, "B stays evicted; the cancelled grace timer never re-fires") },
            { assertTrue(seamA.state.value is SeamState.Weaving, "A re-formed to Weaving on the immediate tear") },
        )
    }

    @Test
    fun closedRetentionCapPrunesOldest() = nwTest {
        // #1522 FIFO retention bound (FakeNwApi level, mirroring RealNwApi/BridgeNwApi). The monotone map
        // retains only the newest CAP closures; the oldest is pruned so a long-lived churny fabric can't grow
        // it without bound. (An in-flight close reconciles within milliseconds of its mark, so a modest cap is
        // ample.)
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")
        val cap = FakeNwApi.CLOSED_RETENTION_CAP
        val oldest = NwConnectionId("closed-0")
        api.markConnectionClosed(oldest, reason = null)
        for (i in 1..cap) api.markConnectionClosed(NwConnectionId("closed-$i"), reason = null)

        assertAll(
            { assertEquals(cap, api.connectionStates.value.size, "map retains exactly CAP entries") },
            { assertFalse(oldest in api.connectionStates.value, "the oldest entry was pruned past the cap") },
            { assertTrue(NwConnectionId("closed-$cap") in api.connectionStates.value, "the newest entry is retained") },
        )
    }

    // ── #1415: a slow local consumer must NOT wedge OTHER connections' handshakes ────────────────

    /** #1415. All connections share the binding's one stream, so an app that reads nothing must not keep a new peer from greeting. */
    @Test
    fun anAppThatReadsNothingDoesNotKeepANewPeerOut() = nwTest {
        val radio = FakeNwRadio()
        val apis = List(3) { FakeNwApi(radio, deviceId = "dev-$it", serviceName = "svc-$it") }
        val seams = List(3) { NwSeam(PeerId("peer-$it"), apis[it], seamScope(), Random(it.toLong()), DeliveryPolicy(capacity = 1)) }
        apis[1].connect(endpointFor(0))
        assertTrue(pumpUntil { seams[1].peers.value.size == 2 }, "no first peer")
        // More than every buffer on the way holds.
        val flood = backgroundScope.launch { repeat(2_000) { seams[1].broadcast(ByteArray(1_000)) } }
        pumpUntil { false }

        apis[2].connect(endpointFor(0))
        assertTrue(pumpUntil { PeerId("peer-2") in seams[0].peers.value }, "the new peer is not let in")
        flood.cancel()
    }

    /** Two seams that have met, and a device without kuilt. */
    private inner class Pair(test: TestScope) {
        val radio = FakeNwRadio()
        private val devices = test.buildMesh(2, radio = radio)
        val a = devices[0]
        val apiA = a.api
        val bare = BareDevice(radio, "dev-9")

        suspend fun assertStillTalking(test: TestScope) {
            devices[1].seam.broadcast("still here".encodeToByteArray())
            assertTrue(test.pumpUntil { a.received.any { it.decodeToString() == "still here" } }, "the seam is deaf")
            assertEquals(devices.map { it.peerId }.toSet(), a.seam.peers.value)
        }
    }

    /** The end on [device] of the one link that is open between it and [other]. */
    private fun FakeNwRadio.liveEndBetween(device: String, other: String): NwConnectionId =
        openedLinks.filter { it.endOn(other) != null }.mapNotNull { it.endOn(device) }.single { isLive(it) }
}
