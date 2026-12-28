package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class VersionRangeTest {
    @Test
    fun anUpsideDownRangeCannotBeMade() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { VersionRange(oldest = 25, newest = 24) } },
            { assertNull(VersionRange.ofOrNull(oldest = 25, newest = 24)) },
            // The controls: one version alone is a range, by either way of making it.
            { assertEquals(24, VersionRange(24, 24).oldest) },
            { assertEquals(VersionRange(24, 24), VersionRange.ofOrNull(24, 24)) },
        )
    }

    /** Asked both ways round, since either end may be the one that asks. */
    @Test
    fun rangesMeetWhenOneVersionIsInBoth() {
        val mine = VersionRange(25, 30)
        val rows = listOf(
            VersionRange(25, 30) to true,
            VersionRange(20, 25) to true,
            VersionRange(30, 40) to true,
            VersionRange(27, 28) to true,
            VersionRange(1, 99) to true,
            VersionRange(20, 24) to false,
            VersionRange(31, 40) to false,
        )
        assertAll(
            *rows.flatMap<_, () -> Unit> { (theirs, meet) ->
                listOf(
                    { assertEquals(meet, mine.meets(theirs), "$mine and $theirs") },
                    { assertEquals(meet, theirs.meets(mine), "$theirs and $mine") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun aRangeIsItsTwoEnds() {
        assertAll(
            { assertEquals(VersionRange(22, 24), VersionRange(22, 24)) },
            { assertEquals(VersionRange(22, 24).hashCode(), VersionRange(22, 24).hashCode()) },
            { assertNotEquals(VersionRange(22, 24), VersionRange(22, 25)) },
            { assertNotEquals(VersionRange(22, 24), VersionRange(23, 24)) },
            { assertEquals("22..24", VersionRange(22, 24).toString()) },
        )
    }
}
