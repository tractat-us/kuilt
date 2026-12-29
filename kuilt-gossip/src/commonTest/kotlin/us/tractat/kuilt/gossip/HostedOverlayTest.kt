@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.gossip

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.withPrincipal
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class HostedOverlayTest {

    /** A connection offered AFTER the hub has started still joins — the accept-pump admits it. */
    @Test
    fun lateJoinedConnectionJoinsRunningHub() = runTest(StandardTestDispatcher()) {
        val dispatcher = coroutineContext[ContinuationInterceptor]!!
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }
        val source = InMemoryConnectionSource()

        // Start the hub with no connections yet.
        val hub = backgroundScope.hostedOverlay(PeerId("hub"), source, dispatcher, Random(0L), clock)

        // A client connects after the hub is already running.
        val (hubEnd, clientEnd) = connectionPair()
        val clientBuild = backgroundScope.async {
            GossipSeam(peerMesh(PeerId("client-0"), listOf(clientEnd), dispatcher), Random(1L), clock)
                .also { it.start(backgroundScope) }
        }
        source.offer(hubEnd)            // pump accepts → addLink on the running hub
        val client = clientBuild.await()

        // Both sides see each other once the handshake crosses.
        hub.peers.first { PeerId("client-0") in it }
        client.peers.first { PeerId("hub") in it }
        assertTrue(PeerId("client-0") in hub.peers.value)
    }

    /**
     * A torn spoke (client-end closed before the Hello preamble completes) must NOT kill the
     * accept-pump. The next healthy spoke offered after the failed one must still join the hub.
     *
     * Without the `runCatchingCancellable` guard a thrown exception from `addLink` propagates
     * out of the pump coroutine, cancelling it permanently — the good spoke never reaches
     * `hubMesh.addLink` and the hub's peer set never includes `client-good`.
     */
    @Test
    fun tornSpokeBeforeHandshakeDoesNotKillAcceptPump() = runTest(StandardTestDispatcher()) {
        val dispatcher = coroutineContext[ContinuationInterceptor]!!
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }
        val source = InMemoryConnectionSource()

        val hub = backgroundScope.hostedOverlay(PeerId("hub"), source, dispatcher, Random(0L), clock)

        // Offer a bad spoke: close the client-end immediately so the hub-side addLink sees a
        // closed incoming flow during the greeting read → throws → pump must survive.
        val (badHubEnd, badClientEnd) = connectionPair()
        badClientEnd.close()            // tears the spoke before it can send a Hello
        source.offer(badHubEnd)         // pump dequeues it, addLink throws, pump must continue
        runCurrent()                    // let the pump attempt (and fail) the bad admit

        // Now offer a healthy spoke — the pump must still be alive to accept it.
        val (goodHubEnd, goodClientEnd) = connectionPair()
        val goodClientBuild = backgroundScope.async {
            GossipSeam(peerMesh(PeerId("client-good"), listOf(goodClientEnd), dispatcher), Random(2L), clock)
                .also { it.start(backgroundScope) }
        }
        source.offer(goodHubEnd)
        goodClientBuild.await()

        hub.peers.first { PeerId("client-good") in it }
        assertTrue(PeerId("client-good") in hub.peers.value)
    }

    /** A spoke whose socket takes nothing is let go when the host's own limit says, and not after the default 10 s. */
    @Test
    fun theHubsLimitsReachItsMesh() = runTest(StandardTestDispatcher()) {
        val dispatcher = coroutineContext[ContinuationInterceptor]!!
        val source = InMemoryConnectionSource()
        val hub = backgroundScope.hostedOverlay(
            PeerId("hub"), source, dispatcher + LinkTime(testScheduler.timeSource), Random(0L), { Instant.fromEpochMilliseconds(0) },
            limits = MeshLimits(stallBound = 3.seconds),
        )
        val (hubEnd, clientEnd) = connectionPair()
        val client = backgroundScope.async { peerMesh(PeerId("client"), listOf(clientEnd), dispatcher) }
        val socket = HoldableConnection(hubEnd)
        source.offer(socket)
        client.await()
        hub.peers.first { PeerId("client") in it }

        socket.hold()
        hub.broadcast(byteArrayOf(1))
        advanceTimeBy(2.seconds)
        val before = hub.peers.value
        advanceTimeBy(2.seconds)
        assertEquals(setOf(PeerId("hub"), PeerId("client")) to setOf(PeerId("hub")), before to hub.peers.value)
    }

    /**
     * The admission policy threads through [hostedOverlay] to the hub mesh: a spoke the policy
     * rejects never joins the roster AND does not kill the accept-pump — the next, policy-passing
     * spoke still joins. The admitted spoke's principal is observable on the hub seam, which
     * delegates [PrincipalRoster] to its base mesh.
     */
    @Test
    fun admissionRejectedSpokeNeverJoinsAndPumpSurvives() = runTest(StandardTestDispatcher()) {
        val dispatcher = coroutineContext[ContinuationInterceptor]!!
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }
        val source = InMemoryConnectionSource()

        val hub = backgroundScope.hostedOverlay(
            PeerId("hub"), source, dispatcher, Random(0L), clock,
            admission = LinkAdmission.RequireAttested,
        )

        // An unattested spoke: the handshake completes, then the policy rejects the link — the
        // pump logs one drop and keeps accepting.
        val (badHubEnd, badClientEnd) = connectionPair()
        val badClientBuild = backgroundScope.async {
            runCatchingCancellable { peerMesh(PeerId("client-bad"), listOf(badClientEnd), dispatcher, Random(1L)) }
        }
        source.offer(badHubEnd)
        assertTrue(badClientBuild.await().isFailure, "the spoke is told that it was not let in")
        runCurrent()
        assertFalse(PeerId("client-bad") in hub.peers.value, "rejected spoke must never join the hub")

        // An attested spoke joins, and its principal is observable on the hub's roster.
        val (goodHubEnd, goodClientEnd) = connectionPair()
        val goodClientBuild = backgroundScope.async {
            GossipSeam(peerMesh(PeerId("client-good"), listOf(goodClientEnd), dispatcher, Random(2L)), Random(3L), clock)
                .also { it.start(backgroundScope) }
        }
        source.offer(goodHubEnd.withPrincipal(Principal("user-good")))
        goodClientBuild.await()
        hub.peers.first { PeerId("client-good") in it }

        val roster = assertIs<PrincipalRoster>(hub, "the hosted overlay seam must expose the principal roster")
        assertEquals(Principal("user-good"), roster.attestedPrincipals.value[PeerId("client-good")])
        assertFalse(PeerId("client-bad") in hub.peers.value)
    }
}
