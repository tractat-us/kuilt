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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A peer whose own slot says it left, when it has not, says again what it last declared (#3684). So does one whose
 * slot holds an entry of an earlier life, up to four times (#4828).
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
            val oldVacate = slot()
            assertEquals("vacate", oldVacate?.value, "rig: the host holds the old instance's vacate")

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
                { assertOutranks("present", oldVacate, answered, "the successor answers the old vacate") },
                { assertEquals(answered, settled, "once") },
                { assertOutranks("vacate", answered, left, "its own leave outranks that") },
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

            // More often than it answers an old entry that is no vacate.
            repeat(OwnSlot.MAX_ANSWERS * 2) { n ->
                var forged = 0L
                forger.mutateOrSkip { board ->
                    forged = assertNotNull(board.entries[victim.replica]).clock + 1
                    Patch(board.put(victim.replica, "vacate", forged))
                }
                advance(FRAME_TIME)
                assertOutranks("present", EphemeralEntry("vacate", forged), host.slotOf(victim.replica), "vacate $n")
            }
            assertFalse(victim.hasLeft(), "he never left")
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
                { assertOutranks(own.value, oldEntry, answered, "the last thing declared") },
                { assertEquals(answered, other.slotOf(old.replica), "once") },
                { assertEquals(answered, successor.selfSlot()) },
                { assertFalse(other.spectatorsClosed.value, "nothing of the old instance is left") },
            )
        }

    /**
     * Two live instances under one id. Each takes the other's entry for an old one, and if each answered every such entry
     * they would write for ever. With as many answers left to each, the one that declared later has the last word: it had
     * met the other's entry, so it counted higher, whatever its clock said.
     */
    @Test
    fun `two live instances come to rest and the later one has the last word`() = twoLiveInstances(secondClock = 1.hours)

    @Test
    fun `the later one has the last word with a clock an hour behind`() = twoLiveInstances(secondClock = 0.hours)

    @Test
    fun `the later one has the last word with a clock an hour ahead`() = twoLiveInstances(secondClock = 2.hours)

    /** The first one's clock stands at 1 h. */
    private fun twoLiveInstances(secondClock: Duration) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (otherSeam, firstSeam, secondSeam) = seats(InMemoryLoom(), 3)
            val other = presence(otherSeam, seed = 1L)
            val first = presence(firstSeam, seed = 2L, wallClock = ticking(1.hours))
            val second = presence(SeamAs(firstSeam.selfId, secondSeam, lag = FRAME_TIME), seed = 3L, wallClock = ticking(secondClock))
            assertEquals(first.replica, second.replica, "rig: both instances write one slot")
            fun everywhere() = listOf(first.selfSlot(), second.selfSlot(), other.slotOf(first.replica))

            first.declarePresent()
            advance(SETTLED)
            second.declareSpectate()
            advance(SETTLED)
            val settled = everywhere()
            advance(FRAME_TIME * 10)
            assertEquals(settled, everywhere(), "they are at rest")
            advance(PAST_ANTI_ENTROPY)
            assertAll(
                { assertEquals(listOf("spectate", "spectate", "spectate"), settled.map { it?.value }, "the later one") },
                { assertEquals(settled, everywhere(), "and stay so") },
            )

            // Neither has an answer left.
            first.declareHost()
            advance(SETTLED)
            assertEquals(listOf("host", "host", "host"), everywhere().map { it?.value }, "and now it is the first one")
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

    private fun assertOutranks(value: String?, before: EphemeralEntry<String>?, after: EphemeralEntry<String>?, why: String) {
        assertEquals(value, after?.value, why)
        assertTrue(assertNotNull(after).clock > assertNotNull(before).clock, "$why: $after is above $before")
    }

    private fun TestScope.presence(seam: Seam, seed: Long, wallClock: Clock = STOPPED_WALL_CLOCK) =
        GamePresence(seam, backgroundScope, expectVirtualTime = true, clock = monotonic(), random = Random(seed), wallClock = wallClock)

    /** A wall clock that stands [afterEpoch] after 1970. */
    private fun at(afterEpoch: Duration): Clock = { Instant.fromEpochSeconds(0) + afterEpoch }.asClock()

    /** A wall clock that stood [afterEpoch] after 1970 when the test began. */
    private fun TestScope.ticking(afterEpoch: Duration): Clock =
        { Instant.fromEpochMilliseconds(testScheduler.currentTime) + afterEpoch }.asClock()

    /** The replicated board with no [GamePresence] over it, for a forger or an older build: the test picks each count. */
    private fun TestScope.rawBoard(seam: Seam, seed: Long) = Quilter(
        seam = seam,
        initial = EphemeralMap.empty<String>(),
        valueSerializer = EphemeralMap.serializer(String.serializer()),
        scope = backgroundScope,
        // As a [GamePresence] does, so that both write the slot of one player.
        replica = ReplicaId(seam.selfId.value),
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
        /** Two instances have answered each other as often as they do. */
        val SETTLED = 1.seconds

        /** Two rounds of the default interval, so a timer that would start an exchange has fired. */
        val PAST_ANTI_ENTROPY = 2.minutes
    }
}
