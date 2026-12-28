@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [RoomHubSeam.sendTo] says so when it loses the frame (#4523).
 *
 * The first half runs over a [MuxServerLoom], since that is where a member's link hides or tells of a refusal.
 * The second drives one hub by hand, for what a link's send can throw that no link of the loom's does on demand.
 */
class RoomHubSeamSendToTest {

    // ── over the loom's own links ────────────────────────────────────────────────

    @Test
    fun aFrameTheMembersLinkRefusesThrows(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE)
        alice.link.onSend = { error("the link is dead") }

        val failure = assertFailsWith<PeerNotConnected> { room.hub.sendTo(ALICE, frame(1)) }

        assertAll(
            { assertEquals(1, alice.link.refused, "rig: the frame reached the link") },
            { assertEquals(ALICE, failure.peer) },
            { assertEquals(SeamState.Woven, room.hub.state.value, "one member's link says nothing about the room") },
        )
    }

    /** The room lists a member until the loom has noticed that its link ended. A frame in that window is lost too. */
    @Test
    fun aFrameForAMemberWhoseLinkHasGoneThrowsBeforeTheRoomNotices(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE)
        alice.link.onSend = { error("the link is dead") }
        runCatchingCancellable { room.hub.sendTo(ALICE, frame(1)) }
        assertTrue(ALICE in room.hub.peers.value, "rig: the room has not noticed yet")

        assertFailsWith<PeerNotConnected> { room.hub.sendTo(ALICE, frame(2)) }
        assertEquals(1, alice.link.refused, "rig: the second frame found no link to go to")

        runCurrent()
        assertEquals(setOf(SERVER), room.hub.peers.value, "and then it does")
    }

    /** The numbers are the room's own: what it published, and what every layer below holds back. */
    @Test
    fun aPayloadOverTheMembersLimitIsRefusedAndCostsNothing(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE, maxFrameBytes = LINK_LIMIT)
        val budget = checkNotNull(room.hub.maxPayloadBytes) { "rig: the link names a limit" }

        val failure = assertFailsWith<PayloadTooLarge> { room.hub.sendTo(ALICE, ByteArray(budget + 1)) }
        room.hub.sendTo(ALICE, ByteArray(budget) { 7 })
        runCurrent()

        assertAll(
            { assertEquals(budget + 1, failure.payloadBytes) },
            { assertEquals(budget, failure.budgetBytes) },
            { assertEquals(LINK_LIMIT, failure.budgetBytes + failure.reservedBytes) },
            { assertEquals(setOf(SERVER, ALICE), room.hub.peers.value, "she did nothing wrong") },
            { assertContentEquals(ByteArray(budget) { 7 }, alice.heard.single(), "a frame at the limit goes") },
        )
    }

    @Test
    fun aCancelledCallerGetsItsCancellationAndTheMemberStays(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE)
        alice.link.onSend = { awaitCancellation() }
        val sending = watched { room.hub.sendTo(ALICE, frame(1)) }
        runCurrent()
        assertTrue(sending.job.isActive, "rig: the frame waits at the link")

        sending.job.cancel()
        runCurrent()

        assertAll(
            { assertIs<CancellationException>(sending.ended) },
            { assertEquals(setOf(SERVER, ALICE), room.hub.peers.value) },
        )
    }

    @Test
    fun aBroadcastPastADeadMemberStillThrowsNothing(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE)
        val bob = join(room, BOB)
        alice.link.onSend = { error("the link is dead") }

        room.hub.broadcast(frame(1))
        runCurrent()

        assertAll(
            { assertEquals(1, alice.link.refused, "rig: the frame reached the dead link") },
            { assertContentEquals(frame(1), bob.heard.single()) },
            { assertEquals(setOf(SERVER, BOB), room.hub.peers.value) },
        )
    }

    // ── one hub, by hand ─────────────────────────────────────────────────────────

    /** A torn link throws what a torn seam does. Passed on as it is, it would say that the room is closed. */
    @Test
    fun aTornLinkIsNewsAboutTheMemberAndKeepsItsCause(): TestResult = test {
        val torn = IllegalStateException("MeshSeam is closed")
        val hub = hubWith(OutboundSender { throw torn })

        val failure = assertFailsWith<PeerNotConnected> { hub.sendTo(ALICE, frame(1)) }

        assertAll(
            { assertEquals(ALICE, failure.peer) },
            { assertSame(torn, failure.cause) },
            { assertEquals(SeamState.Woven, hub.state.value) },
        )
    }

    /** The caller was not cancelled, and a caller told that it was would stop without a word. */
    @Test
    fun aCancellationTheLinkMadeUpIsAFailedSend(): TestResult = test {
        val hub = hubWith(OutboundSender { throw CancellationException("the link's own") })
        assertFailsWith<PeerNotConnected> { hub.sendTo(ALICE, frame(1)) }
    }

    @Test
    fun aCancelledCallerIsNotToldOfALinkThatFailedMeanwhile(): TestResult = test {
        val hub = hubWith(
            OutboundSender {
                try {
                    awaitCancellation()
                } finally {
                    error("the write was cut off")
                }
            },
        )
        val sending = watched { hub.sendTo(ALICE, frame(1)) }
        runCurrent()
        sending.job.cancel()
        runCurrent()
        assertIs<CancellationException>(sending.ended)
    }

    /** Closing the room is about the room and not about the member (#2448). */
    @Test
    fun aSendCutOffByClosingTheRoomSaysTheRoomIsClosed(): TestResult = test {
        val cut = CompletableDeferred<Unit>()
        val hub = hubWith(OutboundSender { cut.await(); error("closed under the frame") })
        val sending = watched { hub.sendTo(ALICE, frame(1)) }
        runCurrent()
        hub.close()
        cut.complete(Unit)
        runCurrent()
        val failure = assertIs<IllegalStateException>(sending.ended)
        assertFalse(failure is PeerNotConnected, "said the member was gone: $failure")
    }

    /** She may have had the frame on her old link, so it is not sent again on the new one. */
    @Test
    fun aFrameLostOnALinkSheHasReplacedIsReportedAndNotRepeated(): TestResult = test {
        val cut = CompletableDeferred<Unit>()
        val hub = hubWith(OutboundSender { cut.await(); error("the old link is dead") })
        val sending = watched { hub.sendTo(ALICE, frame(1)) }
        runCurrent()
        val onTheNewLink = mutableListOf<Int>()
        hub.admit(OutboundSender { onTheNewLink += it.single().toInt() })
        cut.complete(Unit)
        runCurrent()

        assertIs<PeerNotConnected>(sending.ended)
        assertEquals(emptyList(), onTheNewLink)
        hub.sendTo(ALICE, frame(2))
        assertEquals(listOf(2), onTheNewLink, "the next frame has her new link")
    }

    // ── rig ──────────────────────────────────────────────────────────────────────

    private class LoomRoom(val source: InMemoryConnectionSource, val hub: Seam)

    private class Member(val link: Link, val heard: List<ByteArray>)

    /** The server's end of a member's link, whose sends do [onSend] first. */
    private class Link(private val delegate: Connection) : Connection by delegate {
        var onSend: suspend () -> Unit = {}
        var refused = 0
            private set

        override suspend fun send(frame: ByteArray) {
            try {
                onSend()
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                refused++
                throw failure
            }
            delegate.send(frame)
        }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private suspend fun TestScope.loomRoom(): LoomRoom {
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(
            source = source,
            scope = backgroundScope,
            selfId = SERVER,
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = StandardTestDispatcher(testScheduler),
            random = Random(13L),
        )
        return LoomRoom(source, loom.host(Pattern(ROOM)))
    }

    private suspend fun TestScope.join(room: LoomRoom, id: PeerId, maxFrameBytes: Int? = null): Member {
        val (serverEnd, clientEnd) = connectionPair(maxFrameBytes = maxFrameBytes, enforcesFrameCeiling = true)
        val link = Link(serverEnd)
        room.source.offer(link)
        val base = hubMesh(LinkMemory(id), listOf(clientEnd), StandardTestDispatcher(testScheduler), Random(id.hashCode()))
        val channel = NamedMux(base, backgroundScope).channel(ROOM)
        val heard = mutableListOf<ByteArray>()
        backgroundScope.launch { channel.incoming.collect { heard += it.toByteArray() } }
        // A hub admits a link on its first frame for the room.
        channel.broadcast(byteArrayOf())
        room.hub.peers.first { id in it }
        runCurrent()
        return Member(link, heard)
    }

    private suspend fun hubWith(alice: OutboundSender): RoomHubSeam =
        RoomHubSeam(ROOM, SERVER, RoomAuthorizer.AllowAll).also { it.admit(alice) }

    private suspend fun RoomHubSeam.admit(alice: OutboundSender) =
        deliver(ALICE, Swatch(payload = byteArrayOf(), sender = ALICE), alice, principal = null)

    private class Watched {
        lateinit var job: Job
        var ended: Throwable? = null
    }

    private fun TestScope.watched(send: suspend () -> Unit): Watched = Watched().also { watched ->
        watched.job = backgroundScope.launch {
            try {
                send()
            } catch (failure: Throwable) {
                watched.ended = failure
            }
        }
    }

    private fun frame(n: Int) = byteArrayOf(n.toByte())

    private companion object {
        const val ROOM = "table-7"
        const val LINK_LIMIT = 256
        val SERVER = PeerId("server")
        val ALICE = PeerId("alice")
        val BOB = PeerId("bob")
    }
}
