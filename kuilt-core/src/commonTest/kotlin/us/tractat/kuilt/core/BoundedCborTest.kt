@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.core

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// not wire vectors: CBOR that this build has to refuse or read to its end, all made up

/**
 * [BoundedCbor] refuses a false length, and text that is not UTF-8, before the decoder underneath sees a byte. It changes nothing else.
 *
 * The refusals are asserted through [DecoderCalls], which counts the decoder's calls. A truncated frame makes the plain
 * format throw too, and with a list claiming two billion items it may not get to throw at all.
 */
class BoundedCborTest {
    @Serializable
    private data class Sample(
        val name: String,
        val numbers: List<Int>,
        val byKey: Map<String, List<Long>>,
        val bytes: ByteArray,
        val nested: Sample? = null,
        val real: Double = 0.5,
        val flag: Boolean = true,
    )

    private val sample = Sample("a", listOf(1, 1_000_000, -5), mapOf("k" to listOf(1L, Long.MIN_VALUE), "" to emptyList()), ByteArray(300) { it.toByte() })
        .let { it.copy(name = "outer", nested = it) }

    private val formats = listOf(
        Cbor,
        Cbor { alwaysUseByteString = true },
        Cbor { useDefiniteLengthEncoding = true },
        Cbor { encodeDefaults = true },
    )

    @Test
    fun writesThePlainFormatsBytesAndReadsThemBack() {
        for (plain in formats) {
            val bounded = BoundedCbor(plain)
            val written = plain.encodeToByteArray(Sample.serializer(), sample)
            val read = bounded.decodeFromByteArray(Sample.serializer(), written)
            assertAll(
                { assertContentEquals(written, bounded.encodeToByteArray(Sample.serializer(), sample)) },
                { assertContentEquals(written, plain.encodeToByteArray(Sample.serializer(), read)) },
            )
        }
    }

    @Test
    fun refusesALengthTheBytesCannotHold() = assertAll(
        { assertRefused("9a7fffffff") }, // an array of 2^31 - 1
        { assertRefused("9bffffffffffffffff") }, // an array of 2^64 - 1
        { assertRefused("ba7fffffff") }, // a map
        { assertRefused("5a7fffffff") }, // a byte string
        { assertRefused("7a7fffffff") }, // a text string
        { assertRefused("830102") }, // one item short
        { assertRefused("a201020304".dropLast(2)) }, // one map value short
        { assertRefused("a3010203040506".dropLast(4)) }, // a pair short
        { assertRefused("a16161" + "9a7fffffff") }, // inside a map
        { assertRefused("9f" + "9a7fffffff") }, // inside an array of no stated length
        { assertRefused("c1" + "9a7fffffff") }, // under a tag
        { assertRefused("5f" + "5a7fffffff") }, // a chunk of a byte string
        { assertRefused("82" + "83010203") }, // the outer array's second item is missing
    )

    @Test
    fun refusesBrokenStructure() = assertAll(
        { assertRefused("") },
        { assertRefused("ff") }, // a break outside any item
        { assertRefused("82ff") }, // a break in an array that stated its length
        { assertRefused("bf01ff") }, // a break where a map's value is owed
        { assertRefused("9f") }, // never ended
        { assertRefused("c1") }, // a tag with no item
        { assertRefused("9c") }, // a reserved length encoding
        { assertRefused("5f6161ff") }, // a text chunk in a byte string
    )

    @Test
    fun refusesTextThatIsNotUtf8() = assertAll(
        { assertRefused("63eda080") }, // half a surrogate pair
        { assertRefused("63edbfbf") }, // the other half
        { assertRefused("66eda081edb080") }, // both halves, each for itself
        { assertRefused("61c3") }, // cut after the first of two bytes
        { assertRefused("62e282") }, // of three
        { assertRefused("63f09f98") }, // of four
        { assertRefused("62c328") }, // the second byte is of something else
        { assertRefused("63e28228") }, // the third is
        { assertRefused("64f09f9828") }, // the fourth is
        { assertRefused("62c0af") }, // a slash in two bytes
        { assertRefused("62c1bf") },
        { assertRefused("63e09fbf") }, // two bytes' worth in three
        { assertRefused("64f08fbfbf") }, // three bytes' worth in four
        { assertRefused("64f4908080") }, // U+110000
        { assertRefused("64f5808080") },
        { assertRefused("6180") }, // nothing before it to go on from
        { assertRefused("61ff") },
        { assertRefused("a1" + "61ff" + "01") }, // a map's key
        { assertRefused("82" + "61c3" + "61a9") }, // a character over two texts
        { assertRefused("7f" + "61c3" + "61a9" + "ff") }, // and over two chunks of one
        { assertRefused("c1" + "61ff") }, // under a tag
    )

