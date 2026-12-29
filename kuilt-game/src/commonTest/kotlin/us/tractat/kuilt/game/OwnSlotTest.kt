package us.tractat.kuilt.game

import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A write to a peer's own slot can be refused after it was worked out, and then the board is as it was. */
class OwnSlotTest {
    private val me = ReplicaId("me")
    private val slot = OwnSlot(me, Random(1))
    private var board = EphemeralMap.empty<String>()

    @Test
    fun `a refused value is not what this instance last said`() {
        write { "host" }
        refused { "host:sc" }
        var last: String? = null
        slot.declare(board, now = 3) {
            last = slot.lastValue
            null
        }
        assertEquals("host", last)
    }

    @Test
    fun `an old entry is answered with what was written and not with what was refused`() {
        write { "host" }
        refused { "host:sc" }
        write { null }
        othersWrite("spectate")
        answer()
        assertEquals("host", value())
    }

    /** The slot is then past the count of the refused write, though no board ever held it. It is the last thing the app asked for. */
    @Test
    fun `an old entry right after a refused write is answered with the refused value`() {
        write { "host" }
        refused { "host:sc" }
        othersWrite("spectate")
        answer()
        assertEquals("host:sc", value())
    }

    @Test
    fun `an answer that was refused does not count`() {
        write { "host" }
        othersWrite("spectate")
        repeat(OwnSlot.MAX_ANSWERS * 2) { assertNotNull(slot.answer(board, now = 0), "refused, and tried again") }
        answer()
        assertEquals("host", value())
    }

    @Test
    fun `four old entries are answered and a fifth is not`() {
        write { "host" }
        repeat(OwnSlot.MAX_ANSWERS) { n ->
            othersWrite("spectate")
            answer()
            assertEquals("host", value(), "entry $n")
        }
        othersWrite("spectate")
        assertNull(slot.answer(board, now = 0))
    }

    @Test
    fun `a vacate is answered each time`() {
        write { "host" }
        repeat(OwnSlot.MAX_ANSWERS * 3) { n ->
            othersWrite("vacate")
            answer()
            assertEquals("host", value(), "vacate $n")
        }
    }

    /** The clock wins if it is ahead, and otherwise the count goes up by a random step of up to a second. */
    @Test
    fun `a count follows the clock and never goes back`() {
        write(now = 5_000) { "present" }
        val fromTheClock = countNow()
        val steps = List(50) {
            val before = countNow()
            write(now = 10) { "present" }
            countNow() - before
        }
        assertAll(
            { assertEquals(5_000, fromTheClock) },
            { assertEquals(emptyList(), steps.filter { it !in 1..OwnSlot.MAX_STEP }) },
            { assertEquals(steps.size, steps.toSet().size, "at random: $steps") },
        )
    }

    private fun write(now: Long = 0, next: () -> String?) {
        slot.declare(board, now, next)?.let(::land)
    }

    private fun refused(next: () -> String) = assertNotNull(slot.declare(board, now = 0, next))

    private fun answer() = land(assertNotNull(slot.answer(board, now = 0)))

    /** Above what is there, and above a refused write too. */
    private fun othersWrite(value: String) = land(Patch(board.put(me, value, countNow() + 2 * OwnSlot.MAX_STEP)))

    private fun land(patch: Patch<EphemeralMap<String>>) {
        board = board.piece(patch)
    }

    private fun value() = board.entries[me]?.value

    private fun countNow() = board.entries[me]?.clock ?: 0L
}
