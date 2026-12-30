@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What two states merge to, for each [Quilted] type (#4572).
 *
 * An old phone and a new one that merge the same two states have to get the same bytes. If they do not, their roots
 * never match, and they send each other whole states for good. The other golden vectors pin how a state is written.
 * These pin which of two writes wins, in both orders, and what is left after a clean-up.
 *
 * ## Changing one on purpose
 *
 * `./gradlew :kuilt-crdt:updateMergeVectors` writes the vectors anew. Before the floor release that is all. From then on
 * a released vector is never edited, and `verifyWireFormats` compares them with those of every release.
 */
class MergeVectorTest {

    @Test
    fun everyMergeGivesItsCommittedBytesInBothOrders() =
        assertAll(*mergeCases().map { case -> { assertMerges(case) } }.toTypedArray())

    /**
     * Elsewhere each state has something to add, so a merge that returned one of them would be found out. In a register
     * one write wins whole, and the two deltas here are old ones. There [everyMergeGivesItsCommittedBytesInBothOrders] sees which.
     */
    @Test
    fun onlyARegisterMergesToOneOfTheTwoStates() = assertEquals(
        listOf(
            "CountMinSketch with an old delta", "HyperLogLog with a delta it holds",
            "LWWRegister", "LWWRegister, a later write", "LWWRegister, names out of the usual", "Gauge",
        ),
        mergeCases().map { it.name }.filter { bytes(it, MERGED) in listOf(bytes(it, ONE), bytes(it, OTHER)) },
    )

    /**
     * `Quilter` writes a state with `alwaysUseByteString`, and these vectors are written without it. So for every other type they are
     * the bytes on the wire too, compacted lists included. `QuilterDefaultFormatTest` in `:kuilt-quilter` pins a sketch as it is sent.
     */
    @Test
    fun byteStringsChangeTheBytesOfAHyperLogLogAlone() {
        val byteStrings = Cbor { alwaysUseByteString = true }
        val written = mergeCases().associate { it.name to (linesOf(it) != linesOf(it, byteStrings)) }
        assertEquals(setOf("HyperLogLog", "HyperLogLog with a delta it holds"), written.filterValues { it }.keys)
    }

    @Test
    fun everyVectorHasACase() =
        assertEquals(mergeCases().flatMap { linesOf(it).keys }.toSet(), MERGE_VECTOR_BYTES.keys)

    /** The rig: both orders agree on another winner, and only the bytes tell. */
    @Test
    fun anotherWinnerAtATieIsFoundOut() {
        @Suppress("UNCHECKED_CAST")
        val register = mergeCases().single { it.name == "LWWRegister" } as MergeCase<LWWRegister<String>>
        assertMerges(register) { a, b -> listOf(a, b).maxBy { checkNotNull(it.value) } }
        assertFailsWith<AssertionError> { assertMerges(register) { a, b -> listOf(a, b).minBy { checkNotNull(it.value) } } }
        assertFailsWith<AssertionError> { assertMerges(register) { a, _ -> a } }
    }

    private fun <S : Quilted<S>> assertMerges(case: MergeCase<S>) = assertMerges(case) { a, b -> a.piece(b) }

    private fun <S : Quilted<S>> assertMerges(case: MergeCase<S>, merge: (S, S) -> S) {
        fun state(part: String): S = Cbor.decodeFromByteArray(case.serializer, bytes(case.name, part).hexToByteArray())
        fun hex(state: S): String = Cbor.encodeToByteArray(case.serializer, state).toHexString()
        val merged = merge(state(ONE), state(OTHER))
        assertAll(
            { assertEquals(bytes(case.name, MERGED), hex(merged), "${case.name}, merged") },
            { assertEquals(bytes(case.name, MERGED), hex(merge(state(OTHER), state(ONE))), "${case.name}, the other way round") },
            { assertEquals(bytes(case.name, READ), case.read(merged), "${case.name}, as an app reads it") },
            {
                val cleaned = case.cleanUp?.let { hex(it(state(MERGED))) }
                assertEquals(MERGE_VECTOR_BYTES["${case.name}, $CLEANED"], cleaned, "${case.name}, cleaned up")
            },
        )
    }

    private fun bytes(name: String, part: String): String = checkNotNull(MERGE_VECTOR_BYTES["$name, $part"]) {
        "$name has no vector. Run ./gradlew :kuilt-crdt:updateMergeVectors"
    }
}

internal const val ONE = "one"
internal const val OTHER = "other"
internal const val MERGED = "merged"
internal const val READ = "read"
internal const val CLEANED = "cleaned up"

/** The vector of [case] as this build makes it, by name. */
internal fun <S : Quilted<S>> linesOf(case: MergeCase<S>, cbor: Cbor = Cbor): Map<String, String> {
    fun hex(state: S): String = cbor.encodeToByteArray(case.serializer, state).toHexString()
    val merged = case.one.piece(case.other)
    return listOfNotNull(
        ONE to hex(case.one),
        OTHER to hex(case.other),
        MERGED to hex(merged),
        case.cleanUp?.let { CLEANED to hex(it(merged)) },
        READ to case.read(merged),
    ).associate { (part, value) -> "${case.name}, $part" to value }
}
