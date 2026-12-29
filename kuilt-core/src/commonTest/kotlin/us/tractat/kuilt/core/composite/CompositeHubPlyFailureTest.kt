package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A composite's `sendTo` returns once one ply has taken the frame, so a room hub that lost it must not pass for a ply
 * that took it (#4523). The composite gives the frame to both plies at once, so what tells the two apart is when the
 * call ends and how, and not whether the frame arrives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeHubPlyFailureTest {
    @Test
    fun aFrameTheHubLostIsWaitedForOnTheOtherPly(): TestResult = overAHubAndAMesh { rig ->
        rig.mesh.hold()
        rig.hub.failing = true
        val sending = async { runCatchingCancellable { rig.host.sendTo(rig.joiner.selfId, byteArrayOf(1)) }.exceptionOrNull() }
        runCurrent()
        val endedEarly = sending.isCompleted
        val waiting = rig.mesh.parkedSends
        rig.mesh.releaseAll()
        val failure = sending.await()
        runCurrent()

        assertAll(
            { assertTrue(rig.hub.refused > 0, "rig: the hub's link refused a frame") },
            { assertEquals(1, waiting, "rig: the other ply had not taken the frame yet") },
            { assertEquals(false, endedEarly, "no ply had taken the frame, and the call returned") },
            { assertEquals(null, failure, "the other ply took it") },
            { assertEquals(listOf(1), rig.heard) },
        )
    }

    @Test
    fun aFrameEveryPlyLostIsReported(): TestResult = overAHubAndAMesh { rig ->
        rig.mesh.hold()
        rig.hub.failing = true
        val sending = async { runCatchingCancellable { rig.host.sendTo(rig.joiner.selfId, byteArrayOf(1)) }.exceptionOrNull() }
        runCurrent()
        rig.mesh.abort()
        val failure = sending.await()
        runCurrent()

        assertAll(
            { assertTrue(rig.hub.refused > 0, "rig: the hub's link refused a frame") },
            { assertIs<PeerNotConnected>(failure) },
            { assertEquals(emptyList(), rig.heard) },
        )
    }

    /** A member whose link has died is an ordinary departure, and says nothing about the ply (#4587). */
    @Test
    fun aMemberWhoseLinkHasDiedIsNoFaultOfTheHub(): TestResult = overAHubAndAMesh { rig ->
        rig.hub.failing = true
        rig.host.sendTo(rig.joiner.selfId, byteArrayOf(1))
        runCurrent()

        assertAll(
            { assertTrue(rig.hub.refused > 0, "rig: the hub's link refused a frame") },
            { assertEquals(listOf(1), rig.heard, "rig: the other ply took it") },
            { assertEquals(emptyList(), rig.reports.map { it.plyId to it.phase }) },
        )
    }

    private class FailingLink(private val delegate: Connection) : Connection by delegate {
        var failing = false
        var refused = 0
            private set

        override suspend fun send(frame: ByteArray) {
            if (failing) {
                refused++
                error("the link is dead")
            }
            delegate.send(frame)
        }
    }

    private class Rig(
        val hub: FailingLink,
        val mesh: HoldableConnection,
        val host: Seam,
        val joiner: Seam,
        val heard: List<Int>,
        /** What the host's composite said of its plies. */
        val reports: List<PlyReconcileException>,
    )

    private fun overAHubAndAMesh(body: suspend TestScope.(Rig) -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (hubEnd, spokeEnd) = connectionPair()
        val (hostEnd, joinerEnd) = connectionPair()
        val hubLink = FailingLink(hubEnd)
        val meshLink = HoldableConnection(hostEnd)
        val source = InMemoryConnectionSource().also { it.offer(hubLink) }
        val server = MuxServerLoom(source, backgroundScope, PeerId("host-hub"), RoomAuthorizer.AllowAll, dispatcher = dispatcher, random = Random(1))

        val reports = mutableListOf<PlyReconcileException>()
        val hosting = async {
            val mesh = peerMesh(LinkMemory(PeerId("host-mesh")), listOf(meshLink), dispatcher, Random(2))
            composite("host", dispatcher, server.host(Pattern(ROOM)), mesh) { reports += it }
        }
        val joining = async {
            val spoke = hubMesh(LinkMemory(PeerId("joiner-hub")), listOf(spokeEnd), dispatcher, Random(3))
            composite("joiner", dispatcher, room(spoke, backgroundScope), peerMesh(LinkMemory(PeerId("joiner-mesh")), listOf(joinerEnd), dispatcher, Random(4))) {}
        }
        val host = hosting.await()
        val joiner = joining.await()
        val heard = mutableListOf<Int>()
        backgroundScope.launch { joiner.incoming.collect { heard += it.toByteArray().single().toInt() } }
        runCurrent()

        // Both plies are in use before anything is lost, or the hub would be out of the test without a word.
        host.sendTo(joiner.selfId, byteArrayOf(0))
        runCurrent()
        assertEquals(listOf(0), heard, "rig: the two ends talk")
        heard.clear()
        // The joiner's first frame to the room is for the hub, and a composite makes nothing of it.
        reports.clear()

        body(Rig(hubLink, meshLink, host, joiner, heard, reports))
        host.close()
        joiner.close()
    }

    private suspend fun composite(
        id: String,
        dispatcher: CoroutineDispatcher,
        hub: Seam,
        mesh: Seam,
        onPlyFailure: (PlyReconcileException) -> Unit,
    ): Seam {
        val plies = listOf(PlyId("hub") to given(hub), PlyId("mesh") to given(mesh))
        return CompositeLoom(plies, dispatcher = dispatcher, onPlyFailure = onPlyFailure).host(Pattern(id))
    }

    /** The joiner's view of the room, which the hub admits on its first frame. */
    private suspend fun room(spoke: Seam, scope: CoroutineScope): Seam =
        NamedMux(spoke, scope).channel(ROOM).also { it.broadcast(byteArrayOf()) }

    /** A loom that gives out a seam made earlier. */
    private fun given(seam: Seam): Loom = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }

    private companion object {
        const val ROOM = "table-7"
    }
}
