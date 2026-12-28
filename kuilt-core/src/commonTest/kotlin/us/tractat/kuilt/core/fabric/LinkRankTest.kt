package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which of two links is kept. */
class LinkRankTest {
    private fun said(nonce: Int, drops: Long = 0) = ReplaceableSettings(meshNonce(nonce.toByte()), drops, heard = 0)
    private fun rank(mine: ReplaceableSettings, theirs: ReplaceableSettings) = LinkRank.of(mine, theirs)

    @Test
    fun bothEndsRankALinkAlike() {
        val some = listOf(said(1), said(2, drops = 5), said(0xF0, drops = Long.MAX_VALUE))
        val ranks = some.flatMap { a -> some.map { b -> rank(a, b) to rank(b, a) } }
        assertAll(*ranks.map { (here, there) -> { assertEquals(0, here.compareTo(there), "$here, $there") } }.toTypedArray())
    }

    @Test
    fun theDropsComeFirstAndEitherEndsCount() = assertAll(
        { assertTrue(rank(said(9, drops = 1), said(9)) > rank(said(1), said(1)), "the dialler's") },
        { assertTrue(rank(said(9), said(9, drops = 1)) > rank(said(1), said(1)), "the other's") },
        { assertEquals(0, rank(said(1, drops = 2), said(2, drops = 1)).compareTo(rank(said(1, drops = 1), said(2, drops = 2))), "added") },
    )

    @Test
    fun aTieGoesToTheSmallerNonce() = assertAll(
        { assertTrue(rank(said(1), said(9)) > rank(said(2), said(3)), "the smaller of each pair, whichever end drew it") },
        { assertTrue(rank(said(1), said(2)) > rank(said(1), said(3)), "and then the larger") },
        { assertTrue(rank(said(0x7F), said(0x7F)) > rank(said(0x80), said(0x80)), "as unsigned bytes") },
    )

    /** A far end can name any count. One that made the sum wrap would rank below every other. */
    @Test
    fun aSumOverTheTopStopsThere() =
        assertTrue(rank(said(9, drops = Long.MAX_VALUE), said(9, drops = 7)) > rank(said(1, drops = 100), said(1)))
}
