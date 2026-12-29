@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Several writes that travel as one change. [JsonCrdtTest] is about what a single write does. */
class JsonEditorTest {
    private val ann = ReplicaId("Ann")
    private val bob = ReplicaId("Bob")
    private val venues = JsonPath("venues")

    private fun text(value: String) = JsonContent.Value(value)
    private fun venue(name: String, price: Int) = JsonContent.Object("name" to text(name), "price" to JsonContent.Value(price))

    private val shortlist = JsonCrdt.empty().piece { it.edit(ann) { set(venues, JsonContent.List(venue("bar", 40), venue("café", 25))) } }
    private val cafe = venues / shortlist.elements(venues)[1]

    @Test
    fun aWriteCanGoBelowAnElementThatWasJustAdded() {
        lateinit var pier: ElementId
        lateinit var soup: ElementId
        val doc = shortlist.piece {
            it.edit(bob) {
                pier = insert(venues, after = elements(venues).lastOrNull(), venue("pier", 5))
                set(venues / pier / "price", JsonContent.Value(6))
                soup = insert(venues / pier / "dishes", after = null, text("soup"))
                set(venues / pier / "dishes" / soup, text("cold soup"))
            }
        }
        val dishes = JsonContent.List(text("cold soup"))
        assertAll(
            { assertEquals(JsonContent.Object("name" to text("pier"), "price" to JsonContent.Value(6), "dishes" to dishes), doc[venues / pier]) },
            { assertEquals(pier, doc.elements(venues).last()) },
            { assertEquals(listOf(soup), doc.elements(venues / pier / "dishes")) },
        )
    }

    /** Whatever way it is read. */
    @Test
    fun aBlockReadsWhatItHasWritten() {
        val seen = mutableListOf<Any?>()
        fun JsonEditor.look() {
            seen.addAll(listOf(this["title"], this[JsonPath("title")], content.fields["title"], elements(venues).size))
        }
        shortlist.edit(bob) {
            look()
            set(JsonPath("title"), text("Dinner"))
            remove(cafe)
            look()
            remove(JsonPath("title"))
            look()
        }
        val dinner = text("Dinner")
        assertEquals(listOf(null, null, null, 2, dinner, dinner, dinner, 1, null, null, null, 1), seen)
    }

    /** At random over all three kinds of write, on documents where two people have written at once. */
    @Test
    fun writesInOneBlockAreTheSameWritesOneAfterTheOther() {
        var writes = 0
        var changed = 0
        repeat(300) { seed ->
            val random = Random(seed)
            fun play(doc: JsonCrdt, who: ReplicaId, count: Int) = List(count) { write(random) }.fold(doc) { now, each -> now.piece { it.edit(who, each) } }
            val common = play(JsonCrdt.empty(), ann, 5)
            val elsewhere = play(common, ann, 4)
            val start = play(common, bob, 4).piece(play(common, ReplicaId("Cy"), 4))

            val block = List(1 + random.nextInt(6)) { write(random) }
            val together = start.edit(bob) { block.forEach { it() } }.delta
            val changes = mutableListOf<JsonCrdt>()
            val oneByOne = block.fold(start) { now, each -> now.edit(bob, each).delta.also { changes += it }.let(now::piece) }
            writes += block.size
            if (oneByOne != start) changed++
            assertAll(
                { assertEquals(oneByOne, start.piece(together), "seed $seed: for the author") },
                { assertEquals(changes.fold(JsonCrdt.empty(), JsonCrdt::piece), together, "seed $seed: what travels") },
                { assertEquals(bytes(changes.fold(elsewhere, JsonCrdt::piece)), bytes(elsewhere.piece(together)), "seed $seed: for somebody else") },
            )
        }
        assertTrue(writes > 900 && changed > 250, "$writes writes, and $changed blocks that changed something")
    }

    /** A write that finds its own place in the document as it is when it runs, and so never fails. */
    private fun write(random: Random): JsonEditor.() -> Unit {
        val (kind, key, deep, spot, value) = List(5) { random.nextInt(1000) }
        return {
            val top = JsonPath("k${key % 2}")
            val ids = elements(top)
            val path = when (deep % 4) {
                0 -> top
                1 -> top / "f"
                else -> if (ids.isEmpty()) top else (top / ids[spot % ids.size]).let { if (deep % 4 == 2) it else it / "f" }
            }
            when (kind % 5) {
                0 -> remove(path)
                1 -> set(path, text("v$value"))
                2 -> set(path, JsonContent.List(text("v$value"), JsonContent.Object("f" to text("w$value"))))
                else -> elements(path).let { insert(path, if (it.isEmpty()) null else it[spot % it.size], text("v$value")) }
            }
        }
    }

    private fun bytes(doc: JsonCrdt): String = Cbor.encodeToByteArray(JsonCrdt.serializer(), doc).toHexString()

