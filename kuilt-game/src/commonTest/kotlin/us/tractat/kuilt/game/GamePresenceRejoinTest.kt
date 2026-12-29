@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.EphemeralEntry
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A peer whose own slot says it left, when it has not, says again what it last declared (#3684). So does one whose
 * slot holds an entry from the future, which an earlier life wrote before the wall clock was set back (#4828).
 *
 * The vacate it answers is an earlier life's, still on the other peers' boards at a higher count than the new
 * instance's own. A wall clock that moves would put the new one above it at once (#4828), so here it stands still. [RejoinBeforeEvictionTest] has what that means for a voter's seat.
 */
class GamePresenceRejoinTest {

    /**
     * The old instance has left and is still connected, and the new one shares its slot. The new one
     * answers the old vacate once, and then both are quiet: a peer that left never answers, so neither
     * can keep the other writing. When the new one leaves too, that is the last word.
     */
    @Test
    fun `an instance that left and its successor settle and the successor can leave`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (hostSeam, oldSeam, newSeam) = seats(InMemoryLoom(), 3)
            val host = presence(hostSeam, seed = 1L)
            val old = presence(oldSeam, seed = 2L)
            old.declarePresent()
            old.declareVacate()
            advance(FRAME_TIME)
            fun slot() = host.slotOf(old.replica)
            assertEquals(EphemeralEntry("vacate", 2L), slot(), "rig: the host holds the old instance's vacate")

            val successor = presence(SeamAs(oldSeam.selfId, newSeam), seed = 3L)
            assertEquals(old.replica, successor.replica, "rig: both instances write one slot")
            successor.declarePresent()
            advance(FRAME_TIME)
            val answered = slot()
            advance(PAST_ANTI_ENTROPY)
            val settled = slot()

            successor.declareVacate()
            advance(FRAME_TIME)
            val left = slot()
            advance(PAST_ANTI_ENTROPY)

            assertAll(
                { assertEquals(EphemeralEntry("present", 3L), answered, "the successor answers the old vacate") },
                { assertEquals(answered, settled, "once") },
                { assertEquals(EphemeralEntry("vacate", 4L), left, "its own leave outranks that") },
                { assertEquals(left, slot(), "and nobody takes it back") },
            )
        }

    /** The answer is what this instance declared, not always "present". */
    @Test
    fun `a peer that left and returns to watch is seen as a spectator`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val (hostSeam, oldSeam) = seats(loom, 2)
            val host = presence(hostSeam, seed = 1L)
            val old = presence(oldSeam, seed = 2L)
            old.declarePresent()
            old.declareVacate()
            advance(FRAME_TIME)
            assertTrue(old.replica in host.vacaters(), "rig: the host holds the old instance's vacate")
            oldSeam.close()

            presence(loom.rejoin(oldSeam.selfId), seed = 3L).declareSpectate()
            advance(FRAME_TIME)

            assertEquals(setOf(old.replica), host.spectators())
        }

    /** The same return through [gameSpectate], to a host that has already freed his seat. */
    @Test
    fun `a voter who left can come back through gameSpectate`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val boards = mutableListOf<Pair<Seam, GamePresence>>()
            val table = riggedTable(seatCount = 2, seated = 2, ReturnPolicy.FullMembership, maxSpectators = 1) { raw, seed ->
                boards += raw to liveBoard(raw, seed)
                NodeId(raw.selfId.value)
            }
            val xavier = table.peers.single()
            val (oldSeam, oldBoard) = boards.single()
            oldBoard.declareVacate()
            advance(FRAME_TIME)
            assertNotNull(table.session.livenessMonitor).requestEvictionForTest(EvictionRequest.Vacated(xavier))
            advance(FRAME_TIME)
            assertEquals(setOf(table.hostId), table.node.membership.value.voters, "rig: his seat came free")
            oldSeam.close()

            val newSeam = table.loom.rejoin(oldSeam.selfId)
            backgroundScope.launch {
                backgroundScope.gameSpectate(
                    newSeam,
                    raftConfig = fastRaftConfig(seed = 3L),
                    presenceClock = monotonic(),
                    presenceRandom = Random(3L),
                    presenceWallClock = virtualWallClock(),
                )
            }
            advance(FRAME_TIME)

            assertEquals(setOf(xavier), table.node.membership.value.learners, "he is in the gallery")
        }

    /** Any peer can write any slot (#3080), so a vacate can also be one that nobody in it declared. */
    @Test
    fun `a peer answers a vacate forged in its name`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (hostSeam, victimSeam, forgerSeam) = seats(InMemoryLoom(), 3)
            val host = presence(hostSeam, seed = 1L)
            val victim = presence(victimSeam, seed = 2L)
            victim.declarePresent()
            val forger = rawBoard(forgerSeam, seed = 3L)
            advance(FRAME_TIME)

            assertTrue(forger.mutateOrSkip { board -> Patch(board.put(victim.replica, "vacate", FORGED_CLOCK)) }, "rig: forged")
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(EphemeralEntry("present", FORGED_CLOCK + 1), host.slotOf(victim.replica), "the victim outranks it") },
                { assertFalse(victim.hasLeft(), "and never left") },
            )

            forger.mutateOrSkip { board -> Patch(board.put(victim.replica, "vacate", FORGED_CLOCK * 2)) }
            advance(FRAME_TIME)

            assertEquals(EphemeralEntry("present", FORGED_CLOCK * 2 + 1), host.slotOf(victim.replica), "and does so every time")
        }

    /** Nothing is above the highest count, and one more than it would wrap to the lowest. */
    @Test
    fun `a peer whose slot holds the highest count goes on and changes nothing`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (hostSeam, victimSeam, forgerSeam) = seats(InMemoryLoom(), 3)
            val host = presence(hostSeam, seed = 1L)
            val victim = presence(victimSeam, seed = 2L)
            victim.declarePresent()
            val forger = rawBoard(forgerSeam, seed = 3L)
            advance(FRAME_TIME)

            forger.mutateOrSkip { board -> Patch(board.put(victim.replica, "vacate", Long.MAX_VALUE - 1)) }
            advance(FRAME_TIME)
            val answered = host.slotOf(victim.replica)
            victim.declareSpectate()
            advance(PAST_ANTI_ENTROPY)

            assertAll(
                { assertEquals(EphemeralEntry("present", Long.MAX_VALUE), answered, "the last count there is") },
                { assertEquals(answered, host.slotOf(victim.replica)) },
                { assertEquals(answered, victim.selfSlot(), "and his own board says what the others say") },
            )
        }

    /** The clock was set back, and the old entry reaches this instance only after it has declared twice. */
    @Test
    fun `an old entry from the future is outranked with the last thing declared`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val (otherSeam, oldSeam) = seats(loom, 2)
            val other = presence(otherSeam, seed = 1L)
            val old = presence(oldSeam, seed = 2L, wallClock = at(1.hours))
            old.declareHost()
            old.declareSpectatorsClosed()
            advance(FRAME_TIME)
            val oldEntry = assertNotNull(other.slotOf(old.replica), "rig: the other peer holds the old entry")
            oldSeam.close()

            val successor = presence(loom.rejoin(oldSeam.selfId), seed = 3L, wallClock = at(0.hours))
            successor.declareHost()
            successor.declareAdmissionClosed(setOf(NodeId("new")))
            val own = assertNotNull(successor.selfSlot())
            assertTrue(own.clock < oldEntry.clock, "rig: both declarations lose to the old entry")
            advance(FRAME_TIME)
            val answered = other.slotOf(old.replica)
            advance(PAST_ANTI_ENTROPY)

            assertAll(
                { assertEquals(EphemeralEntry(own.value, oldEntry.clock + 1), answered) },
                { assertEquals(answered, other.slotOf(old.replica), "once") },
                { assertEquals(answered, successor.selfSlot()) },
                { assertFalse(other.spectatorsClosed.value, "nothing of the old instance is left") },
            )
        }

    /**
     * Two live instances under one id, whose wall clocks stand behind everything on the board. Each finds the other's
     * entry in its future, and if each answered every such entry they would write for ever.
     */
    @Test
    fun `two live instances with slow clocks come to rest`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (otherSeam, firstSeam, secondSeam) = seats(InMemoryLoom(), 3)
            val other = presence(otherSeam, seed = 1L)
            val first = presence(firstSeam, seed = 2L)
            val second = presence(SeamAs(firstSeam.selfId, secondSeam, lag = FRAME_TIME), seed = 3L)
            assertEquals(first.replica, second.replica, "rig: both instances write one slot")

            first.declarePresent()
            advance(FRAME_TIME * 3)
            repeat(3) { round ->
                second.declareSpectate()
                advance(FRAME_TIME * 3)
                first.declarePresent()
                advance(FRAME_TIME * 3)
                val settled = first.selfSlot()
                advance(PAST_ANTI_ENTROPY)
                assertAll(
                    { assertEquals(settled, first.selfSlot(), "round $round: nobody wrote again") },
                    { assertEquals(settled, second.selfSlot(), "round $round") },
                    { assertEquals(settled, other.slotOf(first.replica), "round $round") },
                )
            }
        }

    /** An older build counts from 1 and knows no wall clock. It reads the higher count, whoever wrote it. */
    @Test
    fun `an older build's board takes the new entry over the old one`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val (olderSeam, oldSeam) = seats(loom, 2)
            val older = rawBoard(olderSeam, seed = 1L)
            val before = rawBoard(oldSeam, seed = 2L)
            val id = before.replica
            listOf("host", "host:sc").forEachIndexed { i, value -> before.mutateOrSkip { Patch(it.put(id, value, i + 1L)) } }
            advance(FRAME_TIME)
            assertEquals(EphemeralEntry("host:sc", 2L), older.state.value.entries[id], "rig: the entry before the update")
            oldSeam.close()

            val updated = presence(loom.rejoin(oldSeam.selfId), seed = 3L, wallClock = at(1.hours))
            updated.declarePresent()
            advance(FRAME_TIME)

            assertAll(
                { assertEquals("present", older.state.value.entries[id]?.value) },
                { assertEquals(updated.selfSlot(), older.state.value.entries[id]) },
            )
        }

    private fun TestScope.presence(seam: Seam, seed: Long, wallClock: Clock = STOPPED_WALL_CLOCK) =
        GamePresence(seam, backgroundScope, expectVirtualTime = true, clock = monotonic(), random = Random(seed), wallClock = wallClock)

    /** A wall clock that stands [afterEpoch] after 1970. */
    private fun at(afterEpoch: Duration): Clock = { Instant.fromEpochSeconds(0) + afterEpoch }.asClock()

    /** The replicated board with no [GamePresence] over it, for a forger or an older build: the test picks each count. */
    private fun TestScope.rawBoard(seam: Seam, seed: Long) = Quilter(
        seam = seam,
        initial = EphemeralMap.empty<String>(),
        valueSerializer = EphemeralMap.serializer(String.serializer()),
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = monotonic(),
        random = Random(seed),
    )

    private suspend fun InMemoryLoom.rejoin(id: PeerId): Seam =
        weave(Rendezvous.Existing(InMemoryTag("again"), selfId = id))

    /**
     * [link] under [selfId], for two live instances with one replica id. An [InMemoryLoom] refuses two
     * live seams with one id. [link]'s own id stays in `peers`, so what is sent to it is dropped. With a [lag], two
     * instances that answer each other for ever use up virtual time, so a test ends and says so.
     */
    private class SeamAs(
        override val selfId: PeerId,
        private val link: Seam,
        private val lag: Duration = Duration.ZERO,
    ) : Seam by link {
        override suspend fun broadcast(payload: ByteArray) {
            delay(lag)
            link.broadcast(payload)
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (peer != link.selfId) link.sendTo(peer, payload)
        }
    }

    private companion object {
        const val FORGED_CLOCK = 1_000L

        /** Two rounds of the default interval, so a timer that would start an exchange has fired. */
        val PAST_ANTI_ENTROPY = 2.minutes
    }
}
