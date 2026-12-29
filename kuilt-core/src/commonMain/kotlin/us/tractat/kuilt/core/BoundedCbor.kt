package us.tractat.kuilt.core

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.modules.SerializersModule

/**
 * [cbor], refusing on decode any input whose claimed lengths its own bytes cannot hold, or whose text is not UTF-8.
 *
 * A CBOR array or map states how many items follow, and `kotlinx.serialization`'s `Cbor` sizes the collection from
 * that number before it reads one item. A frame of a few bytes can so ask for billions of elements, and the process
 * runs out of memory. Catching the failure is no answer: a JVM started with `-XX:+ExitOnOutOfMemoryError` ends at the
 * failed allocation, and Kotlin/Native aborts.
 *
 * So [decodeFromByteArray] first walks the input's structure, allocating nothing it claims, and throws
 * [SerializationException] when a length does not fit, an item is cut short, or the structure is broken.
 *
 * It refuses text that is not valid UTF-8 in the same way. Kotlin puts replacement characters where such bytes stand,
 * and not the same number of them on every platform, so two peers would read one frame as two different values. No text
 * that kotlinx.serialization writes is refused: where a string holds half a surrogate pair, it writes a character that
 * stands for it, which is valid.
 *
 * Whatever else [cbor] would decode, this decodes to the same value, and [encodeToByteArray] writes exactly [cbor]'s
 * bytes, so a peer using the plain format reads and writes the same frames.
 *
 * Every kuilt module decodes a peer's CBOR through this class. Wrap your own format when you decode a peer's frame
 * yourself, with [Swatch.decode] for example, because that decodes with whatever it is given.
 *
 * It does not limit how deeply an input nests.
 *
 * @param cbor the CBOR format to read and write with. Another format's bytes would be refused as broken CBOR.
 * @sample us.tractat.kuilt.core.sampleBoundedCbor
 */
public class BoundedCbor(private val cbor: BinaryFormat) : BinaryFormat {
    override val serializersModule: SerializersModule get() = cbor.serializersModule

    override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray =
        cbor.encodeToByteArray(serializer, value)

    override fun <T> decodeFromByteArray(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T {
        CborWalk(bytes).walkOneItem()
        return cbor.decodeFromByteArray(deserializer, bytes)
    }
}

/**
 * One pass over the first CBOR item (RFC 8949) of [bytes].
 *
 * Every array item, map key, map value and string byte takes at least one byte, so a count larger than the bytes left
 * is false. Walking to the item's end also proves the items are there, so all the collections in the input hold
 * together no more elements than it has bytes. A serializer may still make more of them than that: `:kuilt-crdt` packs the places
 * of compacted list elements, about five to a byte at most. Bytes after the item are left for the decoder to judge.
 *
 * It does not recurse, and keeps one `Int` for each open level, which took at least one byte to open.
 */
private class CborWalk(private val bytes: ByteArray) {
    private var at = 0

    /** For each open level, the items still owed to it, or one of the negative markers for an indefinite length. */
    private var owed = IntArray(INITIAL_LEVELS)
    private var depth = 0

    private val remaining: Int get() = bytes.size - at

    fun walkOneItem() {
        do {
            val complete = readHead()
            if (complete) closeFinishedLevels()
        } while (depth > 0 || !complete)
    }

    /** Reads one head, with the string bytes that follow it. False when an item it opened, or tags, is still to come. */
    private fun readHead(): Boolean {
        val head = nextByte()
        if (head == BREAK) {
            endIndefinite()
            return true
        }
        val info = head and INFO_MASK
        return when (val major = head ushr MAJOR_SHIFT) {
            BYTE_STRING, TEXT_STRING -> {
                if (info == INDEFINITE) skipChunks(major) else skipString(major, info)
                true
            }
            ARRAY -> open(if (info == INDEFINITE) OPEN_ARRAY else readLength(info, unitsPerCount = 1))
            MAP -> open(if (info == INDEFINITE) OPEN_MAP_AT_KEY else readLength(info, unitsPerCount = 2))
            TAG -> {
                skipArgument(info)
                if (remaining > 0 && peekByte() == BREAK) refuse("a tag with no item")
                false
            }
            // A number, or a simple value or float: the argument is the whole item.
            else -> {
                skipArgument(info)
                true
            }
        }
    }

    /** Opens a level owing [items], and says whether it was complete already, as an empty one is. */
    private fun open(items: Int): Boolean {
        if (items == 0) return true
        if (depth == owed.size) owed = owed.copyOf(owed.size * 2)
        owed[depth++] = items
        return false
    }

    /** An item has ended: counts it towards the level that holds it, which may end that level, and so on outwards. */
    private fun closeFinishedLevels() {
        while (depth > 0) {
            val level = depth - 1
            when (owed[level]) {
                OPEN_ARRAY -> return
                OPEN_MAP_AT_KEY -> {
                    owed[level] = OPEN_MAP_AT_VALUE
                    return
                }
                OPEN_MAP_AT_VALUE -> {
                    owed[level] = OPEN_MAP_AT_KEY
                    return
                }
                1 -> depth--
                else -> {
                    owed[level]--
                    return
                }
            }
        }
    }

