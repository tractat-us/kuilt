package us.tractat.kuilt.wiredump

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.io.path.createTempDirectory
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What the dump finds in a module's classes, and what turns `checkWireFormats` red. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
class ModuleDumpTest {

    @Serializable @JvmInline value class Id(val value: String)

    @Serializable @CborArray private class Stored(val ids: Map<Id, List<Long>>, val next: Stored? = null)

    @Serializable class Box<V>(val value: V, val more: Set<V> = emptySet())

    @Serializable class Holder(val box: Box<Id>, val boxes: Map<String, Map<String, Int>>)

    class ByHand<V>(vSerializer: KSerializer<V>) : KSerializer<Box<V>> {
        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("Box") {
            element("v", vSerializer.descriptor)
            element("n", Int.serializer().descriptor, isOptional = true)
        }

        override fun serialize(encoder: Encoder, value: Box<V>) = error("only its descriptor is read")

        override fun deserialize(decoder: Decoder): Box<V> = error("only its descriptor is read")
    }

    class TakesANumber(@Suppress("unused") val number: Int) : KSerializer<Int> by Int.serializer()

    private val file = createTempDirectory("dump").toFile().resolve("api/wire/m.wire")

    @Test
    fun everySerializerIsFoundPrivateAndHandWrittenOnesToo() {
        val here = "us.tractat.kuilt.wiredump.ModuleDumpTest"
        update(Id::class, Stored::class, Box::class, Holder::class, ByHand::class)
        assertEquals(
            """
            unmarked $here.Box = fields
              value: V
              more: list<V> (optional)

            unmarked $here.ByHand = fields
              v: V
              n: Int (optional)

            unmarked $here.Holder = fields
              box: $here.Box{value: $here.Id, more: list<$here.Id> (optional)}
              boxes: map<String, map<String, Int>>

            unmarked $here.Id = String

            unmarked $here.Stored = fields @CborArray
              ids: map<$here.Id, list<Long>>
              next: $here.Stored? (optional)

            """.trimIndent(),
            file.readText().substringAfter("\n\n"),
        )
    }

    /** Left out, its format could change unseen. */
    @Test
    fun aSerializerThatCannotBeMadeFailsTheDump() {
        assertFailsWith<IllegalStateException> { dump(TakesANumber::class) }
    }

    @Test
    fun aModuleIsRedFromItsFirstSerializerOn() {
        assertEquals(1, dump(Id::class).differences().size, "no file yet")
        update(Id::class)
        assertEquals(emptyList(), dump(Id::class).differences())
        assertEquals(name("Holder"), dump(Id::class, Holder::class).differences().first(), "a second serializer")
        assertEquals(1, dump().differences().size, "a file and no serializers")
    }

    @Test
    fun anEditedDumpIsRed() {
        update(Stored::class)
        file.writeText(file.readText().replace("next: ", "following: "))
        val here = name("Stored")
        assertEquals(listOf(here, "  - following: $here? (optional)", "  + next: $here? (optional)"), dump(Stored::class).differences())
    }

    /** They are the part written by hand. */
    @Test
    fun anUpdateKeepsTheMarksAndTheComments() {
        update(Id::class)
        file.writeText(file.readText().replace("unmarked us", "// The id of a peer.\nfixed us"))
        assertEquals(emptyList(), dump(Id::class).differences())
        update(Id::class, Holder::class)
        assertEquals(
            listOf(Mark.Unmarked to emptyList(), Mark.Fixed to listOf("// The id of a peer.")),
            WireText.read(file.readText()).map { it.mark to it.notes },
        )
    }

    private fun name(type: String) = "us.tractat.kuilt.wiredump.ModuleDumpTest.$type"

    private fun dump(vararg types: KClass<*>) = ModuleDump("m", file, serializersOf(*types))

    private fun update(vararg types: KClass<*>) = dump(*types).update()
}
