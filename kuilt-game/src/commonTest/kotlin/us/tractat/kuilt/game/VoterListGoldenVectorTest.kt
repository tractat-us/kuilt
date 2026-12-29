@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The committed text a game puts in its presence slot (#2557). Once the seats are taken, the host's
 * slot holds the voters: a CBOR list in hex, behind a prefix. Every other declaration is a word.
 *
 * The board that carries the slot is an `EphemeralMap`, which `:kuilt-crdt` pins.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a player on
 * the last release does with the new text, and what this build does with that release's. If they
 * can no longer read each other, the wire needs a new version or the change needs another shape.
 * Only then write the new vector, and keep the old text in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class VoterListGoldenVectorTest {

    private val server = NodeId("server-b")
    private val player = NodeId("player-1")

    /** The voters are written in the set's own order, so two equal sets can differ on the wire. Both read the same. */
    @Test
    fun aVoterListIsItsCommittedTextBothWays() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // A name that holds the marks around it, which the hex keeps apart.
        val awkward = NodeId("player, :sc")
        val lists = listOf(
            VOTERS to linkedSetOf(server, player),
            VOTERS_OTHER_ORDER to linkedSetOf(player, server),
            ONE_VOTER to setOf(awkward),
            NO_VOTERS to emptySet(),
        )
        assertAll(
            { assertEquals(lists[0].second, lists[1].second) },
            *lists.map { (hex, voters) ->
                {
                    val presence = presence()
                    presence.declareAdmissionClosed(voters)
                    assertEquals("admission-closed:$hex", presence.selfSlot()?.value)
                    assertEquals(voters.map { it.value }, decodeVoterList(hex))
                    assertEquals(voters, presence.admissionClosed.value)
                }
            }.toTypedArray(),
        )
    }

    @Test
    fun everyDeclarationIsItsCommittedText() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // wire vectors: what a game declares
        assertAll(
            { assertEquals("host", slotAfter { declareHost() }) },
            { assertEquals("present", slotAfter { declarePresent() }) },
            { assertEquals("spectate", slotAfter { declareSpectate() }) },
            { assertEquals("vacate", slotAfter { declareVacate() }) },
            { assertEquals("host", slotAfter { declareAdmissionOpen() }) },
            { assertEquals("host:sc", slotAfter { declareSpectatorsClosed() }) },
            {
                assertEquals(
                    "admission-closed:$VOTERS:sc",
                    slotAfter {
                        declareSpectatorsClosed()
                        declareAdmissionClosed(linkedSetOf(server, player))
                    },
                )
            },
        )
        // end of wire vectors
    }

    private fun TestScope.slotAfter(declare: GamePresence.() -> Unit): String? =
        presence().apply(declare).selfSlot()?.value

    private fun TestScope.presence() = GamePresence(
        FakeSeam(),
        backgroundScope,
        expectVirtualTime = true,
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(1),
        wallClock = STOPPED_WALL_CLOCK,
    )

    private companion object {
        // wire vectors: the voters of a game
        const val VOTERS = "9f687365727665722d6268706c617965722d31ff"
        const val VOTERS_OTHER_ORDER = "9f68706c617965722d31687365727665722d62ff"
        const val ONE_VOTER = "9f6b706c617965722c203a7363ff"
        const val NO_VOTERS = "9fff"
        // end of wire vectors
    }
}