    private fun endIndefinite() {
        if (depth == 0) refuse("a break outside any item")
        val level = owed[depth - 1]
        if (level != OPEN_ARRAY && level != OPEN_MAP_AT_KEY) refuse("a break where an item is owed")
        depth--
    }

    /** An indefinite-length string: definite chunks of the same [major] type, then a break. */
    private fun skipChunks(major: Int) {
        while (true) {
            val head = nextByte()
            if (head == BREAK) return
            val info = head and INFO_MASK
            if (head ushr MAJOR_SHIFT != major || info == INDEFINITE) refuse("a string chunk of another kind")
            skipString(major, info)
        }
    }

    /** Text is read as it is skipped. In CBOR each chunk of a text is whole UTF-8 of its own. */
    private fun skipString(major: Int, info: Int) {
        val length = readLength(info, unitsPerCount = 1)
        if (major == TEXT_STRING) skipText(end = at + length) else skip(length)
    }

    private fun skipText(end: Int) {
        while (at < end) {
            val lead = nextByte()
            if (lead <= LAST_ASCII) continue
            val more = when (lead) {
                in 0xC2..0xDF -> 1
                in 0xE0..0xEF -> 2
                in 0xF0..0xF4 -> 3
                else -> refuseText()
            }
            if (more > end - at || peekByte() !in secondBytes(lead)) refuseText()
            at++
            repeat(more - 1) { if (nextByte() !in CONTINUATION) refuseText() }
        }
    }

    /** What may follow [lead]. The narrower ranges keep out a longer form than needed, a surrogate, and what is past U+10FFFF. */
    private fun secondBytes(lead: Int): IntRange = when (lead) {
        0xE0 -> AFTER_E0
        0xED -> AFTER_ED
        0xF0 -> AFTER_F0
        0xF4 -> AFTER_F4
        else -> CONTINUATION
    }

    private fun refuseText(): Nothing = refuse("text that is not valid UTF-8")

    /** The length [info] gives, in units of at least one byte each. Refused when the bytes left cannot hold it. */
    private fun readLength(info: Int, unitsPerCount: Int): Int {
        val count = readArgument(info)
        // Negative is a length past Long.MAX_VALUE, which CBOR can write.
        if (count < 0 || count > remaining / unitsPerCount) refuse("a length larger than the $remaining bytes left")
        return count.toInt() * unitsPerCount
    }

    private fun readArgument(info: Int): Long {
        if (info < FIRST_SIZED_ARGUMENT) return info.toLong()
        var value = 0L
        repeat(argumentSize(info)) { value = (value shl Byte.SIZE_BITS) or nextByte().toLong() }
        return value
    }

    private fun skipArgument(info: Int) {
        if (info >= FIRST_SIZED_ARGUMENT) skip(argumentSize(info))
    }

    private fun argumentSize(info: Int): Int {
        if (info > LAST_SIZED_ARGUMENT) refuse("a reserved length encoding")
        return 1 shl (info - FIRST_SIZED_ARGUMENT)
    }

    private fun skip(count: Int) {
        if (count > remaining) refuse("an item cut short")
        at += count
    }

    private fun peekByte(): Int = bytes[at].toInt() and BYTE_MASK

    private fun nextByte(): Int {
        if (remaining == 0) refuse("an item cut short")
        return peekByte().also { at++ }
    }

    /** Says where and what, never the bytes, which are a peer's. */
    private fun refuse(what: String): Nothing =
        throw SerializationException("refused CBOR of ${bytes.size} bytes at byte $at: $what")

    private companion object {
        const val INITIAL_LEVELS = 16

        const val BYTE_MASK = 0xFF
        const val MAJOR_SHIFT = 5
        const val INFO_MASK = 0x1F

        const val BYTE_STRING = 2
        const val TEXT_STRING = 3
        const val ARRAY = 4
        const val MAP = 5
        const val TAG = 6

        /** Below this the head holds the value. From here to [LAST_SIZED_ARGUMENT] it follows, in 1, 2, 4 or 8 bytes. */
        const val FIRST_SIZED_ARGUMENT = 24
        const val LAST_SIZED_ARGUMENT = 27
        const val INDEFINITE = 31
        const val BREAK = 0xFF

        const val LAST_ASCII = 0x7F
        val CONTINUATION = 0x80..0xBF
        val AFTER_E0 = 0xA0..0xBF
        val AFTER_ED = 0x80..0x9F
        val AFTER_F0 = 0x90..0xBF
        val AFTER_F4 = 0x80..0x8F

        const val OPEN_ARRAY = -1
        const val OPEN_MAP_AT_KEY = -2
        const val OPEN_MAP_AT_VALUE = -3
    }
}
