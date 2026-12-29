@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * An op's `seq` starts at 1, as [Dot]'s does (#4746).
 *
 * The ids build their [Dot] only when asked, so an op with `seq` 0 used to decode and throw later,
 * inside a merge. There a `Quilter` can no longer drop the frame it came in: it closed itself.
 */
class OpSeqBelowOneTest {
    private val a = ReplicaId("a")

    @Test
    fun anOpWithSuchASeqIsRefused() {
        val rga = RgaId(1, a, 0)
        val fugue = FugueId(1, a, 0)
        assertAll(
            { assertRefused("rga insert") { RgaOp.Insert(rga, "v", after = RgaId.HEAD) } },
            { assertRefused("rga remove") { RgaOp.Remove<String>(rga) } },
            { assertRefused("rga compact") { RgaOp.Compact(mapOf(rga to RgaId.HEAD)) } },
            { assertRefused("fugue insert") { FugueOp.Insert(fugue, "v", FugueId.HEAD, FugueSide.Right, rightOrigin = null) } },
            { assertRefused("fugue remove") { FugueOp.Remove<String>(fugue) } },
            { assertRefused("fugue compact") { FugueOp.Compact(mapOf(fugue to FuguePlace(FugueId.HEAD, FugueSide.Right, rightOrigin = null))) } },
            { assertRefused("move") { MoveOp(ts = 1, replica = a, node = "n", newParent = "p", value = "v", seq = 0) } },
        )
    }

    @Test
    fun aStateThatHoldsSuchAnOpDoesNotDecode() {
        val (rga, rgaInsert) = Rga.empty<String>().insertAt(a, 0, "v")
        val (fugue, fugueInsert) = Fugue.empty<String>().insertAt(a, 0, "v")
        val rgas = Rga.wireSerializer(String.serializer())
        val fugues = Fugue.wireSerializer(String.serializer())
        assertAll(
            { assertRefusedOnceSeqIsZero("rga insert", rgas, rga) },
            { assertRefusedOnceSeqIsZero("rga remove", rgas, Rga.empty<String>().apply(RgaOp.Remove(rgaInsert.id))) },
            { assertRefused("rga compact") { Json.decodeFromString(Rga.opSerializer(String.serializer()), """{"t":3,"pl":{"by":["a"],"at":[1, 1, 0, 1, 1]}}""") } },
            { assertRefusedOnceSeqIsZero("fugue insert", fugues, fugue) },
            { assertRefusedOnceSeqIsZero("fugue remove", fugues, Fugue.empty<String>().apply(FugueOp.Remove(fugueInsert.id))) },
            { assertRefused("fugue compact") { Json.decodeFromString(Fugue.opSerializer(String.serializer()), """{"t":3,"pl":{"by":["a"],"at":[1, 1, 0, 3, 1, 0]}}""") } },
            { assertRefusedOnceSeqIsZero("move", MoveOp.serializer(String.serializer()), MoveOp(ts = 1, replica = a, node = "n", newParent = "p", value = "v", seq = 1)) },
        )
    }

    /** One such entry for a replica that had not written yet used to make its every write throw. */
    @Test
    fun aMovableTreeWithSuchAHighWaterDoesNotDecode() {
        val trees = MovableTree.serializer(String.serializer())
        fun tree(seq: Long) = """{"log":[],"seqByReplica":{"a":$seq},"compactedDots":[]}"""
        assertAll(
            { assertRefused("zero") { Json.decodeFromString(trees, tree(0)) } },
            { assertRefused("negative") { Json.decodeFromString(trees, tree(-1)) } },
            {
                val held = Json.decodeFromString(trees, tree(1))
                assertEquals(setOf(Dot(a, 2)), held.addNode(a, ts = 1, parent = MovableTree.ROOT_ID, value = "v").tree.causalDots(), "control")
            },
        )
    }

    /** [good] decodes from its own bytes, and no longer does once the first `seq` in them is 0. */
    private fun <T> assertRefusedOnceSeqIsZero(what: String, serializer: KSerializer<T>, good: T) {
        val bytes = Cbor.encodeToByteArray(serializer, good).toHexString()
        assertContains(bytes, SEQ_ONE, message = what)
        assertEquals(good, Cbor.decodeFromByteArray(serializer, bytes.hexToByteArray()), "$what control")
        assertRefused(what) { Cbor.decodeFromByteArray(serializer, bytes.replaceFirst(SEQ_ONE, SEQ_ZERO).hexToByteArray()) }
    }

    /** The message matters: a decoder's own failure is an [IllegalArgumentException] too. */
    private fun assertRefused(what: String, block: () -> Unit) {
        val message = assertFailsWith<IllegalArgumentException>(what, block).message.orEmpty()
        assertContains(message, "seq must be >= 1", message = what)
    }

    private companion object {
        /** CBOR for the last field of an op id, `"seq": 1`, and the end of the id. */
        const val SEQ_ONE = "6373657101ff"
        const val SEQ_ZERO = "6373657100ff"
    }
}
