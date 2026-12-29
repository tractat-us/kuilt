@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// not wire vectors: states that no build writes, some with their steps in the wrong order

/**
 * An op names only predecessors older than its element (#4722).
 *
 * Two removed elements that name each other used to hang every read of an [Rga] or a [Fugue], and the
 * op that said so was kept and passed on. A [Fugue] insert under a later parent made every read throw.
 * No test here reads such a state, since on a build without the rule that read never ends.
 */
class OpPredecessorOrderTest {
    private val a = ReplicaId("a")
    private val b = ReplicaId("b")

    @Test
    fun anRgaOpThatNamesALaterElementOrItselfIsRefused() {
        val old = RgaId(1, a, 1)
        val new = RgaId(2, b, 1)
        assertAll(
            { assertRefused("later") { RgaOp.Insert(old, "v", after = new) } },
            { assertRefused("itself") { RgaOp.Insert(old, "v", after = old) } },
            { assertRefused("each other") { RgaOp.Compact(mapOf(old to new, new to old)) } },
            { assertRefused("itself") { RgaOp.Compact(mapOf(old to old)) } },
            { assertEquals(new, RgaOp.Insert(new, "v", after = old).id, "an older one is fine") },
            { assertEquals(2, RgaOp.Compact(mapOf(old to RgaId.HEAD, new to old)).positions.size, "so are older ones") },
        )
    }

    @Test
    fun aFugueOpThatNamesALaterElementOrItselfIsRefused() {
        val old = FugueId(1, a, 1)
        val new = FugueId(2, b, 1)
        fun insert(id: FugueId, parent: FugueId) = FugueOp.Insert(id, "v", parent, FugueSide.Right, rightOrigin = null)
        fun under(parent: FugueId) = FuguePlace(parent, FugueSide.Right, rightOrigin = null)
        assertAll(
            { assertRefused("later") { insert(old, parent = new) } },
            { assertRefused("itself") { insert(old, parent = old) } },
            { assertRefused("each other") { FugueOp.Compact(mapOf(old to under(new), new to under(old))) } },
            { assertRefused("itself") { FugueOp.Compact(mapOf(old to under(old))) } },
            { assertEquals(new, insert(new, parent = old).id, "an older one is fine") },
            { assertEquals(2, FugueOp.Compact(mapOf(old to under(FugueId.HEAD), new to under(old))).positions.size, "so are older ones") },
        )
    }

    /** The bytes a build without the rule wrote for each bad op, and for the good form of the insert. */
    @Test
    fun aLogThatHoldsSuchAnOpDoesNotDecode() {
        val rga = Rga.wireSerializer(String.serializer())
        val fugue = Fugue.wireSerializer(String.serializer())
        assertAll(
            { assertRefused("rga insert") { Cbor.decodeFromByteArray(rga, RGA_INSERT.hexToByteArray()) } },
            { assertRefused("rga compact") { Cbor.decodeFromByteArray(rga, RGA_COMPACT.hexToByteArray()) } },
            { assertRefused("fugue insert") { Cbor.decodeFromByteArray(fugue, FUGUE_INSERT.hexToByteArray()) } },
            { assertRefused("rga compact, packed") { Json.decodeFromString(Rga.opSerializer(String.serializer()), PACKED_RGA) } },
            { assertRefused("fugue compact, packed") { Json.decodeFromString(Fugue.opSerializer(String.serializer()), PACKED_FUGUE) } },
            { assertEquals(listOf("v"), Cbor.decodeFromByteArray(rga, RGA_GOOD_INSERT.hexToByteArray()).toList(), "rga control") },
            { assertEquals(listOf("v"), Cbor.decodeFromByteArray(fugue, FUGUE_GOOD_INSERT.hexToByteArray()).toList(), "fugue control") },
        )
    }

    /** [Rga.insertAfter] takes any id, one this state has not seen included. The clock moves past it, as if it had. */
    @Test
    fun insertingAfterAnUnseenElementMintsALaterId() {
        val unseen = RgaId(9, a, 1)
        val (one, insert) = Rga.empty<String>().insertAfter(b, unseen, "v")
        val (run, inserts) = Rga.empty<String>().insertAllAfter(b, unseen, listOf("v", "w"))
        assertAll(
            { assertEquals(RgaId(10, b, 1), insert.id) },
            { assertEquals(10, one.lamport) },
            { assertEquals(listOf(RgaId(10, b, 1), RgaId(11, b, 2)), inserts.map { it.id }) },
            { assertEquals(11, run.lamport) },
        )
    }

    /** The message matters: a decoder's own failure is an [IllegalArgumentException] too. */
    private fun assertRefused(what: String, block: () -> Unit) {
        val message = assertFailsWith<IllegalArgumentException>(what, block).message.orEmpty()
        assertContains(message, "predecessor must have a lower id", message = what)
    }

    private companion object {
        const val RGA_COMPACT =
            "bf636f70739fbf61740263706f73bfbf676c616d706f727401697265706c696361496461616373657101ffbf676c616d706f" +
                "727402697265706c696361496461626373657101ffbf676c616d706f727402697265706c69636149646162637365" +
                "7101ffbf676c616d706f727401697265706c696361496461616373657101ffffffff6e636f6d7061637465644265" +
                "6c6f77bfffff"
        const val RGA_INSERT =
            "bf636f70739fbf617400626964bf676c616d706f727401697265706c696361496461616373657101ff617661766161bf676c" +
                "616d706f727402697265706c696361496461626373657101ffffff6e636f6d70616374656442656c6f77bfffff"
        const val RGA_GOOD_INSERT =
            "bf636f70739fbf617400626964bf676c616d706f727402697265706c696361496461626373657101ff617661766161bf676c" +
                "616d706f727401697265706c696361496461616373657101ffffff6e636f6d70616374656442656c6f77bfffff"

        /** `(1, a)` hangs from `(2, b)`: its Lamport time less that of its predecessor is -1. */
        const val PACKED_RGA = """{"t":3,"pl":{"by":["a","b"],"at":[1, 1, 1, 1, 3, -1, 1, 0]}}"""
        const val PACKED_FUGUE = """{"t":3,"pl":{"by":["a","b"],"at":[1, 1, 1, 3, 3, -1, 1, 0, 0]}}"""
        const val FUGUE_INSERT =
            "bf636f70739fbf617400626964bf676c616d706f727401697265706c696361496461616373657101ff617661766170bf676c" +
                "616d706f727402697265706c696361496461626373657101ff6173655269676874ffffff"
        const val FUGUE_GOOD_INSERT =
            "bf636f70739fbf617400626964bf676c616d706f727402697265706c696361496461626373657101ff617661766170bf676c" +
                "616d706f727401697265706c696361496461616373657101ff6173655269676874ffffff"
    }
}
