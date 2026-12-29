@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The committed bytes of the seven states [CanonicalGoldenVectorTest] leaves out (#2557): the
 * sketches, the last-write-wins cells, a product and a counter that resets.
 *
 * That test pins the order merged entries are written in. These states have no order to lose, bar
 * [ResettableCounter], so this one pins their layout: every field, read back as well as written.
 * The sketches also pin which cells an item lands in, since two peers that hash one item to
 * different cells merge without an error and count wrongly.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class StateGoldenVectorTest {

    private val alpha = ReplicaId("alpha")
    private val mike = ReplicaId("mike")
    private val zulu = ReplicaId("zulu")

    /** A few words set, which is written as pairs of index and word, and every word set, which is written whole. */
    @Test
    fun aBloomFilterIsItsCommittedBytesInBothForms() {
        val sparse = listOf("ada", "bob").fold(BloomFilter.create(expectedElements = 200)) { filter, item ->
            filter.piece(filter.add(item))
        }
        val dense = BloomFilter.fromRaw(
            bitCount = 33 * Long.SIZE_BITS,
            hashCount = 7,
            bits = LongArray(33) { if (it % 2 == 0) it + 1L else -(it + 1L) },
        )
        val serializer = BloomFilter.serializer()
        assertAll(
            { assertBothWays(BLOOM_SPARSE, serializer, sparse) },
            { assertBothWays(BLOOM_DENSE, serializer, dense) },
            { assertEquals(listOf("BloomFilter.bits"), fieldsLeftOut(serializer, sparse), "a new field needs a vector") },
            { assertEquals(listOf("BloomFilter.wi", "BloomFilter.wv"), fieldsLeftOut(serializer, dense), "a new field needs a vector") },
        )
    }

    /** A whole matrix, and the delta of one more add, which carries one cell for each row and a stub matrix. */
    @Test
    fun aCountMinSketchIsItsCommittedBytesInBothForms() {
        val whole = (List(30) { "ada" } + List(3) { "bob" }).fold(CountMinSketch.empty(width = 8, depth = 3)) { sketch, item ->
            sketch.piece(sketch.add(item))
        }
        val delta = whole.add("ada").delta
        assertAll(
            { assertBothWays(COUNT_MIN, CountMinSketch.serializer(), whole) },
            { assertBothWays(COUNT_MIN_DELTA, CountMinSketch.serializer(), delta) },
            { assertEquals(emptyList(), fieldsLeftOut(CountMinSketch.serializer(), delta), "a new field needs a vector") },
        )
    }

    /**
     * The registers are a list of numbers in plain `Cbor`, and a byte string in the one that `Quilter` and `:kuilt-otel` write with.
     *
     * The delta of an add also writes `sparseIndex`: the one register it sets, or -2 when it sets
     * none. [HyperLogLog.piece] trusts that field and skips the other registers, and equality ignores it.
     */
    @Test
    fun aHyperLogLogIsItsCommittedBytesInBothCodecs() {
        val empty = HyperLogLog.empty(precision = 4)
        val whole = listOf("ada", "bob", "eve").fold(empty) { sketch, item -> sketch.piece(sketch.add(item)) }
        val delta = empty.add("ada").delta
        val serializer = HyperLogLog.serializer()
        assertAll(
            { assertBothWays(HYPER_LOG_LOG, serializer, whole) },
            { assertBothWays(HYPER_LOG_LOG_BYTE_STRING, serializer, whole, Cbor { alwaysUseByteString = true }) },
            { assertBothWays(HYPER_LOG_LOG_DELTA, serializer, delta) },
            { assertBothWays(HYPER_LOG_LOG_NO_CHANGE, serializer, whole.add("ada").delta) },
            { assertEquals(emptyList(), fieldsLeftOut(serializer, delta), "a new field needs a vector") },
        )
    }

    /** Written, cleared and never written. The last two both hold null, and only their tags tell them apart. */
    @Test
    fun aRegisterIsItsCommittedBytesBothWays() {
        val empty = LWWRegister.empty<String>()
        val written = empty.set(alpha, 24L, "first").piece(empty.set(zulu, 300L, "last"))
        val serializer = LWWRegister.serializer(String.serializer())
        assertAll(
            { assertBothWays(REGISTER, serializer, written) },
            { assertBothWays(REGISTER_UNSET, serializer, empty.unset(alpha, 24L)) },
            { assertBothWays(REGISTER_EMPTY, serializer, empty) },
            { assertEquals(emptyList(), fieldsLeftOut(serializer, written), "a new field needs a vector") },
        )
    }

    @Test
    fun aGaugeIsItsCommittedBytesBothWays() = assertAll(
        { assertBothWays(GAUGE, Gauge.serializer(), gauge()) },
        { assertBothWays(GAUGE_EMPTY, Gauge.serializer(), Gauge.empty()) },
        { assertEquals(emptyList(), fieldsLeftOut(Gauge.serializer(), gauge()), "a new field needs a vector") },
    )

    @Test
    fun aProductIsItsCommittedBytesBothWays() {
        val product = LatticeProduct(GCounter.of(zulu to 300L), Gauge.empty())
            .piece(LatticeProduct(GCounter.of(alpha to 5L), gauge()))
        val serializer = LatticeProduct.serializer(GCounter.serializer(), Gauge.serializer())
        assertAll(
            { assertBothWays(PRODUCT, serializer, product) },
            { assertEquals(emptyList(), fieldsLeftOut(serializer, product), "a new field needs a vector") },
        )
    }

    /** Two adds made after a reset, so the context names a dot the store no longer holds. Either merge order writes the same. */
    @Test
    fun aResettableCounterIsItsCommittedBytesWhicheverWayItMerged() {
        val used = ResettableCounter.ZERO
            .piece(ResettableCounter.ZERO.increment(zulu, 1L))
            .piece(ResettableCounter.ZERO.increment(alpha, 1L))
        val reset = used.piece(used.reset())
        val byZulu = reset.piece(reset.increment(zulu, 300L))
        val byMike = reset.piece(reset.increment(mike, 24L))
        val serializer = ResettableCounter.serializer()
        assertAll(
            { assertEquals(324L, byZulu.piece(byMike).value) },
            { assertBothWays(RESETTABLE, serializer, byZulu.piece(byMike)) },
            { assertBothWays(RESETTABLE, serializer, byMike.piece(byZulu)) },
            { assertEquals(emptyList(), fieldsLeftOut(serializer, byZulu.piece(byMike)), "a new field needs a vector") },
        )
    }

    /** 21.5 at 300 wins over an earlier observation. */
    private fun gauge(): Gauge = Gauge.empty().let { it.observe(zulu, 300L, 21.5).piece(it.observe(alpha, 24L, 3.0)) }

    /** Writes the value read back too, since equality ignores a field such as `sparseIndex`. */
    private fun <T> assertBothWays(hex: String, serializer: KSerializer<T>, value: T, cbor: Cbor = Cbor) {
        val read = cbor.decodeFromByteArray(serializer, hex.hexToByteArray())
        assertAll(
            { assertEquals(hex, cbor.encodeToByteArray(serializer, value).toHexString(), "$value") },
            { assertEquals(value, read) },
            { assertEquals(hex, cbor.encodeToByteArray(serializer, read).toHexString(), "written again") },
        )
    }

    private companion object {
        // wire vectors: more states of :kuilt-crdt
        const val BLOOM_SPARSE =
            "bf63666d740062626319077e626863076277699f00010205090d11151818181cff6277769f1b10000008000004001b000040" +
            "00002000001b00000001000000801b00000400000000001b00000002000000001a0100000019800018401b20000000000000" +
            "001b0010000000000000ffff"
        const val BLOOM_DENSE =
            "bf63666d74016262631908406268630764626974739f012103230525072709290b2b0d2d0f2f113113331535173718193819" +
            "181b381b181d381d181f381f1821ffff"
        const val COUNT_MIN =
            "bf65776964746808656465707468036563656c6c739f9f000003000000181e00ff9f0000181e0003000000ff9f181e000300" +
            "00000000ffffff"
        const val COUNT_MIN_DELTA =
            "bf65776964746808656465707468036563656c6c739f9f00ff9f00ff9f00ffff6b73706172736543656c6c739fbf63726f77" +
            "0063636f6c066576616c7565181fffbf63726f770163636f6c026576616c7565181fffbf63726f770263636f6c006576616c" +
            "7565181fffffff"
        const val HYPER_LOG_LOG = "bf69707265636973696f6e04697265676973746572739f0000000000184004001840000000ffff"
        const val HYPER_LOG_LOG_BYTE_STRING = "bf69707265636973696f6e04697265676973746572734c000000000040040040000000ff"
        const val HYPER_LOG_LOG_DELTA =
            "bf69707265636973696f6e04697265676973746572739f00000000001840000000000000ff6b737061727365496e64657806" +
            "ff"
        const val HYPER_LOG_LOG_NO_CHANGE = "bf69707265636973696f6e04697265676973746572739f000000000000000000000000ff6b737061727365496e64657821ff"
        const val REGISTER = "bf6974696d657374616d7019012c666f726967696e647a756c756576616c7565646c617374ff"
        const val REGISTER_UNSET = "bf6974696d657374616d701818666f726967696e65616c7068616576616c7565f6ff"
        const val REGISTER_EMPTY = "bf6974696d657374616d703b7fffffffffffffff666f726967696e606576616c7565f6ff"
        const val GAUGE =
            "bf687265676973746572bf6974696d657374616d7019012c666f726967696e647a756c756576616c7565fb40358000000000" +
            "00ffff"
        const val GAUGE_EMPTY = "bf687265676973746572bf6974696d657374616d703b7fffffffffffffff666f726967696e606576616c7565f6ffff"
        const val PRODUCT =
            "bf656669727374bf66636f756e7473bf65616c70686105647a756c7519012cffff667365636f6e64bf687265676973746572" +
            "bf6974696d657374616d7019012c666f726967696e647a756c756576616c7565fb4035800000000000ffffff"
        const val RESETTABLE =
            "bf6663617573616cbf6573746f7265bfbf677265706c696361646d696b656373657101ff1818bf677265706c696361647a75" +
            "6c756373657102ff19012cff67636f6e74657874bf627676bf65616c70686101646d696b6501647a756c7502ff65636c6f75" +
            "649fffffffff"
        // end of wire vectors
    }
}
