@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Decode a peer's CBOR without trusting the lengths it claims. */
@Suppress("unused")
internal fun sampleBoundedCbor() {
    val format = BoundedCbor(Cbor { ignoreUnknownKeys = true })
    val names = ListSerializer(String.serializer())

    // The bytes are the wrapped format's own, so either end may use it alone.
    val frame = format.encodeToByteArray(names, listOf("ada", "grace"))
    assertEquals(listOf("ada", "grace"), format.decodeFromByteArray(names, frame))

    // Five bytes that claim a list of 2,147,483,647 names are refused before anything is allocated for them.
    val falseLength = byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)
    assertFailsWith<SerializationException> { format.decodeFromByteArray(names, falseLength) }
}
