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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.fabric.Connection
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

    /** A room lets a member go with the send that finds her link dead, and does not wait for the loom to notice (#4587). */
    @Test
    fun aMemberWhoseLinkHasDiedIsGoneWhenTheSendThrows(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE)
        alice.link.onSend = { error("the link is dead") }

        assertFailsWith<PeerNotConnected> { room.hub.sendTo(ALICE, frame(1)) }

        assertAll(
            { assertEquals(1, alice.link.refused, "rig: the frame reached the link") },
            { assertEquals(setOf(SERVER), room.hub.peers.value) },
        )
    }

    /**
     * Only the room that sent has noticed. Her other room lists her until it sends too, or the loom tears her link down. The loom
     * is quick to, so a third room holds up its reader here.
     */
    @Test
    fun aMemberIsLetGoByOneRoomAtATime(): TestResult = test {
        val gate = CompletableDeferred<Boolean>()
        val room = loomRoom(RoomAuthorizer { _, name -> if (name == SLOW_ROOM) gate.await() else true })
        val other = room.loom.host(Pattern(OTHER_ROOM))
        room.loom.host(Pattern(SLOW_ROOM))
        val alice = join(room, ALICE)
        alice.says(OTHER_ROOM, frame(0))
        runCurrent()
        assertTrue(ALICE in other.peers.value, "rig: she is in both rooms")
        alice.says(SLOW_ROOM, frame(0))
        runCurrent()
        alice.link.onSend = { error("the link is dead") }

        assertFailsWith<PeerNotConnected> { room.hub.sendTo(ALICE, frame(1)) }
        val listedAfterOneSend = other.peers.value
        val connectedAfterOneSend = room.loom.connectedPeers.value
        assertFailsWith<PeerNotConnected> { other.sendTo(ALICE, frame(2)) }

        assertAll(
            { assertEquals(setOf(ALICE), connectedAfterOneSend, "rig: the loom has not torn her link down") },
            { assertEquals(setOf(SERVER, ALICE), listedAfterOneSend) },
            { assertEquals(1, alice.link.refused, "rig: the second room's frame found no link to go to") },
            { assertEquals(setOf(SERVER), other.peers.value) },
        )
    }

    /**
     * A frame she sent before her link died is still on its way to the room when the send fails. It is read, and does not
     * bring her back, so she leaves once and not again with the loom's teardown.
     */
    @Test
    fun aMemberLetGoLeavesOnce(): TestResult = test {
        val gate = CompletableDeferred<Boolean>()
        val room = loomRoom(RoomAuthorizer { _, name -> if (name == OTHER_ROOM) gate.await() else true })
        room.loom.host(Pattern(OTHER_ROOM))
        val rosters = mutableListOf<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { room.hub.peers.collect { rosters += it } }
        val alice = join(room, ALICE)
        val read = room.hub.collected(this)
        // The loom reads a link one frame at a time, so the second waits for the other room to decide.
        alice.says(OTHER_ROOM, frame(0))
        alice.says(ROOM, frame(7))
        runCurrent()
        val readBefore = read.toList()
        alice.link.onSend = { error("the link is dead") }

        assertFailsWith<PeerNotConnected> { room.hub.sendTo(ALICE, frame(1)) }
        gate.complete(false)
        runCurrent()

        assertAll(
            { assertEquals(listOf(emptyList()), readBefore, "rig: her last frame had not reached the room") },
            { assertEquals(listOf(emptyList(), listOf<Byte>(7)), read, "and it did") },
            { assertEquals(emptySet(), room.loom.connectedPeers.value, "rig: the loom has torn her link down") },
            { assertEquals(listOf(setOf(SERVER), setOf(SERVER, ALICE), setOf(SERVER)), rosters) },
        )
    }

    /** Her old link loses its frame only once she is back on a new one, so the room has nobody to let go. */
    @Test
    fun aMemberBackOnANewLinkOutlivesTheOldOne(): TestResult = test {
        val cut = CompletableDeferred<Unit>()
        val room = loomRoom()
        val old = join(room, ALICE)
        old.link.onSend = { cut.await(); error("the old link is dead") }
        val sending = watched { room.hub.sendTo(ALICE, frame(1)) }
        runCurrent()
        val new = join(room, ALICE)
        val rosters = mutableListOf<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { room.hub.peers.collect { rosters += it } }

        cut.complete(Unit)
        runCurrent()
        room.hub.sendTo(ALICE, frame(2))
        runCurrent()

        assertAll(
            { assertIs<PeerNotConnected>(sending.ended) },
            { assertEquals(1, old.link.refused, "rig: the frame was lost on the old link") },
            { assertEquals(listOf(setOf(SERVER, ALICE)), rosters, "she never left") },
            { assertContentEquals(frame(2), new.heard.single()) },
        )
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

    /** By hand, since a loom may notice first and take her out of the room itself. */
    @Test
    fun aBroadcastLetsADeadMemberGoAsASendDoes(): TestResult = test {
        val hub = hubWith(DyingLink(lost = true))
        hub.broadcast(frame(1))
        assertEquals(setOf(SERVER), hub.peers.value)
    }

    /** Before #4572 the hub sent to its members in turn, and everyone after a stopped one waited for its link to go. */
    @Test
    fun aMemberThatStopsReadingHoldsUpNoOtherMember(): TestResult = test {
        val room = loomRoom()
        val alice = join(room, ALICE)
        val bob = join(room, BOB)
        alice.link.onSend = { awaitCancellation() }

        val first = watched { room.hub.broadcast(frame(1)) }
        val second = watched { room.hub.broadcast(frame(2)) }
        runCurrent()

        assertAll(
            { assertTrue(first.job.isActive && second.job.isActive, "rig: both wait for the stopped member") },
            { assertEquals(listOf(1, 2), bob.heard.map { it.single().toInt() }) },
        )
        first.job.cancel()
        second.job.cancel()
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
        assertIs<SeamTorn>(sending.ended, "or it says the member was gone")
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

    /** A far end that left in good order takes no more frames, and its last ones are still to be read. */
    @Test
    fun aMemberWhoseLinkStillHasHerStays(): TestResult = test {
        val hub = hubWith(DyingLink(lost = false))
        assertFailsWith<PeerNotConnected> { hub.sendTo(ALICE, frame(1)) }
        hub.broadcast(frame(2))
        assertEquals(setOf(SERVER, ALICE), hub.peers.value)
    }

    /** Once she is let go her id is free, and a frame she left behind is not the next holder's. */
    @Test
    fun aFrameLeftBehindIsNotCreditedToTheNextHolder(): TestResult = test {
        val hub = RoomHubSeam(ROOM, SERVER, RoomAuthorizer.AllowAll)
        val read = hub.collected(this)
        val dying = DyingLink(lost = true)
        val next = OutboundSender { }
        hub.deliver(ALICE, Swatch(payload = frame(1), sender = ALICE), dying, Principal("alice"))
        assertFailsWith<PeerNotConnected> { hub.sendTo(ALICE, frame(0)) }
        hub.deliver(ALICE, Swatch(payload = frame(2), sender = ALICE), next, Principal("mallory"))
        hub.deliver(ALICE, Swatch(payload = frame(3), sender = ALICE), dying, Principal("alice"))
        runCurrent()

        assertAll(
            { assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), read) },
            { assertEquals(mapOf(ALICE to Principal("mallory")), hub.attestedPrincipals.value) },
        )
    }

    // ── rig ──────────────────────────────────────────────────────────────────────

    private class LoomRoom(val source: InMemoryConnectionSource, val loom: MuxServerLoom, val hub: Seam)

    private class Member(val link: Link, private val mux: NamedMux, val heard: List<ByteArray>) {
        suspend fun says(room: String, payload: ByteArray) = mux.channel(room).broadcast(payload)
    }

    /** A link that takes nothing, and says whether it has let the member go. */
    private class DyingLink(override val lost: Boolean) : OutboundSender {
        override suspend fun send(payload: ByteArray): Unit = error("the link takes no more")
    }

    private fun Seam.collected(scope: TestScope): List<List<Byte>> = mutableListOf<List<Byte>>().also { read ->
        scope.backgroundScope.launch { incoming.collect { read += it.toByteArray().toList() } }
    }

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

    private suspend fun TestScope.loomRoom(authorizer: RoomAuthorizer = RoomAuthorizer.AllowAll): LoomRoom {
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(
            source = source,
            scope = backgroundScope,
            selfId = SERVER,
            authorizer = authorizer,
            dispatcher = StandardTestDispatcher(testScheduler),
            random = Random(13L),
        )
        return LoomRoom(source, loom, loom.host(Pattern(ROOM)))
    }

    private suspend fun TestScope.join(room: LoomRoom, id: PeerId, maxFrameBytes: Int? = null): Member {
        val (serverEnd, clientEnd) = connectionPair(maxFrameBytes = maxFrameBytes, enforcesFrameCeiling = true)
        val link = Link(serverEnd)
        room.source.offer(link)
        val base = hubMesh(id, listOf(clientEnd), StandardTestDispatcher(testScheduler), Random(id.hashCode()))
        val mux = NamedMux(base, backgroundScope)
        val channel = mux.channel(ROOM)
        val heard = mutableListOf<ByteArray>()
        backgroundScope.launch { channel.incoming.collect { heard += it.toByteArray() } }
        // A hub admits a link on its first frame for the room.
        channel.broadcast(byteArrayOf())
        room.hub.peers.first { id in it }
        runCurrent()
        return Member(link, mux, heard)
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
        const val OTHER_ROOM = "table-9"
        const val SLOW_ROOM = "slow"
        const val LINK_LIMIT = 256
        val SERVER = PeerId("server")
        val ALICE = PeerId("alice")
        val BOB = PeerId("bob")
    }
}
