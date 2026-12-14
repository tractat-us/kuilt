package us.tractat.kuilt.heddle

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.buildSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeCollection

/**
 * A `formatVersion` this release does not read, of a [what] ("snapshot" or "delta"): thrown by a
 * [FormatEnvelopeSerializer], answered by [LocalHeddle.decode] and [LocalHeddle.decodeDelta] as
 * [RestoreResult.UnsupportedVersion] with [supported].
 */
internal class UnsupportedFormat(what: String, val found: Int, val supported: List<Int>) :
    SerializationException("$what format $found is not one of $supported")

/**
 * The envelope every stored heddle value is written in: a two-element sequence,
 * `[formatVersion, state]`, with `state` in that version's surrogate. [LocalHeddleSnapshot] and
 * [LocalHeddleDelta] each have one, with their own version line.
 *
 * It is a sequence rather than an object so that its order is part of its type: a store that
 * reorders an object's keys, as Postgres `jsonb` does, cannot move `state` ahead of
 * `formatVersion`, and every format writes and reads the version first. The version decides how
 * `state` is read, so a format this release does not know is refused before any of its state is
 * decoded. A sequence with its elements the other way round, with fewer than two, or with a third,
 * is malformed.
 *
 * @param serialName the descriptor's name, the value type's qualified name.
 * @param what the value's name in a refusal: "snapshot" or "delta".
 * @param supported every format this release reads, oldest first.
 * @param writtenState the descriptor of the surrogate this release writes.
 */
internal abstract class FormatEnvelopeSerializer<T>(
    serialName: String,
    private val what: String,
    private val supported: List<Int>,
    writtenState: SerialDescriptor,
) : KSerializer<T> {

    /**
     * A LIST of exactly two elements, `formatVersion` an `Int` and `state` the surrogate of the
     * format this release writes: the fixed-shape list the library's `StructureKind.LIST`
     * documentation allows for. LIST, so that every format reads it in order. Its own name and its
     * own element types, so that schema tooling and descriptor-driven formats see what is actually
     * written.
     */
    @OptIn(InternalSerializationApi::class)
    final override val descriptor: SerialDescriptor = buildSerialDescriptor(serialName, StructureKind.LIST) {
        element("formatVersion", Int.serializer().descriptor)
        element("state", writtenState)
    }

    /** The format [value] is written in. */
    protected abstract fun versionOf(value: T): Int

    /** Write [value]'s state, in the surrogate of [versionOf] it, as element [index] of [descriptor]. */
    protected abstract fun encodeState(encoder: CompositeEncoder, descriptor: SerialDescriptor, index: Int, value: T)

    /** `state` as format [version] wrote it, element [index] of [descriptor]. One arm per entry of [supported]. */
    protected abstract fun decodeState(decoder: CompositeDecoder, descriptor: SerialDescriptor, index: Int, version: Int): T

    final override fun serialize(encoder: Encoder, value: T) {
        encoder.encodeCollection(descriptor, collectionSize = ELEMENTS) {
            encodeIntElement(descriptor, VERSION, versionOf(value))
            encodeState(this, descriptor, STATE, value)
        }
    }

    /**
     * Reads the size first, as a size-prefixed format needs: such a format would otherwise hand the
     * size back as the version. JSON, and CBOR's indefinite-length arrays, report no size (`-1`).
     * Then the version, the state and the end, in that order. A LIST is read by position, so the
     * order is the code's and there is no state-before-version case to refuse.
     */
    @OptIn(ExperimentalSerializationApi::class)
    final override fun deserialize(decoder: Decoder): T = decoder.decodeStructure(descriptor) {
        val size = decodeCollectionSize(descriptor)
        if (size != -1 && size != ELEMENTS) {
            throw SerializationException("a $what is a sequence of $ELEMENTS elements, but this one has $size")
        }
        if (decodeSequentially()) {
            val version = decodeIntElement(descriptor, VERSION).also(::requireSupported)
            return@decodeStructure decodeState(this, descriptor, STATE, version)
        }
        if (!hasNextElement()) throw SerializationException("a $what has no formatVersion")
        val version = decodeIntElement(descriptor, VERSION).also(::requireSupported)
        if (!hasNextElement()) throw SerializationException("a $what of format $version has no state")
        val state = decodeState(this, descriptor, STATE, version)
        // CBOR looks up an element's annotations in the descriptor before it hands back the
        // element's index, so an element past the state asks about an index the descriptor does not
        // describe, and it throws: that, too, is an element past the state.
        val pastState = try {
            hasNextElement()
        } catch (_: IndexOutOfBoundsException) {
            true
        }
        if (pastState) throw SerializationException("a $what has an element past its state")
        state
    }

    /** Whether the sequence holds another element. */
    private fun CompositeDecoder.hasNextElement(): Boolean = decodeElementIndex(descriptor) != CompositeDecoder.DECODE_DONE

    /** Throws [UnsupportedFormat] unless [found] is one of [supported]. */
    protected fun requireSupported(found: Int) {
        if (found !in supported) throw UnsupportedFormat(what, found, supported)
    }

    private companion object {
        const val VERSION = 0
        const val STATE = 1
        const val ELEMENTS = 2
    }
}