    @Test
    fun handsOverEveryCharacterThatThereIs() {
        val characters = (0..0x10FFFF).filter { it !in 0xD800..0xDFFF }
        val text = buildString {
            for (each in characters) {
                if (each < 0x10000) append(each.toChar())
                else append((0xD800 + (each - 0x10000 shr 10)).toChar()).append((0xDC00 + (each - 0x10000 and 0x3FF)).toChar())
            }
        }
        val wire = Cbor.encodeToByteArray(String.serializer(), text)
        assertEquals(text, BoundedCbor(Cbor).decodeFromByteArray(String.serializer(), wire))
    }

    @Test
    fun handsOverTextInChunksAndBytesThatAreNoText() = assertAll(
        { assertReaches("7f" + "62c3a9" + "60" + "6161" + "ff") },
        { assertReaches("43eda080") },
        { assertReaches("5f" + "41ff" + "ff") },
    )

    /** Each target writes something of its own for half a surrogate pair. A peer has to be able to read it. */
    @Test
    fun everyTextThatIsWrittenCanBeRead() {
        val format = BoundedCbor(Cbor)
        val half = listOf("\uD800", "\uDC00", "a\uD83D", "\uD83Da", "\uDE00\uD83D", "\uD83D\uD83D\uDE00", "\uD800\u00e9")
        for (text in half) {
            val read = format.decodeFromByteArray(String.serializer(), format.encodeToByteArray(String.serializer(), text))
            // What is written for the half that is missing differs by target. What stands around it does not.
            assertEquals(text.filter { !it.isSurrogate() }, read.filter { it == 'a' || it == '\u00e9' })
        }
    }

    @Test
    fun handsOverWhatIsWhole() = assertAll(
        { assertReaches("80") },
        { assertReaches("8301820203a0") },
        { assertReaches("bf6161" + "9f01ff" + "ff") },
        { assertReaches("5f41004100ff") },
        { assertReaches("c1fb3ff0000000000000") },
        { assertReaches("f6") },
    )

    @Test
    fun readsNestingOfAnyDepthWithoutRecursing() = assertReaches("81".repeat(100_000) + "00")

    @Test
    fun aListOfByteStringsIsReadWhole() {
        val format = BoundedCbor(Cbor { alwaysUseByteString = true })
        val lists = ListSerializer(ByteArraySerializer())
        val wires = List(40) { size -> ByteArray(size) { size.toByte() } }
        val read = format.decodeFromByteArray(lists, format.encodeToByteArray(lists, wires))
        assertEquals(wires.map { it.toList() }, read.map { it.toList() })
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun assertRefused(hex: String) {
        val inner = DecoderCalls()
        assertFailsWith<SerializationException>(hex) { BoundedCbor(inner).decodeFromByteArray(DecoderCalls.AnyValue, hex.hexToByteArray()) }
        assertEquals(0, inner.reached, "$hex reached the decoder")
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun assertReaches(hex: String) {
        val inner = DecoderCalls()
        BoundedCbor(inner).decodeFromByteArray(DecoderCalls.AnyValue, hex.hexToByteArray())
        assertEquals(1, inner.reached, "${hex.take(40)} never reached the decoder")
    }

    /** Stands where the plain format does, and counts how often it was asked to decode. */
    private class DecoderCalls : BinaryFormat {
        var reached = 0
            private set

        override val serializersModule: SerializersModule = EmptySerializersModule()

        override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray = error("only decodes")

        override fun <T> decodeFromByteArray(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T {
            reached++
            return deserializer.deserialize(NothingToRead)
        }

        /** Reads nothing, so it takes any bytes. */
        object AnyValue : DeserializationStrategy<Unit> {
            override val descriptor: SerialDescriptor = Unit.serializer().descriptor

            override fun deserialize(decoder: Decoder) = Unit
        }

        private object NothingToRead : AbstractDecoder() {
            override val serializersModule: SerializersModule = EmptySerializersModule()

            override fun decodeElementIndex(descriptor: SerialDescriptor): Int = CompositeDecoder.DECODE_DONE
        }
    }
}
