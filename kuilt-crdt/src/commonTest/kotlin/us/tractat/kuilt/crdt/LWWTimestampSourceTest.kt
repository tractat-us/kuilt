package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal class LWWTimestampSourceTest {
    private val me = ReplicaId("me")
    private var now = 1_000L
    private val source = LWWTimestampSource { now }

    private fun take(count: Int): List<Long> = List(count) { source.next() }

    @Test
    fun aSecondWriteInTheSameMillisecondIsKept() {
        val empty = LWWMap.empty<String, String>()
        val bare = empty.piece { it.set(me, now, "k", "first") }.piece { it.set(me, now, "k", "second") }
        val stamped = empty
            .piece { it.set(me, source.next(), "k", "first") }
            .piece { it.set(me, source.next(), "k", "second") }
        assertAll(
            // The control: stamped straight from the clock, the second write is the one that is lost.
            { assertEquals("first", bare["k"]) },
            { assertEquals("second", stamped["k"]) },
        )
    }

    @Test
    fun timestampsFollowTheClockWhenItMoves() {
        val still = take(3)
        now = 5_000L
        assertEquals(listOf(1_000L, 1_001L, 1_002L, 5_000L, 5_001L), still + take(2))
    }

    @Test
    fun aClockThatJumpsAheadAndComesBackLeavesTimestampsAheadUntilItCatchesUp() {
        now = 9_000L
        val ahead = take(1)
        now = 1_000L
        val back = take(2)
        now = 9_500L
        assertEquals(listOf(9_000L, 9_001L, 9_002L, 9_500L), ahead + back + take(1))
    }

    @Test
    fun atTheLargestLongItThrowsRatherThanRepeat() {
        now = Long.MAX_VALUE
        assertEquals(Long.MAX_VALUE, source.next())
        now = 1_000L
        assertFailsWith<ArithmeticException> { source.next() }
    }

    @Test
    fun theLowestClockReadingStillBeatsAnEmptyRegister() {
        now = Long.MIN_VALUE
        assertTrue(source.next() > LWWRegister.empty<String>().timestamp)
    }

    @Test
    fun aRestartWithTheClockSetBackRepeatsATimestampUnlessToldTheMap() {
        val stored = LWWMap.empty<String, String>().piece { it.set(me, source.next(), "k", "before") }
        now = 999L
        val forgetful = LWWTimestampSource { now }
        val told = LWWTimestampSource { now }.apply { advancePast(stored) }
        assertAll(
            // The hazard the KDoc names: 999, then 1000 again.
            { assertEquals(listOf(999L, 1_000L), List(2) { forgetful.next() }) },
            { assertEquals(1_001L, told.next()) },
        )
    }

    @Test
    fun advancingPastAMapCountsRemovalsAndOtherReplicas() {
        val map = LWWMap.empty<String, String>()
            .piece { it.set(me, 2_000L, "mine", "v") }
            .piece { it.remove(ReplicaId("peer"), 7_000L, "theirs") }
        source.advancePast(map)
        assertEquals(7_001L, source.next())
    }

    /** Why the KDoc says to store this replica's own last timestamp when a peer's clock is not trusted. */
    @Test
    fun aPeersCellAtTheLargestLongStopsASourceToldTheMapButNotOneToldItsOwnTimestamp() {
        val own = source.next()
        val stored = LWWMap.empty<String, String>()
            .piece { it.set(me, own, "mine", "v") }
            .piece { it.set(ReplicaId("peer"), Long.MAX_VALUE, "theirs", "v") }
        val toldTheMap = LWWTimestampSource { now }.apply { advancePast(stored) }
        val toldItsOwn = LWWTimestampSource { now }.apply { advancePast(own) }
        assertAll(
            { assertFailsWith<ArithmeticException> { toldTheMap.next() } },
            { assertEquals(own + 1, toldItsOwn.next()) },
        )
    }

    @Test
    fun advancingPastAnythingAlreadyPassedChangesNothing() {
        take(1)
        source.advancePast(10L)
        source.advancePast(LWWMap.empty<String, String>())
        assertEquals(1_001L, source.next())
    }
}
