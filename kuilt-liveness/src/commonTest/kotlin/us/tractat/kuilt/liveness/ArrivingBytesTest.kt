package us.tractat.kuilt.liveness

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/** What [ArrivingBytes] takes for a sign of life. */
class ArrivingBytesTest {
    @Test
    fun onlyGrowthCounts() = assertEquals(listOf(true, false, true), looks(most = 100, 10L to 0, 10L to 0, 11L to 0))

    @Test
    fun aSeamThatCannotTellSaysNothing() = assertEquals(listOf(false, false), looks(most = 100, null to 0, null to 1))

    /** The peer came back on a new link, or the seam moved to one: its count starts again, and what it says now has come since. */
    @Test
    fun aLowerNumberIsANewStartAndNotSilence() = assertEquals(listOf(true, true, false, true), looks(most = 100, 50L to 0, 3L to 0, 3L to 0, 4L to 0))

    @Test
    fun aCountThatStartsAgainAtNothingIsNoSignYet() = assertEquals(listOf(true, false, true), looks(most = 100, 50L to 0, 0L to 0, 1L to 0))

    @Test
    fun onlySoManyBytesCountWithoutAWholeFrame() =
        assertAll(
            { assertEquals(listOf(true, true, false, false), looks(most = 100, 60L to 0, 100L to 0, 101L to 0, 200L to 0)) },
            { assertEquals(listOf(true, true, true, false), looks(most = 100, 60L to 0, 100L to 1, 200L to 1, 201L to 1), "a whole frame starts it again") },
        )

    /** Else a link that is replaced again and again would keep a hung app for ever. */
    @Test
    fun aNewStartDoesNotStartTheLimitAgain() = assertEquals(listOf(true, true, false), looks(most = 100, 60L to 0, 40L to 0, 50L to 0))

    /** Else a detector that starts on a link that has carried much already would take nothing for a sign. */
    @Test
    fun whatCameBeforeTheFirstLookDoesNotUseUpTheLimit() {
        val bytes = ArrivingBytes(most = 100)
        bytes.grew(5_000, 0, now = 0)
        assertEquals(true, bytes.grew(5_100, 0, now = 5_000))
    }

    @Test
    fun anyNumberCountsForTwoMinutesAndThenOnlyAFairRate() {
        val few = ArrivingBytes()
        few.grew(0, 0, now = 0)
        val enough = ArrivingBytes()
        enough.grew(0, 0, now = 0)
        fun looks(bytes: ArrivingBytes, perLook: Long) = (1..60L).filter { bytes.grew(it * perLook, 0, now = it * 5_000) }.map { it * 5 }
        assertAll(
            { assertEquals(120, looks(few, 20).last(), "seconds") },
            { assertEquals(300, looks(enough, 5 * LEAST_BYTES_PER_SECOND).last(), "seconds") },
        )
    }

    @Test
    fun noRateCountsForMoreThanTenMinutesWithoutAWholeFrame() {
        val bytes = ArrivingBytes()
        bytes.grew(0, 0, now = 0)
        val counted = (1..200L).filter { bytes.grew(it * 50_000, if (it < 150) 0 else 1, now = it * 5_000) }.map { it * 5 }
        assertEquals((5L..600 step 5) + (750L..1_000 step 5), counted, "a whole frame at 750 s starts it again")
    }

    private fun looks(most: Long, vararg seen: Pair<Long?, Int>): List<Boolean> {
        val bytes = ArrivingBytes(most)
        bytes.grew(0, 0, now = 0)
        return seen.mapIndexed { look, (arrived, frames) -> bytes.grew(arrived, frames.toLong(), now = look * 5_000L) }
    }
}
