@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.asksOnlyThisDevice
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * An honest `Goodbye` ends its member's seat, whatever became of the frames before it. A host that refuses
 * one, or never gets it, holds the seat until its window runs out, and tells the others only then (#4425).
 */
class LeavingIsHeardTest {
    private val ann = PeerId("ann")
    private val bob = PeerId("bob")

    private class Table(val board: Switchboard, val host: Room, val annRoom: Room, val bobRoom: Room)

    private suspend fun TestScope.table(): Table {
        val board = Switchboard(setOf(KEY_SEAT_HOST, ann, bob))
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val annRoom = boardRoom(board, ann, fakeKeyStore(1), SessionRole.Joiner)
        val bobRoom = boardRoom(board, bob, fakeKeyStore(2), SessionRole.Joiner)
        runCurrent()
        assertTrue(host.has(ann) && bobRoom.has(ann), "rig: Ann is seated, and Bob sees her")
        return Table(board, host, annRoom, bobRoom)
    }

    private fun Room.has(peer: PeerId): Boolean = roster.value.any { it.id == peer }

    private fun Table.bobHeard(): List<News> = board.delivered(KEY_SEAT_HOST, bob).departuresOf(ann)

    private fun Table.annSaid(kind: (AdmitMessage) -> Boolean): Int = board.sent(ann, KEY_SEAT_HOST).count(kind)

    /** Ann's link lost her second `Hello`, so to the host her seat still belongs to the first. */
    @Test
    fun aMemberWhoseLatestHelloWasLostIsHeardToLeave() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val table = table()
        table.board.mute(ann, KEY_SEAT_HOST)
        backgroundScope.launch { (table.annRoom as SeamRoom).sayHelloAgain() }
        runCurrent()
        table.board.unmute(ann, KEY_SEAT_HOST)
        val hellosHeard = table.board.delivered(ann, KEY_SEAT_HOST).count { it is AdmitMessage.Hello }

        table.annRoom.leave()
        runCurrent()

        assertAll(
            { assertEquals(2 to 1, table.annSaid { it is AdmitMessage.Hello } to hellosHeard, "rig: she said two Hellos, and the host heard one") },
            { assertTrue(!table.host.has(ann), "her seat ends at once") },
            { assertEquals(listOf<News>(News.Left), table.bobHeard(), "Bob is told, once, that she left") },
            { assertTrue(!table.bobRoom.has(ann)) },
        )
    }

    /** The host has challenged Ann's second `Hello`, and her proof is still on its way when she leaves. It must seat nobody. */
    @Test
    fun aMemberThatLeavesInTheMiddleOfAReconnectIsNotSeatedByIt() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val table = table()
        table.board.swallow = { it.message is AdmitMessage.Proof }
        backgroundScope.launch { (table.annRoom as SeamRoom).sayHelloAgain() }
        runCurrent()
        val late = table.board.sent(ann, KEY_SEAT_HOST).last { it is AdmitMessage.Proof }
        table.board.swallow = { false }
        table.annRoom.leave()
        runCurrent()
        val seatAfterLeaving = table.host.has(ann)
        table.board.inject(ann, KEY_SEAT_HOST, late)
        runCurrent()

        assertAll(
            { assertEquals(2, table.annSaid { it is AdmitMessage.Proof && it !== late }, "rig: two proofs, one for each Hello") },
            { assertTrue(!seatAfterLeaving, "her seat ends at once") },
            { assertTrue(!table.host.has(ann), "and the late proof seats nobody") },
            { assertEquals(listOf<News>(News.Left), table.bobHeard()) },
        )
    }

    /** Some transports can't tell what a close would lose. There the far end's kuilt says what it has read, and that takes a moment (#4908). */
    @Test
    fun leavingWaitsForTheFarEndToHaveTheGoodbye() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val board = Switchboard(setOf(KEY_SEAT_HOST, ann))
        val seamOfAnn = object : Seam by board.plug(ann) {
            override suspend fun flush(timeout: Duration): FlushOutcome {
                if (asksOnlyThisDevice()) return FlushOutcome.Unsupported
                delay(50.milliseconds)
                return FlushOutcome.Drained
            }
        }
        boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val room = boardRoom(board, ann, fakeKeyStore(1), SessionRole.Joiner, seam = seamOfAnn)
        runCurrent()
        val began = currentTime

        room.leave()

        assertAll(
            { assertEquals(1, board.sent(ann, KEY_SEAT_HOST).count { it is AdmitMessage.Goodbye }, "rig: she says it") },
            { assertEquals(50L, currentTime - began) },
        )
    }

    /**
     * Before a joiner is seated it may have answered several hosts, and any of them may be about to seat it. The
     * first can't be reached. The other is told all the same, and the seam is still asked to flush before it closes.
     */
    @Test
    fun aHostThatCannotBeToldKeepsNoOtherFromHearing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val gone = PeerId("gone")
        val here = PeerId("here")
        val link = FakeSeam(selfId = bob, initialPeers = setOf(bob, gone, here))
        var flushes = 0
        val seam = object : Seam by link {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                if (peer == gone && AdmitMessage.decode(payload) is AdmitMessage.Goodbye) throw PeerNotConnected(peer)
                link.sendTo(peer, payload)
            }

            override suspend fun flush(timeout: Duration): FlushOutcome {
                flushes++
                return link.flush(timeout)
            }
        }
        val room = boardRoom(Switchboard(setOf(bob)), bob, fakeKeyStore(2), SessionRole.Joiner, seam = seam)
        runCurrent()
        fun sentTo(peer: PeerId) = link.directed.filter { it.first == peer }.mapNotNull { AdmitMessage.decode(it.second) }
        val hello = (link.broadcasts + link.directed.map { it.second }).firstNotNullOf { AdmitMessage.decode(it) as? AdmitMessage.Hello }
        listOf(gone, here).forEachIndexed { index, host ->
            link.deliver(host, AdmitMessage.encode(handChallenge(hello, bob, host, fakeDeviceKey(20 + index), KEY_SEAT_ROOM.value)))
            runCurrent()
        }
        val answered = listOf(gone, here).map { host -> sentTo(host).any { it is AdmitMessage.Proof } }

        room.leave()

        assertAll(
            { assertEquals(listOf(true, true), answered, "rig: it answered both, the one that is gone first") },
            { assertEquals(1, sentTo(here).count { it is AdmitMessage.Goodbye }, "the one that is here hears it") },
            { assertEquals(1, flushes, "and the seam is asked to flush") },
        )
    }
}
