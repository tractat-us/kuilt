package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: the known answers of an algorithm that kuilt does not define

/**
 * [ExpandedPointCache], the cache in front of [decompress] (#4032). Each arm counts the calls the
 * cache makes to the arithmetic, so a hit is seen as a call not made rather than inferred from an
 * answer that would be the same either way.
 */
class ExpandedPointCacheTest {
    /** Two arrays with the same bytes are one key: a key parsed afresh from its name still hits. */
    @Test
    fun aKeyIsFoundByItsBytesNotItsArray() {
        val counting = Counting(::expandPoint)
        val cache = ExpandedPointCache(capacity = 4, compute = counting::invoke)
        val first = cache.expand(GENERATOR.hexToByteArray())
        val second = cache.expand(GENERATOR.hexToByteArray())
        assertAll(
            { assertEquals(GENERATOR_UNCOMPRESSED, first?.toHexString(), "the first answer is the generator") },
            { assertEquals(GENERATOR_UNCOMPRESSED, second?.toHexString(), "and so is the second") },
            { assertEquals(1, counting.calls, "the second, from a new array, was a hit") },
            { assertEquals(1L, cache.stats().hits, "one hit counted") },
        )
    }

    /** An off-curve key is refused every time: the refusal is not stored, and nothing stored answers for it. */
    @Test
    fun aRefusalIsRefusedAgainAndNeverStored() {
        val counting = Counting(::expandPoint)
        val cache = ExpandedPointCache(capacity = 4, compute = counting::invoke)
        val first = cache.expand(OFF_CURVE.hexToByteArray())
        val second = cache.expand(OFF_CURVE.hexToByteArray())
        assertAll(
            { assertNull(first?.toHexString(), "x = 1 has no point") },
            { assertNull(second?.toHexString(), "and is refused on the second call too") },
            { assertEquals(2, counting.calls, "both calls reached the arithmetic") },
            { assertEquals(0, cache.stats().size, "nothing was stored") },
            { assertFalse(cache.contains(OFF_CURVE.hexToByteArray()), "the refusal is not held") },
        )
    }

    /**
     * The lead byte is part of the key. With the generator's point stored, its other parity is the
     * other point and a bad lead byte is still refused: a cache keyed on `x` alone would answer both
     * with the stored point.
     */
    @Test
    fun theLeadByteIsPartOfTheKey() {
        val counting = Counting(::expandPoint)
        val cache = ExpandedPointCache(capacity = 4, compute = counting::invoke)
        val stored = cache.expand(GENERATOR.hexToByteArray())
        val otherParity = cache.expand(("02" + GENERATOR.drop(2)).hexToByteArray())
        val badLead = cache.expand(("04" + GENERATOR.drop(2)).hexToByteArray())
        assertAll(
            { assertEquals(GENERATOR_UNCOMPRESSED, stored?.toHexString(), "precondition: the generator is stored") },
            { assertTrue(cache.contains(GENERATOR.hexToByteArray()), "precondition: and held") },
            { assertEquals(GENERATOR_UNCOMPRESSED.take(66), otherParity?.toHexString()?.take(66), "the even point has the same x") },
            { assertFalse(GENERATOR_UNCOMPRESSED == otherParity?.toHexString(), "but not the stored y") },
            { assertNull(badLead?.toHexString(), "a 0x04 lead byte is refused") },
            { assertEquals(3, counting.calls, "neither was served from the stored point") },
        )
    }

    /** Writing to a returned point, or to the key after the call, changes nothing the cache answers later. */
    @Test
    fun aCallersWritesDoNotReachTheCache() {
        val cache = ExpandedPointCache(capacity = 4, compute = ::expandPoint)
        val key = GENERATOR.hexToByteArray()
        // A miss hands back what it computed and a hit what it stored, so each is written to in turn.
        val miss = assertNotNull(cache.expand(key), "the generator expands")
        miss.fill(0)
        key.fill(0)
        val hit = assertNotNull(cache.expand(GENERATOR.hexToByteArray()), "the generator is held")
        val hitAsServed = hit.toHexString()
        hit.fill(0)
        val third = cache.expand(GENERATOR.hexToByteArray())
        assertAll(
            { assertEquals(2L, cache.stats().hits, "precondition: the second and third calls were hits") },
            { assertEquals(GENERATOR_UNCOMPRESSED, hitAsServed, "a write to the miss's answer or the key did not reach the cache") },
            { assertEquals(GENERATOR_UNCOMPRESSED, third?.toHexString(), "nor did a write to the hit's answer") },
        )
    }

    /**
     * Flooded with [FLOOD] keys, a cache of [CAPACITY] holds [CAPACITY], having evicted the rest one
     * at a time, least recently used first. The arithmetic is a stand-in here, so the flood costs
     * nothing: the arm is about the bound, not the curve.
     */
    @Test
    fun aFloodPastTheBoundEvictsTheLeastRecentlyUsed() {
        val counting = Counting { bytes -> bytes.copyOf(UNCOMPRESSED_SIZE) }
        val cache = ExpandedPointCache(CAPACITY, counting::invoke)
        val keys = List(FLOOD) { n -> ByteArray(COMPRESSED_POINT_SIZE) { i -> if (i == 0) 0x02 else (n + i).toByte() } }
        keys.forEach { cache.expand(it) }
        // Touch the oldest survivor so it is the most recent, then push one more key in.
        val oldestSurvivor = keys[FLOOD - CAPACITY]
        cache.expand(oldestSurvivor)
        val extra = ByteArray(COMPRESSED_POINT_SIZE) { 0x03 }
        cache.expand(extra)
        val stats = cache.stats()
        assertAll(
            { assertEquals(CAPACITY, stats.size, "the cache holds its capacity") },
            { assertEquals((FLOOD + 1 - CAPACITY).toLong(), stats.evictions, "every key past the capacity evicted one") },
            { assertEquals(FLOOD + 1, counting.calls, "every new key reached the stand-in, the touch did not") },
            { assertFalse(cache.contains(keys[0]), "the first key went") },
            { assertTrue(cache.contains(oldestSurvivor), "the touched key stayed, being recently used") },
            { assertFalse(cache.contains(keys[FLOOD - CAPACITY + 1]), "the least recently used went in its place") },
            { assertTrue(cache.contains(extra), "the newest key is held") },
        )
    }

    /** [decompress] goes through the shared cache, and [DidKey.parse] through [decompress]. */
    @Test
    fun didKeyParseFillsTheSharedCache() = runTest {
        val name = DeviceKey.generate().id
        val point = name.compressedPoint()
        val before = expandedPoints.contains(point)
        DidKey.parse(name.value)
        assertAll(
            { assertFalse(before, "precondition: a fresh key's point is not held") },
            { assertTrue(expandedPoints.contains(point), "parsing its name stored its point") },
        )
    }

    private class Counting(private val expand: (ByteArray) -> ByteArray?) {
        var calls = 0
            private set

        fun invoke(bytes: ByteArray): ByteArray? {
            calls++
            return expand(bytes)
        }
    }

    private companion object {
        const val CAPACITY = 8
        const val FLOOD = 40
        const val UNCOMPRESSED_SIZE = 65

        // SEC 2 v2.0 § 2.4.2, secp256r1's base point G; Gy is odd.
        const val GENERATOR = "036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
        const val GENERATOR_UNCOMPRESSED =
            "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
                "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"

        // x = 1, which has no point on P-256 (#3201).
        const val OFF_CURVE = "020000000000000000000000000000000000000000000000000000000000000001"
    }
}
