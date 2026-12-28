/**
 * Server-side reconnect/resume re-association by [PeerId] for [MuxServerLoom] / [RoomHubSeam].
 *
 * The structural-isolation gate (per-room fanout, per-room teardown, authorizer rejection) is
 * verified by the reusable [us.tractat.kuilt.conformance.RoomFanoutIsolationConformanceSuite];
 * this file covers only the reconnect concern that suite does not.
 *
 * Uses [StandardTestDispatcher] + virtual time; registration is awaited on observable state
 * (`peers.first { … }`) rather than polled after `advanceUntilIdle`, so the data path is driven
 * deterministically.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies reconnect/resume re-association of [MuxServerLoom].
 */
class RoomHubSeamMembershipTest {

    /**
     * Server-side reconnect/resume by [PeerId]: a peer registers in table-7, its connection drops,
     * then it reconnects over a NEW connection with the SAME [PeerId], re-emits its tag, and lands
     * back in table-7's fanout (receives a subsequent broadcast) and [RoomHubSeam.peers]. Membership
     * is re-associated by id, never duplicated.
     */
    @Test
    fun reconnectResumesMembershipByPeerId() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = coroutineContext[ContinuationInterceptor]!!
        val source = InMemoryConnectionSource()
        val serverLoom = MuxServerLoom(
            source = source,
            scope = backgroundScope,
            selfId = PeerId("server"),
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = dispatcher,
            random = Random(13L),
        )
        val serverRoom7 = serverLoom.host(Pattern("table-7"))
        val peer = PeerId("client-resumer")

        // First connection: join table-7.
        val (server1, client1) = connectionPair()
        source.offer(server1)
        val seam1 = hubMesh(LinkMemory(peer), listOf(client1), dispatcher, Random(1L))
        val mux1 = NamedMux(seam1, backgroundScope)
        mux1.channel("table-7").broadcast(byteArrayOf())
        serverRoom7.peers.first { it.contains(peer) }
        assertEquals(
            setOf(PeerId("server"), peer),
            serverRoom7.peers.value,
            "peer registered on first connection (roster includes the hub's own selfId, #1506)",
        )

        // Drop the first connection, and wait for the server to deregister it. Without this wait the
        // await below can be satisfied by the STALE registration: `contains(peer)` cannot tell the
        // dropped link's entry from the resumed one's, and the broadcast then goes to the dead link.
        // Which comes first, the old teardown or the new handshake, is scheduling, not contract (#2954).
        seam1.close()
        client1.close()
        serverRoom7.peers.first { peer !in it }

        // Reconnect over a fresh connection with the SAME PeerId; re-emit the tag.
        val (server2, client2) = connectionPair()
        source.offer(server2)
        val seam2 = hubMesh(LinkMemory(peer), listOf(client2), dispatcher, Random(2L))
        val mux2 = NamedMux(seam2, backgroundScope)
        mux2.channel("table-7").broadcast(byteArrayOf())

        // Await re-association on the resumed connection (membership re-keyed, not duplicated).
        serverRoom7.peers.first { it.contains(peer) }

        val payload = byteArrayOf(9, 9)
        serverRoom7.broadcast(payload)

        val frame = withTimeout(1.seconds) { mux2.channel("table-7").incoming.first() }

