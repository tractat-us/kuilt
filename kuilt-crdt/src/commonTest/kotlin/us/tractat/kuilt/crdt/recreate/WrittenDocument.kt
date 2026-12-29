@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt.recreate

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.CausalMap
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.test.assertEquals

/**
 * A [StoredDocument] of which only bytes travel. It checks each document that passes: what is read is what was
 * written, and what was merged the other way round has the same bytes.
 */
internal class WrittenDocument : DocumentUnderTest<JsonCrdt> by StoredDocument {
    var passed: Int = 0
        private set

    override fun act(state: JsonCrdt, replica: ReplicaId, edit: Edit): JsonCrdt = sent(StoredDocument.act(state, replica, edit))
    override fun join(left: JsonCrdt, right: JsonCrdt): JsonCrdt = sent(StoredDocument.join(left, right)).also {
        assertEquals(hex(it), hex(StoredDocument.join(right, left)), "equal documents have equal bytes")
    }

    private fun hex(document: JsonCrdt): String = Cbor.encodeToByteArray(JsonCrdt.serializer(), document).toHexString()

    private fun sent(document: JsonCrdt): JsonCrdt {
        passed++
        return Cbor.decodeFromByteArray(JsonCrdt.serializer(), hex(document).hexToByteArray()).also {
            assertEquals(document, it)
            // The reader makes these checks in its own way. Here they are made again, as CausalMap makes them.
            CausalMap.decoded(it.document.causal)
        }
    }
}
