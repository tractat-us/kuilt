package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A log from before 0.8 has one record for each compaction, and all are joined when it is read (#4750). */
class JoinPlacesTest {

    /** An id that counts how often a map asks for its hash, which each copy of a map does once for every entry. */
    private class CountedId(val n: Int, val asked: IntArray) {
        override fun hashCode(): Int = n.also { asked[0]++ }
        override fun equals(other: Any?): Boolean = other is CountedId && n == other.n
    }

    @Test
    fun `joining many records takes work in proportion to what they hold`() {
        val asked = IntArray(1)
        val records = List(RECORDS) { mapOf(CountedId(it, asked) to it) }
        asked[0] = 0
        val joined = joinPlaces(records, naturalOrder())
        val work = asked[0]
        assertEquals(RECORDS, joined.size)
        assertTrue(work <= 10 * RECORDS, "$work hashes for $RECORDS records of one place")
    }

    @Test
    fun `the higher of two places wins in any order of the records`() {
        val records = listOf(mapOf("x" to 1, "y" to 5), mapOf("x" to 3), mapOf("x" to 2, "z" to 4), emptyMap())
        repeat(24) { seed ->
            assertEquals(mapOf("x" to 3, "y" to 5, "z" to 4), joinPlaces(records.shuffled(Random(seed)), naturalOrder()))
        }
    }

    @Test
    fun `two records where one has all of the other give that one`() {
        val large = mapOf("x" to 1, "y" to 5)
        assertAll(
            { assertSame(large, large.joinPlaces(mapOf("x" to 1), naturalOrder())) },
            { assertSame(large, mapOf("x" to 1).joinPlaces(large, naturalOrder())) },
        )
    }

    @Test
    fun `a log with a record for each compaction reads as one with all in one`() {
        val a = ReplicaId("a")
        val rgas = List(RECORDS) { RgaId(it + 1L, a, it + 1L) }
        val rga = rgas.zip(listOf(RgaId.HEAD) + rgas).toMap()
        val fugues = List(RECORDS) { FugueId(it + 1L, a, it + 1L) }
        val fugue = fugues.zip(listOf(FugueId.HEAD) + fugues).toMap().mapValues { (_, parent) -> FuguePlace(parent, FugueSide.Right, null) }
        val rgaRecords = rga.entries.mapTo(mutableSetOf<RgaOp<Int>>()) { RgaOp.Compact(mapOf(it.toPair())) }
        val fugueRecords = fugue.entries.mapTo(mutableSetOf<FugueOp<Int>>()) { FugueOp.Compact(mapOf(it.toPair())) }
        assertAll(
            { assertEquals(Rga.fromOps(setOf<RgaOp<Int>>(RgaOp.Compact(rga)), 0), Rga.fromOps(rgaRecords, 0)) },
            { assertEquals(Fugue.fromOps(setOf<FugueOp<Int>>(FugueOp.Compact(fugue)), 0), Fugue.fromOps(fugueRecords, 0)) },
        )
    }

    private companion object {
        const val RECORDS = 2_000
    }
}