        assertAll(
            { assertTrue(frame.toByteArray().contentEquals(payload), "resumed connection must receive the broadcast") },
            { assertEquals(setOf(PeerId("server"), peer), serverRoom7.peers.value, "membership re-associated by PeerId, not duplicated (roster includes the hub's own selfId, #1506)") },
        )
    }

    /**
     * The dropped link's teardown arrives after the resume (#2970): the usual order on a real network,
     * where the server notices a drop late. The old link's [RoomHubSeam.deregister] must leave the
     * resumed one alone, so the peer keeps its place and its frames go to the new link. The last step
     * is the control: the new link's own teardown does remove the peer, so a `deregister` that does
     * nothing at all fails here too.
     */
    @Test
    fun aTeardownAfterTheResumeLeavesTheResumedLinkRegistered() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = PeerId("server")
        val peer = PeerId("client-resumer")
        val room = RoomHubSeam("table-7", hub, RoomAuthorizer.AllowAll)
        val toOld = mutableListOf<String>()
        val toNew = mutableListOf<String>()
        val oldLink = OutboundSender { toOld += it.decodeToString() }
        val newLink = OutboundSender { toNew += it.decodeToString() }

        room.deliver(peer, Swatch(byteArrayOf(1)), oldLink, principal = null)
        room.sendTo(peer, "before the resume".encodeToByteArray())
        room.deliver(peer, Swatch(byteArrayOf(2)), newLink, principal = null)

        room.deregister(peer, oldLink)
        val afterOldTeardown = room.peers.value
        // A broadcast to nobody returns quietly, so a lost registration shows as a missing frame. An
        // addressed send to a lost peer throws instead, so its failure is kept for an assertion.
        room.broadcast("to all".encodeToByteArray())
        val addressed = runCatchingCancellable { room.sendTo(peer, "to the peer".encodeToByteArray()) }

        room.deregister(peer, newLink)

        assertAll(
            { assertEquals(setOf(hub, peer), afterOldTeardown, "the old link's teardown leaves the resumed peer in the room") },
            { assertNull(addressed.exceptionOrNull(), "the peer can still be sent to") },
            { assertEquals(listOf("to all", "to the peer"), toNew, "both frames reach the new link") },
            { assertEquals(listOf("before the resume"), toOld, "rig: the old link was the registered one, and hears nothing after the resume") },
            { assertEquals(setOf(hub), room.peers.value, "control: the new link's own teardown removes the peer") },
        )
    }

    /**
     * The same order over the loom's own links, with nobody attested: a peer's second link opens while
     * its first is still live, then the first ends. [MuxServerLoom] must give up only the first link's
     * record, so [MuxServerLoom.connectedPeers] keeps the peer until its second link ends too.
     * `HubHeldIdTest.theSamePrincipalReplacesItsOwnLinkAtOnce` is the attested form.
     */
    @Test
    fun anOldLinkEndingAfterTheResumeKeepsThePeerConnected() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = PeerId("server")
        val peer = PeerId("client-resumer")
        val fabric = InMemoryRoomFabric(backgroundScope, requireNotNull(coroutineContext[ContinuationInterceptor]), random = Random(13L))
        val loom = fabric.serverLoom as MuxServerLoom
        val room = loom.host(Pattern("table-7"))

        val oldLink = fabric.clientSeam(peer, Random(1L), principal = null)
        NamedMux(oldLink, backgroundScope).channel("table-7").broadcast(byteArrayOf(1))
        runCurrent()
        val newLink = fabric.clientSeam(peer, Random(2L), principal = null)
        val newChannel = NamedMux(newLink, backgroundScope).channel("table-7")
        val heard = mutableListOf<String>()
        backgroundScope.launch { newChannel.incoming.collect { heard += it.decodeToString() } }
        newChannel.broadcast(byteArrayOf(2))
        runCurrent()
        val framesRead = loom.framesReadForTest.value
        val pumpsWithBothLive = loom.backgroundJobsForTest.count { it.isActive }

        oldLink.close()
        runCurrent()
        val pumpsAfterOldEnded = loom.backgroundJobsForTest.count { it.isActive }
        val connectedAfterOldEnded = loom.connectedPeers.value
        val rosterAfterOldEnded = room.peers.value
        room.broadcast("to all".encodeToByteArray())
        runCurrent()

        newLink.close()
        runCurrent()

        assertAll(
            { assertEquals(2, framesRead, "rig: the hub read a frame from each link") },
            { assertEquals(pumpsWithBothLive - 2, pumpsAfterOldEnded, "rig: the old link's read and watch pumps ended, so its teardown ran") },
            { assertEquals(setOf(peer), connectedAfterOldEnded, "the old link's end does not disconnect the peer") },
            { assertEquals(setOf(hub, peer), rosterAfterOldEnded, "nor take it out of the room") },
            { assertEquals(listOf("to all"), heard, "and the room still reaches it on the new link") },
            { assertEquals(emptySet(), loom.connectedPeers.value, "control: the new link's end does disconnect it") },
        )
    }
}
