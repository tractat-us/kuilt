package us.tractat.kuilt.nw

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.random.nextLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which of two links is kept (#4372): [NwLinkRank], and the two numbers it rests on. */
class NwLinkRankTest {
    private fun hello(drops: Long, nonce: Int, peer: String = "p") =
        NwHello(PeerId(peer), ByteArray(NONCE_BYTES) { nonce.toByte() }, NwDropCount(drops))

    @Test
    fun theHigherSumOfTheCountsWinsWhateverTheNonces() {
        val old = NwLinkRank.of(hello(3, nonce = 1), hello(4, nonce = 1))
        assertAll(
            { assertTrue(NwLinkRank.of(hello(4, nonce = 99), hello(4, nonce = 99)) > old, "one end has dropped a peer since") },
            { assertTrue(NwLinkRank.of(hello(8, nonce = 99), hello(0, nonce = 99)) > old, "it is the sum") },
            { assertTrue(NwLinkRank.of(hello(3, nonce = 0), hello(3, nonce = 0)) < old) },
        )
    }

    @Test
    fun equalSumsFallBackToTheSmallerNonce() {
        val small = NwLinkRank.of(hello(1, nonce = 5), hello(2, nonce = 80))
        val large = NwLinkRank.of(hello(2, nonce = 6), hello(1, nonce = 7))
        assertAll({ assertTrue(small > large) }, { assertTrue(large < small) }, { assertEquals(0, small.compareTo(small)) })
    }

    /** Both ends hold the same two hellos, each its own first. Sums that wrap, or stop at different places, would show here. */
    @Test
    fun bothEndsOrderAnyTwoLinksAlike() {
        val random = Random(4372)
        fun count() = when (random.nextInt(4)) {
            0 -> Long.MAX_VALUE
            1 -> Long.MAX_VALUE - random.nextInt(3)
            2 -> random.nextInt(3).toLong()
            else -> random.nextLong(0..Long.MAX_VALUE)
        }
        repeat(5_000) {
            val (a1, c1, a2, c2) = List(4) { hello(count(), nonce = random.nextInt(4)) }
            assertEquals(
                NwLinkRank.of(a1, c1).compareTo(NwLinkRank.of(a2, c2)),
                NwLinkRank.of(c1, a1).compareTo(NwLinkRank.of(c2, a2)),
            )
        }
    }

    @Test
    fun atTheTopValueTheNonceDecides() {
        val one = NwLinkRank.of(hello(Long.MAX_VALUE, nonce = 9), hello(0, nonce = 9))
        val two = NwLinkRank.of(hello(Long.MAX_VALUE, nonce = 3), hello(Long.MAX_VALUE, nonce = 3))
        assertTrue(two > one)
    }

    @Test
    fun aCountStopsAtTheTopAndIsNeverNegative() {
        assertAll(
            { assertEquals(NwDropCount.MAX, NwDropCount.MAX.next()) },
            { assertEquals(NwDropCount.MAX, NwDropCount(Long.MAX_VALUE - 1).next()) },
            { assertEquals(NwDropCount.MAX, NwDropCount.MAX + NwDropCount.MAX) },
            { assertEquals(NwDropCount(5), NwDropCount(2) + NwDropCount(3)) },
            { assertFailsWith<IllegalArgumentException> { NwDropCount(-1) } },
            { assertFailsWith<IllegalArgumentException> { NwDropCount(Long.MIN_VALUE) } },
        )
    }

    @Test
    fun onlyAPeerThatSaysLessThanBeforeIsToldWhatItSaid() {
        val read = NwCountsRead(cap = 8)
        val peer = PeerId("p")
        assertAll(
            { assertNull(read.read(peer, NwDropCount(4)), "never heard of") },
            { assertNull(read.read(peer, NwDropCount(4)), "the same again") },
            { assertNull(read.read(peer, NwDropCount(7)), "more") },
            { assertEquals(NwDropCount(7), read.read(peer, NwDropCount(0)), "less") },
            { assertEquals(NwDropCount(7), read.read(peer, NwDropCount(6)), "still less: the lower one was not kept") },
            { assertNull(read.read(PeerId("other"), NwDropCount(0)), "another peer") },
        )
    }

    @Test
    fun pastTheCapThePeerHeardFromLongestAgoIsForgotten() {
        val read = NwCountsRead(cap = 2)
        val (one, two, three) = List(3) { PeerId("$it") }
        for (peer in listOf(one, two, one, three)) read.read(peer, NwDropCount(5))
        assertAll(
            { assertEquals(NwDropCount(5), read.read(one, NwDropCount(0)), "heard from since") },
            { assertEquals(NwDropCount(5), read.read(three, NwDropCount(0))) },
            { assertNull(read.read(two, NwDropCount(0)), "forgotten") },
        )
    }
}