    /** The second write is refused, so the first is not made either, unless the block says to go on. */
    @Test
    fun aBlockThatThrowsChangesNothing() {
        val without = shortlist.piece { it.edit(ann) { remove(cafe) } }
        val title = JsonPath("title")
        var after = without
        assertFailsWith<ElementGoneException> {
            after = after.piece {
                it.edit(bob) {
                    set(title, text("Dinner"))
                    set(cafe / "price", JsonContent.Value(20))
                }
            }
        }
        val caught = without.piece {
            it.edit(bob) {
                set(title, text("Dinner"))
                assertFailsWith<ElementGoneException> { set(cafe / "price", JsonContent.Value(20)) }
                insert(venues, after = null, text("pier"))
            }
        }
        assertAll(
            { assertEquals(without, after) },
            { assertEquals(text("Dinner"), caught["title"]) },
            { assertEquals(JsonContent.List(text("pier"), venue("bar", 40)), caught["venues"]) },
        )
    }

    /** A write can fail when half of it is made. The next one is as if it had never been tried. */
    @Test
    fun aWriteThatFailsHalfwayLeavesNothing() {
        val halves = JsonContent.List(text("fine"), text("half of \uD83D"))
        fun JsonEditor.first() = set(JsonPath("title"), text("Dinner"))
        fun JsonEditor.last() = set(cafe / "price", JsonContent.Value(20))
        val tried = shortlist.edit(bob) {
            first()
            assertFailsWith<IllegalArgumentException> { set(venues, halves) }
            assertFailsWith<IllegalArgumentException> { insert(venues, after = null, halves) }
            last()
        }
        assertEquals(shortlist.edit(bob) { first(); last() }.delta, tried.delta)
    }

    /** A name that was used and replaced in one block has not travelled. It counts as used all the same. */
    @Test
    fun whatIsReplacedInOneBlockStaysInTheHistory() {
        val title = JsonPath("title")
        val change = JsonCrdt.empty().edit(bob) {
            set(title, text("a"))
            set(title, text("b"))
            remove(title)
            set(title, text("c"))
        }.delta
        val next = change.edit(bob) { set(title, text("d")) }.delta
        assertAll(
            { assertEquals(text("c"), change["title"]) },
            { assertEquals(3L, change.document.context.vv[bob]) },
            { assertEquals(4L, next.document["title"]?.dots?.single()?.seq) },
            { assertEquals(text("d"), change.piece(next)["title"]) },
        )
    }

    @Test
    fun aBlockThatWritesNothingGivesAnEmptyChange() = assertAll(
        { assertEquals(JsonCrdt.empty(), shortlist.edit(bob) { }.delta) },
        { assertEquals(JsonCrdt.empty(), shortlist.edit(bob) { remove(JsonPath("poll")) }.delta, "nothing was there") },
    )

    /** Its change has left, so a write would be lost without a word. A read would show an old document. */
    @Test
    fun anEditorCannotBeUsedAfterItsBlock() {
        lateinit var ended: JsonEditor
        lateinit var thrown: JsonEditor
        shortlist.edit(bob) { ended = this }
        assertFailsWith<ElementGoneException> { shortlist.piece { it.edit(ann) { remove(cafe) } }.edit(bob) { thrown = this; set(cafe, text("café")) } }
        val uses = listOf<JsonEditor.() -> Unit>(
            { set(venues, text("none")) },
            { insert(venues, null, text("pier")) },
            { remove(venues) },
            { elements(venues) },
            { this["venues"] },
            { this[venues] },
            { content },
        )
        assertAll(
            *uses.flatMapIndexed { index, use ->
                listOf(ended, thrown).map { editor ->
                    { assertTrue("this edit has ended" in assertFailsWith<IllegalStateException>("use $index") { editor.use() }.message.orEmpty()) }
                }
            }.toTypedArray(),
        )
    }

    /**
     * What `edit` cannot prevent. Bob makes two edits of the same document and merges them by hand. Both count alike, so each
     * deletes what the other wrote. The second has to be made on the document that has the first.
     */
    @Test
    fun twoEditsOfOneDocumentDeleteEachOther() {
        fun name(doc: JsonCrdt) = doc.edit(bob) { set(cafe / "name", text("Rosa")) }
        fun price(doc: JsonCrdt) = doc.edit(bob) { set(cafe / "price", JsonContent.Value(20)) }
        val wrong = shortlist.piece(name(shortlist)).piece(price(shortlist))
        val right = shortlist.piece(::name).piece(::price)
        assertAll(
            { assertEquals(JsonContent.Object(), wrong[cafe], "neither a name nor a price") },
            { assertEquals(venue("Rosa", 20), right[cafe]) },
            { assertNotEquals(right, wrong) },
        )
    }
}
