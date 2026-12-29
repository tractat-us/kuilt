@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * An entry of an earlier life that reaches this one late, or while this one declares something (#4828).
 * [PresenceBoardModelTest] has such cases at random, and [RestartedPeerTest] what they cost a player.
 */
class OldPresenceEntryTest {

    // ── it arrives late ──

    /** The clock went 10 s back, so the old entry was ahead when the new life began. It arrives when the clock has passed it. */
    @Test
    fun `an old entry that the clock has passed meanwhile is answered`() = test {
        val other = life("other")
        val old = life("me")
        old.board.declareSpectate()
        advance(1.seconds)
        old.dies()
        advance(4.seconds)
        net.cut("me", "other")
        val new = life("me", clockSetBack = 10.seconds)
        new.board.declarePresent()
        advance(6.seconds)
        net.joinAll()
        advance(PAST_ANTI_ENTROPY)
        assertEquals(listOf("present", "present"), valuesOn(new, other))
    }

    @Test
    fun `a player whose clock was set back meets the host late and gets his seat`() = test {
        assertEquals("in the game", joinsLate(clockSetBack = 3.seconds))
    }

    @Test
    fun `a player whose clock went on meets the host late and gets his seat`() = test {
        assertEquals("in the game", joinsLate(clockSetBack = Duration.ZERO))
    }

    /** He watched, restarts to play, and is alone for 4 s before he meets the host, which holds his old entry. */
    private suspend fun Boards.joinsLate(clockSetBack: Duration): String {
        val hostSeam = net.open("host")
        val old = life("me", onPresenceChannel = true)
        val background = test.backgroundScope
        background.async {
            background.gameHost(
                hostSeam,
                peerCount = 3,
                returnAt = ReturnPolicy.Quorum,
                raftConfig = fastRaftConfig(5),
                clock = { wallClock().now() },
                presenceClock = test.monotonic(),
                presenceRandom = Random(5),
            )
        }
        old.board.declareSpectate()
        advance(1.seconds)
        old.dies()
        net.cut("me", "host")
        val seam = net.open("me")
        val joined = background.async {
            background.gameJoin(
                seam,
                raftConfig = fastRaftConfig(6),
                presenceClock = test.monotonic(),
                presenceRandom = Random(6),
                presenceWallClock = wallClock(clockSetBack),
            )
        }
        advance(4.seconds)
        net.joinAll()
        advance(5.seconds)
        return if (!joined.isCompleted) "still waiting" else joined.getCompletionExceptionOrNull()?.toString() ?: "in the game"
    }

    /** Two boards that were apart hold two old entries, both ahead of the new clock, and the lower one comes first. */
    @Test
    fun `a second old entry is answered too`() = test {
        val a = life("a")
        val b = life("b")
        val old = life("me")
        old.board.declarePresent()
        advance(1.seconds)
        net.cut("me", "a")
        net.cut("a", "b")
        old.board.declareSpectate()
        advance(1.seconds)
        old.dies()
        net.cut("me", "b")
        net.join("me", "a")
        val new = life("me", clockSetBack = 1.hours)
        new.board.declareHost()
        advance(1.seconds)
        assertEquals(listOf("host", "spectate"), valuesOn(a, b), "rig: the first has been answered")
        net.joinAll()
        advance(PAST_ANTI_ENTROPY)
        assertEquals(listOf("host", "host", "host"), valuesOn(new, a, b))
    }

    // ── two lives write above one old entry ──

    /**
     * Boards A and B, which are apart, hold one old entry that is ahead. One life meets only A and dies, and the next meets only B.
     * With a step of one, both would write the same count, and A and B would differ for good.
     */
    @Test
    fun `a dead life and the next one do not write the same count`() = test {
        val a = life("a")
        val b = life("b")
        val ahead = life("me", clockSetBack = -(1.hours))
        ahead.board.declareHost()
        advance(1.seconds)
        ahead.dies()
        net.cut("a", "b")
        net.cut("me", "b")
        val second = life("me")
        second.board.declareSpectate()
        advance(1.seconds)
        second.dies()
        net.cut("me", "a")
        net.join("me", "b")
        val third = life("me")
        third.board.declarePresent()
        advance(1.seconds)
        val apart = listOf(a, b).map { it.board.slotOf(ME)?.clock }
        assertEquals(2, apart.toSet().size, "rig: they differ, or no board could tell which came first")
        net.joinAll()
        advance(PAST_ANTI_ENTROPY)
        assertEquals(1, valuesOn(third, a, b).toSet().size, "the boards agree")
        assertEquals(listOf("present", "present", "present"), valuesOn(third, a, b))
    }

    /** Nobody has the old entry to answer it with: each side has only its own. The count itself has to tell the two apart. */
    @Test
    fun `a life that begins within the same second is above the last one`() = test {
        val other = life("other")
        val old = life("me")
        old.board.declareSpectate()
        advance(1.milliseconds)
        old.dies()
        net.cut("me", "other")
        val new = life("me")
        new.board.declarePresent()
        val before = other.board.slotOf(ME)?.clock ?: 0L
        val after = new.board.selfSlot()?.clock ?: 0L
        net.joinAll()
        advance(PAST_ANTI_ENTROPY)
        assertAll(
            { assertTrue(after > before, "$after is above $before") },
            { assertEquals(listOf("present", "present"), valuesOn(new, other)) },
        )
    }

    // ── a host declares while an old entry stands ──

    /** The old life had closed its gallery too, so its mark stands on the board. This life has to write its own all the same. */
    @Test
    fun `a gallery closed under an old mark stays closed`() = test {
        val (other, new) = hostUnderAnOldEntry { declareSpectatorsClosed() }
        new.whenTheOldEntryArrives { declareSpectatorsClosed() }
        assertEquals("host:sc", other.board.slotOf(ME)?.value)
    }

    @Test
    fun `a gallery closed under an old mark stays closed when the table fills`() = test {
        val (other, new) = hostUnderAnOldEntry { declareSpectatorsClosed() }
        new.whenTheOldEntryArrives {
            declareSpectatorsClosed()
            declareAdmissionClosed(setOf(NodeId("me")))
        }
        assertAll(
            { assertTrue(other.board.spectatorsClosed.value, "the mark: ${other.board.slotOf(ME)}") },
            { assertEquals(setOf(NodeId("me")), other.board.admissionClosed.value) },
        )
    }

    /** This life's table was full, and the old entry says what it now declares: that a seat is free. */
    @Test
    fun `a table opened under an old entry stays open`() = test {
        val (other, new) = hostUnderAnOldEntry { }
        new.board.declareAdmissionClosed(setOf(NodeId("me")))
        new.whenTheOldEntryArrives { declareAdmissionOpen() }
        assertEquals("host", other.board.slotOf(ME)?.value)
    }

    /** The mark on the board is the old life's. This life's gallery is open. */
    @Test
    fun `an old mark does not close this life's gallery`() = test {
        val (other, new) = hostUnderAnOldEntry { declareSpectatorsClosed() }
        new.whenTheOldEntryArrives { declareAdmissionClosed(setOf(NodeId("me"))) }
        assertAll(
            { assertEquals(setOf(NodeId("me")), other.board.admissionClosed.value) },
            { assertEquals(false, other.board.spectatorsClosed.value) },
        )
    }

    /** What the gallery's mark goes on is what this life said of its table, not what the old one did. */
    @Test
    fun `an old full table does not come back with the gallery's mark`() = test {
        val (other, new) = hostUnderAnOldEntry { declareAdmissionClosed(setOf(NodeId("old"))) }
        new.whenTheOldEntryArrives { declareSpectatorsClosed() }
        assertEquals("host:sc", other.board.slotOf(ME)?.value)
    }

    /** A host whose clock was set back has declared itself, and the other peer holds what [oldLife] left there. */
    private fun Boards.hostUnderAnOldEntry(oldLife: GamePresence.() -> Unit): Pair<Life, Life> {
        val other = life("other")
        val old = life("me")
        old.board.declareHost()
        old.board.oldLife()
        advance(1.seconds)
        old.dies()
        return other to life("me", clockSetBack = 1.hours).also { it.board.declareHost() }
    }

    private inner class Life(private val boards: Boards, val seam: PresenceNet.NetSeam, private val scope: CoroutineScope, val board: GamePresence) {
        fun dies() {
            scope.cancel()
            seam.dies()
        }

        /** Runs [then] when the old entry is on this board, and this life has not answered it yet. */
        fun whenTheOldEntryArrives(then: GamePresence.() -> Unit) {
            val own = board.selfSlot()
            var ran = false
            seam.afterFrame = {
                if (!ran && board.selfSlot() != own) {
                    ran = true
                    board.then()
                }
            }
            boards.advance(PAST_ANTI_ENTROPY)
            assertTrue(ran, "rig: the old entry came")
        }
    }

    private inner class Boards(val test: TestScope) {
        val net = PresenceNet(test.backgroundScope)
        private var lives = 0L

        fun advance(duration: Duration) = test.advance(duration)

        fun wallClock(setBack: Duration = Duration.ZERO): Clock =
            { Instant.fromEpochSeconds(1_800_000_000) + test.testScheduler.currentTime.milliseconds - setBack }.asClock()

        fun life(id: String, clockSetBack: Duration = Duration.ZERO, onPresenceChannel: Boolean = false): Life {
            val parent = test.backgroundScope.coroutineContext
            val scope = CoroutineScope(parent + SupervisorJob(parent.job))
            val seam = net.open(id)
            val board = GamePresence(
                if (onPresenceChannel) MuxSeam(seam, scope).channel(PRESENCE_CHANNEL) else seam,
                scope,
                expectVirtualTime = true,
                clock = test.monotonic(),
                random = Random(++lives),
                wallClock = wallClock(clockSetBack),
            )
            return Life(this, seam, scope, board)
        }

        fun valuesOn(vararg lives: Life): List<String?> = lives.map { it.board.slotOf(ME)?.value }
    }

    private fun test(body: suspend Boards.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Boards(this).body() }

    private companion object {
        val ME = ReplicaId("me")

        /** Several rounds of the anti-entropy, for the boards that were apart. */
        val PAST_ANTI_ENTROPY = 6.minutes
    }
}
