package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A local insert whose id was removed already is not visible, as on every other path (#4771).
 *
 * A replica that lost its state and kept its [ReplicaId] gets there: a peer's removal arrives before the insert
 * it names, and the next local insert mints that id.
 */
@OptIn(ExperimentalSerializationApi::class)
class FugueInsertAfterItsRemovalTest {
    private val r = ReplicaId("R")

    @Test
    fun `a local insert reads as its decoded copy when its removal came first`() {
        val shared = Fugue.empty<Int>().insertAt(ReplicaId("P"), 0, 0).first.insertAt(ReplicaId("P"), 1, 1).first
        val nextId = shared.insertAt(r, 1, 7).second.id
        val removedFirst = shared.apply(FugueOp.Remove(nextId))

        val (list, op) = removedFirst.insertAt(r, 1, 7)
        // Read before the next edit, which takes the live sequence along and leaves this list to rebuild its own.
        val read = list.toList()
        // The hidden element is in the tree, so what is typed after it still finds its place.
        val (longer, _) = list.insertAt(r, 1, 8)

        assertAll(
            { assertEquals(nextId, op.id, "rig: the insert takes the removed id") },
            { assertEquals(listOf(0, 1), read) },
            { assertEquals(decoded(list).toList(), read) },
            { assertEquals(listOf(0, 8, 1), longer.toList()) },
            { assertEquals(decoded(longer).toList(), longer.toList()) },
            { assertEquals(listOf(0), list.removeAt(1)?.first?.toList(), "a removal by index reaches the visible element") },
        )
    }

    private fun decoded(list: Fugue<Int>): Fugue<Int> {
        val serializer = Fugue.wireSerializer(Int.serializer())
        return Cbor.decodeFromByteArray(serializer, Cbor.encodeToByteArray(serializer, list))
    }
}
