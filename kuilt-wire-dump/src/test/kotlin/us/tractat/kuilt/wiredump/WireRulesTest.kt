package us.tractat.kuilt.wiredump

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborArray
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals

/** Each change to a wire type, made to a real class, and what the comparison with the floor says of it. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
class WireRulesTest {

    @Serializable class Ack(val sender: String, val seq: Long = 0)

    @Serializable class AckWithOptional(val sender: String, val note: String? = null, val seq: Long = 0)

    @Serializable class AckWithRequired(val sender: String, val seq: Long = 0, val epoch: Int)

    @Serializable class AckWithoutSeq(val sender: String)

    @Serializable class AckRenamed(val from: String, val seq: Long = 0)

    @Serializable class AckRetyped(val sender: String, val seq: Int = 0)

    @Serializable class AckNowRequired(val sender: String, val seq: Long)

    @Serializable class AckNowOptional(val sender: String = "", val seq: Long = 0)

    @Serializable class AckReordered(val seq: Long = 0, val sender: String)

    @Serializable class Blob(val bytes: ByteArray)

    @Serializable class BlobAsByteString(@ByteString val bytes: ByteArray)

    @Test
    fun aTypeThatGainsARequiredFieldIsBroken() {
        val says = listOf("T has a new field, epoch, that is not optional. An older member never sends it.")
        assertEquals(says, breaks(Ack::class, AckWithRequired::class, Mark.Growing))
    }

    @Test
    fun aGrowingTypeMayGainAnOptionalFieldAndMayBeReordered() {
        assertEquals(emptyList(), breaks(Ack::class, AckWithOptional::class, Mark.Growing))
        assertEquals(emptyList(), breaks(Ack::class, AckReordered::class, Mark.Growing))
    }

    @Test
    fun aFixedTypeMayDoNeither() {
        assertEquals(emptyList(), breaks(Ack::class, Ack::class, Mark.Fixed))
        assertEquals(changed("+ note: String? (optional)"), breaks(Ack::class, AckWithOptional::class, Mark.Fixed))
        assertEquals(
            changed("- in the order sender: String, seq: Long (optional)", "+ in the order seq: Long (optional), sender: String"),
            breaks(Ack::class, AckReordered::class, Mark.Fixed),
        )
    }

    @Test
    fun aGrowingTypeMayNotLoseOrChangeAField() {
        assertEquals(listOf("T has lost its field seq."), breaks(Ack::class, AckWithoutSeq::class, Mark.Growing))
        assertEquals(
            listOf("T has lost its field sender.", "T has a new field, from, that is not optional. An older member never sends it."),
            breaks(Ack::class, AckRenamed::class, Mark.Growing),
        )
        assertEquals(
            listOf("T writes its field seq another way: it was \"seq: Long (optional)\" and is \"seq: Int (optional)\"."),
            breaks(Ack::class, AckRetyped::class, Mark.Growing),
        )
    }

    /** An older member leaves out a field that was optional, and needs one that was not. */
    @Test
    fun aFieldStaysOptionalOrRequired() {
        assertEquals(1, breaks(Ack::class, AckNowRequired::class, Mark.Growing).size)
        assertEquals(1, breaks(Ack::class, AckNowOptional::class, Mark.Growing).size)
    }

    /** `@ByteString` changes the bytes and not the type. */
    @Test
    fun anAnnotationOfTheCodecIsPartOfTheFormat() = assertEquals(
        listOf("T writes its field bytes another way: it was \"bytes: list<Byte>\" and is \"bytes: list<Byte> @ByteString\"."),
        breaks(Blob::class, BlobAsByteString::class, Mark.Growing),
    )

    @Serializable sealed interface Frame {
        @Serializable @SerialName("ack") class Ack(val seq: Long) : Frame
    }

    @Serializable sealed interface FrameWithAnotherKind {
        @Serializable @SerialName("ack") class Ack(val seq: Long) : FrameWithAnotherKind

        @Serializable @SerialName("nack") class Nack(val seq: Long) : FrameWithAnotherKind
    }

    @Serializable sealed interface FrameWithAnotherTag {
        @Serializable @SerialName("a") class Ack(val seq: Long) : FrameWithAnotherTag
    }

    @Serializable sealed interface FrameWithARequiredField {
        @Serializable @SerialName("ack") class Ack(val seq: Long, val epoch: Int) : FrameWithARequiredField
    }

    @Test
    fun onlyAnOpenTypeMayGainAKind() {
        assertEquals(emptyList(), breaks(Frame::class, FrameWithAnotherKind::class, Mark.Open))
        assertEquals(
            listOf("T has a new kind, nack, and it may only gain optional fields."),
            breaks(Frame::class, FrameWithAnotherKind::class, Mark.Growing),
        )
    }

    @Test
    fun aKindKeepsItsTagAndItsFields() {
        assertEquals(listOf("T has lost its kind ack."), breaks(Frame::class, FrameWithAnotherTag::class, Mark.Open))
        assertEquals(
            listOf("T \"ack\" has a new field, epoch, that is not optional. An older member never sends it."),
            breaks(Frame::class, FrameWithARequiredField::class, Mark.Open),
        )
    }

    @Serializable enum class Side { Left, Right }

    @Serializable enum class SideWithAnother { Left, Right, Both }

    @Serializable enum class SideTurnedRound { Right, Left }

    @Test
    fun anEnumMayNotGainAValueOrBeReordered() {
        assertEquals(changed("+ Both"), breaks(Side::class, SideWithAnother::class, Mark.Fixed))
        assertEquals(
            changed("- in the order Left, Right", "+ in the order Right, Left"),
            breaks(Side::class, SideTurnedRound::class, Mark.Fixed),
        )
    }

    @Test
    fun aChangeInAKindSaysInWhich() =
        assertEquals(changed("+ ack: epoch: Int"), breaks(Frame::class, FrameWithARequiredField::class, Mark.Fixed))

    @Serializable @CborArray class AckAsArray(val sender: String, val seq: Long = 0)

    @Test
    fun anAnnotationOfTheWholeTypeIsPartOfTheFormat() {
        val growing = listOf("T is written another way: it was plain and is @CborArray.")
        assertEquals(growing, breaks(Ack::class, AckAsArray::class, Mark.Growing))
        assertEquals(changed("+ the whole type with @CborArray"), breaks(Ack::class, AckAsArray::class, Mark.Fixed))
    }

    /** Somebody who writes another mark today gets nothing through. */
    @Test
    fun theFloorsMarkDecides() {
        val floor = listOf(wireType(Ack::class, Mark.Fixed))
        assertEquals(1, WireRules.breaks(floor, listOf(wireType(AckWithOptional::class, Mark.Growing))).size)
        assertEquals(1, WireRules.breaks(floor, listOf(wireType(AckWithOptional::class, Mark.Outside))).size)
        assertEquals(1, WireRules.breaks(floor, emptyList()).size)
        assertEquals(emptyList(), WireRules.breaks(listOf(wireType(Ack::class, Mark.Outside)), emptyList()))
    }

    @Test
    fun aMarkThatCannotBeTrueIsNamed() {
        fun type(name: String, mark: Mark, vararg holds: String) =
            WireType(name, mark, Shape.Fields(holds.map { Field("f", "list<$it>?", optional = false) }))
        fun wrong(vararg types: WireType) = WireRules.wrongMarks(types.toList()).size
        val open = WireType("k.Open", Mark.Open, Shape.OneOf(emptyMap()))
        assertEquals(0, wrong(type("k.A", Mark.Fixed, "k.B"), type("k.B", Mark.Fixed), type("k.C", Mark.Growing, "k.A"), open))
        assertEquals(1, wrong(type("k.New", Mark.Unmarked)), "no mark")
        assertEquals(1, wrong(WireType("k.Side", Mark.Growing, Shape.Enumerated(listOf("Left")))), "an enum that grows")
        assertEquals(1, wrong(type("k.A", Mark.Open)), "open without kinds")
        assertEquals(1, wrong(type("k.A", Mark.Fixed, "k.B"), type("k.B", Mark.Growing)), "fixed around growing")
        assertEquals(1, wrong(type("k.A", Mark.Growing, "k.B"), type("k.B", Mark.Outside)), "growing around outside")
        assertEquals(1, wrong(type("k.A", Mark.Growing, "k.Open"), open), "anything around open")
        assertEquals(0, wrong(type("k.A", Mark.Fixed, "k.B{t: Int}"), type("k.B", Mark.Outside)), "written out, so not a reference")
    }

    private fun changed(vararg lines: String) =
        listOf((listOf("T is fixed and has changed:") + lines).joinToString("\n    "))

    private fun breaks(floor: KClass<*>, now: KClass<*>, mark: Mark): List<String> =
        WireRules.breaks(listOf(wireType(floor, mark)), listOf(wireType(now, mark)))
}
