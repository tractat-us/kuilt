package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.composite.CompositeOrderModel.Broken
import us.tractat.kuilt.core.composite.CompositeOrderModel.Rules
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every way a few sends can go over two plies, for the design in `docs/architecture/composite-order.md` (#4518).
 *
 * A model of rules and not of `CompositeSeam`: it runs no production code. [Rules.today] is its control. It has
 * to find the faults that `CompositeSequenceTest` measures, or a pass for the design would mean nothing.
 */
class CompositeOrderModelTest {
    @Test
    fun todaysRulesBreakInTheWaysThatWereMeasured() {
        val found = CompositeOrderModel(Rules.today).explore(maxCalls = 3, steady = true)
        assertEquals(setOf(Broken.DROPPED, Broken.STUCK, Broken.HELD_BY_A_SLOW_PLY), found.broken.keys, found.toString())
    }

    /** One count for broadcasts and one for `sendTo`s, with nothing between them. */
    @Test
    fun twoSeparateCountsLoseTheOrder() {
        val found = CompositeOrderModel(Rules.designed.copy(numbers = Numbers.TWO_COUNTS)).explore(CALLS)
        assertTrue(Broken.REORDERED in found.broken, found.toString())
    }

    /** Order kept, but each `sendTo` on one ply only: what follows waits for that ply, and for good if the frame is gone. */
    @Test
    fun aSendToOnOnePlyHoldsUpWhatFollows() {
        val found = CompositeOrderModel(Rules.designed.copy(sendToOnEveryPly = false)).explore(CALLS)
        assertEquals(setOf(Broken.HELD_BY_A_SLOW_PLY, Broken.STUCK), found.broken.keys, found.toString())
    }

    /** Without the list of plies in the announcement, a frame on a ply the receiver has not heard of yet is given up. */
    @Test
    fun aReceiverThatIsNotToldOfEveryPlyDropsALateFrame() {
        val found = CompositeOrderModel(Rules.designed.copy(announcesPlies = false)).explore(CALLS)
        assertEquals(setOf(Broken.DROPPED), found.broken.keys, found.toString())
    }

    @Test
    fun theDesignBreaksNothing() {
        val found = CompositeOrderModel(Rules.designed).explore(CALLS)
        assertAll(
            { assertEquals(emptyMap(), found.broken, found.toString()) },
            { assertTrue(found.everyKindOfEvent, "the search never reached some event: $found") },
        )
    }

    /** The one loss the design leaves: the sender has cut a link, and X first hears of it afterwards. */
    @Test
    fun aLinkFirstHeardOfAfterTheSenderCutItCanStillLoseAFrame() {
        val found = CompositeOrderModel(Rules.designed, ghosts = true).explore(CALLS)
        assertEquals(setOf(Broken.DROPPED), found.broken.keys, found.toString())
    }

    private companion object {
        /** The design was also run once with 3, for 2,317,246 states and no fault. That takes 16 s, so it is not kept. */
        const val CALLS = 2
    }
}
