package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which of two links is kept. */
class LinkRankTest {
    private fun said(nonce: Int, number: Long = 0, trustsNoLink: Boolean = false) =
        ReplaceableSettings(meshNonce(nonce.toByte()), LinkStanding(number, trustsNoLink))
    private fun rank(mine: ReplaceableSettings, theirs: ReplaceableSettings) = LinkRank.of(mine, theirs)

    @Test
    fun bothEndsRankALinkAlike() {
        val some = listOf(said(1), said(2, number = 5), said(3, number = 5, trustsNoLink = true), said(0xF0, number = Long.MAX_VALUE))
        val ranks = some.flatMap { a -> some.map { b -> rank(a, b) to rank(b, a) } }
        assertAll(*ranks.map { (here, there) -> { assertEquals(0, here.compareTo(there), "$here, $there") } }.toTypedArray())
    }

    @Test
    fun theNumberIsTheLaterOfTheTwoAndOneMoreIfEitherEndTrustsNoLink() = assertAll(
        { assertEquals(5, rank(said(1, 5), said(2, 3)).number, "a dial over a link that nobody doubts") },
        { assertEquals(6, rank(said(1, 5), said(2, 3, trustsNoLink = true)).number, "one end has lost it, and knows an older number") },
        { assertEquals(6, rank(said(1, 5, trustsNoLink = true), said(2, 3)).number, "or the end with the later number has") },
        { assertEquals(6, rank(said(1, 5, trustsNoLink = true), said(2, 5, trustsNoLink = true)).number, "or both, which counts once") },
        { assertEquals(1, rank(said(1, trustsNoLink = true), said(2, trustsNoLink = true)).number, "the first link") },
    )

    @Test
    fun theLaterNumberWinsWhateverTheDraw() =
        assertTrue(rank(said(9, 1, trustsNoLink = true), said(9, 1)) > rank(said(1, 1), said(1, 1)))

    @Test
    fun aTieGoesToTheSmallerNonce() = assertAll(
        { assertTrue(rank(said(1), said(9)) > rank(said(2), said(3)), "the smaller of each pair, whichever end drew it") },
        { assertTrue(rank(said(1), said(2)) > rank(said(1), said(3)), "and then the larger") },
        { assertTrue(rank(said(0x7F), said(0x7F)) > rank(said(0x80), said(0x80)), "as unsigned bytes") },
    )

    /** A far end can name any number. One more than the highest would wrap, and rank below every other. */
    @Test
    fun theNumberStopsAtTheTop() {
        val top = rank(said(9, Long.MAX_VALUE), said(9, 7, trustsNoLink = true))
        assertAll(
            { assertEquals(Long.MAX_VALUE, top.number) },
            { assertTrue(top > rank(said(1, 100, trustsNoLink = true), said(1))) },
        )
    }
}
