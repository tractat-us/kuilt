@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.cluster

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import us.tractat.kuilt.test.assertAll
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Each of [frames] reads as if nothing were added, when a newer kuilt has put fields into it that this build does not know (#4572).
 * They are added to each type in the frame by itself, nested ones too, and then to all at once.
 *
 * The types come from [serializer]. So a new kind of frame, or a new type inside one, is red until [frames] has it.
 *
 * Each module with such frames has its own copy, since a shared one would be published API.
 *
 * @param strict the frames' own format, but one that refuses an unknown field. It shows that the fields are there.
 * @param reread reads a frame as the module does, and writes it again.
 */
internal fun <T> assertUnknownFieldsAreSkipped(
    serializer: KSerializer<T>,
    frames: List<ByteArray>,
    strict: BinaryFormat,
    reread: (ByteArray) -> ByteArray,
) {
    val root = serializer.descriptor
    val typesIn = frames.associateWith { frame -> Growing(frame) { true }.also { it.copy(root) }.met }
    val grown = typesIn.flatMap { (frame, types) ->
        (types.map { setOf(it) } + setOf(types)).map { some -> Triple(frame, some, Growing(frame) { it in some }.also { it.copy(root) }.bytes()) }
    }
    assertAll(
        { assertEquals(typesWithFields(root), typesIn.values.flatten().toSet(), "a frame for every type") },
        *grown.map { (frame, types, bytes) ->
            {
                assertEquals(frame.toHexString(), reread(frame).toHexString(), "rig: the frame as it was")
                assertFailsWith<SerializationException>("rig: a strict codec refuses the fields in $types") { strict.decodeFromByteArray(serializer, bytes) }
                assertEquals(frame.toHexString(), reread(bytes).toHexString(), "with fields that nobody knows in $types")
            }
        }.toTypedArray(),
    )
}

/** Every type with fields that a value of [type] can hold, itself included. */
private fun typesWithFields(type: SerialDescriptor, found: MutableSet<String> = mutableSetOf()): Set<String> {
    // An enum lists its values as if each were an object.
    if (type.kind == SerialKind.ENUM || type.hasFields && !found.add(type.name)) return found
    val inside = if (type.kind == PolymorphicKind.SEALED) type.getElementDescriptor(1) else type
    inside.elementDescriptors.forEach { typesWithFields(it, found) }
    return found
}

private val SerialDescriptor.hasFields get() = !isInline && (kind == StructureKind.CLASS || kind == StructureKind.OBJECT)

private val SerialDescriptor.name get() = serialName.removeSuffix("?")

/** Copies [frame], and puts fields that nobody knows in front of and behind the fields of each type that [grows]. */
private class Growing(private val frame: ByteArray, private val grows: (String) -> Boolean) {
    private var at = 0
    private var copied = ByteArray(0)

    /** The types with fields that the frame holds. */
    val met = mutableSetOf<String>()

    fun bytes(): ByteArray = copied.also { check(at == frame.size) { "the rig: read $at of ${frame.size} bytes" } }

    fun copy(type: SerialDescriptor) {
        when {
            next == NULL -> take(1)
            type.isInline -> copy(type.getElementDescriptor(0))
            type.hasFields -> copyFields(type)
            type.kind == PolymorphicKind.SEALED -> open(ARRAY) { copy(type.getElementDescriptor(1).element(takeText())) }
            type.kind == StructureKind.LIST && next == ARRAY -> open(ARRAY) { while (next != END) copy(type.getElementDescriptor(0)) }
            else -> takePlain()
        }
    }

    private fun copyFields(type: SerialDescriptor) {
        met += type.name
        val grows = grows(type.name)
        open(FIELDS) {
            if (grows) copied += unknown("before")
            while (next != END) copy(type.element(takeText()))
            if (grows) copied += unknown("after")
        }
    }

    private fun open(kind: Int, inside: () -> Unit) {
        check(next == kind) { "the rig: ${next.toString(16)} at $at" }
        take(1)
        inside()
        check(next == END) { "the rig: ${next.toString(16)} at $at" }
        take(1)
    }

    private val next: Int get() = frame[at].toInt() and 0xFF

    private fun take(size: Int): ByteArray = frame.copyOfRange(at, at + size).also {
        copied += it
        at += size
    }

    private fun takeText(): String = takePlain().decodeToString()

    /** A number, a truth value, a text or a byte string. Gives the bytes of the last two. */
    private fun takePlain(): ByteArray {
        val head = take(1)[0].toInt() and 0xFF
        val info = head and 0x1F
        check(info <= 27 && head ushr 5 in listOf(0, 1, 2, 3, 7)) { "the rig: ${head.toString(16)} is not a plain value" }
        val argument = if (info < 24) info.toLong() else take(1 shl (info - 24)).fold(0L) { sum, byte -> (sum shl 8) or (byte.toLong() and 0xFF) }
        return if (head ushr 5 in 2..3) take(argument.toInt()) else ByteArray(0)
    }

    private fun SerialDescriptor.element(name: String): SerialDescriptor = getElementDescriptor(getElementIndex(name))

    private companion object {
        const val ARRAY = 0x9F
        const val FIELDS = 0xBF
        const val END = 0xFF
        const val NULL = 0xF6
    }
}

/** What a field may hold: something of every shape that a serializer writes. */
@Serializable
private class Anything(
    val number: Long,
    val negative: Int,
    val share: Double,
    val flag: Boolean,
    val nothing: String?,
    val text: String,
    val bytes: ByteArray,
    val names: Map<String, List<Int>>,
    val inside: List<Anything>,
)

private fun unknown(name: String): ByteArray {
    fun anything(inside: List<Anything>) =
        Anything(9_000_000_000L, -300, 0.5, true, null, "text", byteArrayOf(-1, 0, 127), mapOf("a" to listOf(1, 1_000), "b" to emptyList()), inside)
    val value = anything(listOf(anything(emptyList())))
    // One with bytes as a byte string, and one with them as a list of numbers. A newer build may write either.
    return listOf(true, false).fold(ByteArray(0)) { all, asByteString ->
        val format = Cbor { alwaysUseByteString = asByteString }
        all + format.encodeToByteArray(String.serializer(), "$name-$asByteString") + format.encodeToByteArray(Anything.serializer(), value)
    }
}
