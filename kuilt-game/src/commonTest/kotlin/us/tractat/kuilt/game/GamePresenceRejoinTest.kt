@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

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
import kotlin.time.Duration.Companion.minutes

/**
 * A peer whose own slot says it left, when it has not, says again what it last declared (#3684).
 *
 * The vacate it answers is an earlier life's, still on the other peers' boards at a higher clock than a
 * new board starts from. [RejoinBeforeEvictionTest] has what that means for a voter's seat.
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
            val forger = Quilter(
                seam = forgerSeam,
                initial = EphemeralMap.empty<String>(),
                valueSerializer = EphemeralMap.serializer(String.serializer()),
                scope = backgroundScope,
                config = QuilterConfig(expectVirtualTime = true),
                clock = monotonic(),
                random = Random(3L),
            )
            advance(FRAME_TIME)

            assertTrue(forger.mutateOrSkip { board -> Patch(board.put(victim.replica, "vacate", FORGED_CLOCK)) }, "rig: forged")
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(EphemeralEntry("present", FORGED_CLOCK + 1), host.slotOf(victim.replica), "the victim outranks it") },
                { assertFalse(victim.hasLeft(), "and never left") },
            )
        }

    private fun TestScope.presence(seam: Seam, seed: Long) =
        GamePresence(seam, backgroundScope, expectVirtualTime = true, clock = monotonic(), random = Random(seed))

    private suspend fun InMemoryLoom.rejoin(id: PeerId): Seam =
        weave(Rendezvous.Existing(InMemoryTag("again"), selfId = id))

    /**
     * [link] under [selfId], for two live instances with one replica id. An [InMemoryLoom] refuses two
     * live seams with one id. [link]'s own id stays in `peers`, so what is sent to it is dropped.
     */
    private class SeamAs(override val selfId: PeerId, private val link: Seam) : Seam by link {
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
