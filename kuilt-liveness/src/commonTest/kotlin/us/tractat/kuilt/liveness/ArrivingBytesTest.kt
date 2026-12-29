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

    private fun looks(most: Long, vararg seen: Pair<Long?, Int>): List<Boolean> {
        val bytes = ArrivingBytes(most)
        bytes.grew(0, 0, now = 0)
        return seen.mapIndexed { look, (arrived, frames) -> bytes.grew(arrived, frames.toLong(), now = look * 5_000L) }
    }
}
