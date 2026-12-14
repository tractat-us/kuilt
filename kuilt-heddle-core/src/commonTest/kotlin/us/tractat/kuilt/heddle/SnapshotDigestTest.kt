package us.tractat.kuilt.heddle

import kotlinx.serialization.Serializable
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * [digestOf] survives the changes a snapshot format allows (#4162 review): a full copy stored by
 * one release must still match the digest a delta written by it names when a later release reads
 * both. Before elements were named and defaults left out, adding one defaulted field to
 * [AllocatorMemory] moved [GOLDEN_FORMAT_1_DIGEST], which would have refused every stored delta
 * after the upgrade.
 */
class SnapshotDigestTest {

    @Serializable
    private class Before(val a: Long, val b: String)

    @Serializable
    private class FieldAppended(val a: Long, val b: String, val c: Map<String, Long> = emptyMap())

    @Serializable
    private class FieldInserted(val a: Long, val c: Long = 0L, val b: String)

    @Test
    fun aFieldAddedWithItsDefaultLeavesTheDigestAlone() {
        val before = digestOf(Before.serializer(), Before(7L, "x"))
        assertAll(
            { assertEquals(before, digestOf(FieldAppended.serializer(), FieldAppended(7L, "x"))) },
            { assertEquals(before, digestOf(FieldInserted.serializer(), FieldInserted(7L, b = "x"))) },
            { assertNotEquals(before, digestOf(FieldAppended.serializer(), FieldAppended(7L, "x", mapOf("k" to 1L))), "the control: a value off its default moves it") },
            { assertNotEquals(before, digestOf(Before.serializer(), Before(7L, "y"))) },
        )
    }

    /** The stream is prefix-free: moving characters between two adjacent strings moves the digest. */
    @Test
    fun adjacentStringsDoNotRunTogether() {
        assertNotEquals(digestOf(PairOfStrings.serializer(), PairOfStrings("ab", "c")), digestOf(PairOfStrings.serializer(), PairOfStrings("a", "bc")))
    }

    @Serializable
    private class PairOfStrings(val x: String, val y: String)
}
