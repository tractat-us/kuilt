@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A shared document as an app uses it. [DocumentTest] is about what is inside, and `recreate` plays its histories. */
class JsonCrdtTest {
    private val ann = ReplicaId("Ann")
    private val bob = ReplicaId("Bob")
    private val start = JsonCrdt.empty()
    private val venues = JsonPath("venues")

    private fun text(value: String) = JsonContent.Value(value)
    private fun values(vararg values: String) = JsonContent.Value(values.mapTo(mutableSetOf()) { JsonValue.Str(it) })
    private fun venue(name: String, price: Int) = JsonContent.Object("name" to text(name), "price" to JsonContent.Value(price))

    /** Ann's shortlist: the bar, the café and the park. */
    private val shortlist = start.piece { it.set(ann, venues, JsonContent.List(venue("bar", 40), venue("café", 25), venue("park", 0))) }

    private fun JsonCrdt.names(): List<JsonContent?> =
        (this["venues"] as JsonContent.List).elements.map { (it as JsonContent.Object).fields["name"] }

    /** What both hold after merging, which has to be the same in both orders. */
    private fun merged(byAnn: JsonCrdt, byBob: JsonCrdt): JsonCrdt = byAnn.piece(byBob).also { assertEquals(it, byBob.piece(byAnn)) }

    // ---- Reading and writing ----

    @Test
    fun setThenGet() {
        val doc = JsonCrdt.empty().piece { it.set(ann, JsonPath("title"), JsonContent.Value("Dinner")) }
        assertAll(
            { assertEquals(JsonContent.Value("Dinner"), doc["title"]) },
            { assertEquals(setOf("title"), doc.keys) },
            { assertNull(doc["place"]) },
        )
    }

    @Test
    fun plainKotlinValuesCanBeWritten() = assertAll(
        { assertEquals(JsonContent.Value(JsonValue.Str("a")), JsonContent.Value("a")) },
        { assertEquals(JsonContent.Value(JsonValue.Num(2.0)), JsonContent.Value(2)) },
        { assertEquals(JsonContent.Value(JsonValue.Num(2.5)), JsonContent.Value(2.5)) },
        { assertEquals(JsonContent.Value(JsonValue.Bool(true)), JsonContent.Value(true)) },
        { assertEquals(JsonContent.Object(emptyMap()), JsonContent.Object()) },
        { assertEquals(JsonContent.List(emptyList()), JsonContent.List()) },
        { assertFailsWith<IllegalArgumentException> { JsonContent.Value(emptySet()) } },
    )

    @Test
    fun theWholeDocumentIsReadAtOnce() {
        val doc = shortlist.piece { it.set(bob, JsonPath("poll") / "votes" / "Bob", text("park")) }
        val whole = JsonContent.Object(
            "venues" to JsonContent.List(venue("bar", 40), venue("café", 25), venue("park", 0)),
            "poll" to JsonContent.Object("votes" to JsonContent.Object("Bob" to text("park"))),
        )
        assertAll({ assertEquals(whole, doc.content) }, { assertEquals(JsonContent.Object(), start.content) })
    }

    // ---- Two people at once ----

    @Test
    fun nestedObjectMerge() {
        val name = JsonPath("profile") / "name"
        val city = JsonPath("profile") / "city"
        val byAnn = JsonCrdt.empty().piece { it.set(ann, name, JsonContent.Value("Ann")) }
        val byBob = JsonCrdt.empty().piece { it.set(bob, city, JsonContent.Value("Paris")) }
        val both = JsonContent.Object("name" to JsonContent.Value("Ann"), "city" to JsonContent.Value("Paris"))
        assertEquals(both, byAnn.piece(byBob)["profile"])
    }

    @Test
    fun addWinsOverConcurrentRemove() {
        val title = JsonPath("title")
        val both = JsonCrdt.empty().piece { it.set(ann, title, JsonContent.Value("Dinner")) }
        val byAnn = both.piece { it.remove(ann, title) }
        val byBob = both.piece { it.set(bob, title, JsonContent.Value("Lunch")) }
        assertEquals(JsonContent.Value("Lunch"), byAnn.piece(byBob)["title"])
    }

    @Test
    fun concurrentScalarWritesProduceMultiValue() {
        val title = JsonPath("title")
        val byAnn = JsonCrdt.empty().piece { it.set(ann, title, JsonContent.Value("Dinner")) }
        val byBob = JsonCrdt.empty().piece { it.set(bob, title, JsonContent.Value("Lunch")) }
        val both = byAnn.piece(byBob)
        val settled = both.piece { it.set(ann, title, JsonContent.Value("Dinner")) }
        assertAll(
            { assertEquals(setOf<JsonValue>(JsonValue.Str("Dinner"), JsonValue.Str("Lunch")), (both["title"] as JsonContent.Value).candidates) },
            { assertEquals(JsonContent.Value("Dinner"), settled["title"]) },
        )
    }

    /** What was read can be written elsewhere as it is, and stays open there. */
    @Test
    fun aCopyOfAConflictIsAConflict() {
        val title = JsonPath("title")
        val both = merged(start.piece { it.set(ann, title, text("Dinner")) }, start.piece { it.set(bob, title, text("Lunch")) })
        val copied = both.piece { it.set(ann, JsonPath("copy"), checkNotNull(it["title"])) }
        assertEquals(values("Dinner", "Lunch"), copied["copy"])
    }

    // ---- Lists ----

    @Test
    fun theIdsOfAListAreInStepWithItsElements() {
        val ids = shortlist.elements(venues)
        assertEquals((shortlist["venues"] as JsonContent.List).elements, ids.map { shortlist[venues / it] })
    }

    @Test
    fun anElementGoesToTheFrontOrTheEndOrAfterAnother() {
        fun with(after: ElementId?) = shortlist.piece { it.insert(bob, venues, after, venue("pier", 5)) }.names()
        val ids = shortlist.elements(venues)
        assertAll(
            { assertEquals(listOf("pier", "bar", "café", "park").map(::text), with(after = null)) },
            { assertEquals(listOf("bar", "pier", "café", "park").map(::text), with(after = ids[0])) },
            { assertEquals(listOf("bar", "café", "park", "pier").map(::text), with(after = ids.lastOrNull())) },
        )
    }

    /** So an app can go on with what it has just added. */
    @Test
    fun theChangeSaysTheIdOfANewElement() {
        val inner = venues / shortlist.elements(venues)[1] / "dishes"
        val change = shortlist.insert(bob, inner, after = null, text("soup"))
        val dish = change.delta.elements(inner).single()
        assertEquals(text("soup"), shortlist.piece(change)[inner / dish])
    }

    /** An id holds for as long as the element is there, whatever is written in it and beside it. */
    @Test
    fun anElementKeepsItsIdWhenItIsWritten() {
        val cafe = shortlist.elements(venues)[1]
        val byAnn = shortlist.piece { it.set(ann, venues / cafe / "price", JsonContent.Value(22)) }.piece { it.set(ann, venues / cafe / "name", text("Café")) }
        val byBob = shortlist.piece { it.remove(bob, venues / it.elements(venues)[0]) }
        assertAll(
            { assertEquals(venue("Café", 22), merged(byAnn, byBob)[venues / cafe]) },
            { assertEquals(cafe, merged(byAnn, byBob).elements(venues).first()) },
        )
    }

    /**
     * Bob has the café on his screen, and Ann's remove arrives before his tap. He can still add something after it, and it goes
     * where the café stood.
     */
    @Test
    fun somethingCanBePutAfterAnElementThatIsGone() {
        val cafe = shortlist.elements(venues)[1]
        val without = shortlist.piece { it.remove(ann, venues / cafe) }
        val nothingLeft = shortlist.piece { it.remove(ann, venues) }
        assertAll(
            { assertEquals(listOf("bar", "pier", "park").map(::text), without.piece { it.insert(bob, venues, cafe, venue("pier", 5)) }.names()) },
            { assertEquals(listOf(text("pier")), nothingLeft.piece { it.insert(bob, venues, cafe, venue("pier", 5)) }.names(), "the whole list is gone") },
        )
    }

    /** The same tap on a price is refused, with an exception that an app can tell from a fault of its own. */
    @Test
    fun aWriteBelowAnElementThatIsGoneIsRefusedByName() {
        val cafe = venues / shortlist.elements(venues)[1]
        val without = shortlist.piece { it.remove(ann, cafe) }
        assertAll(
            { assertFailsWith<ElementGoneException> { without.set(bob, cafe / "price", JsonContent.Value(20)) } },
            { assertFailsWith<ElementGoneException> { without.set(bob, cafe, venue("café", 20)) } },
            { assertFailsWith<ElementGoneException> { without.insert(bob, cafe / "dishes", null, text("soup")) } },
            { assertNull(without[cafe]) },
            { assertEquals(start, without.remove(bob, cafe).delta, "removing it again changes nothing") },
            { assertEquals(start, without.remove(bob, cafe / "price").delta) },
        )
    }

    /** Ann makes an object where Bob has a list. The reader sees the object, and so no element, by whatever way they ask. */
    @Test
    fun aListUnderAnObjectIsNotSeen() {
        val byAnn = start.piece { it.set(ann, venues / "note", text("Later")) }
        val byBob = start.piece { it.insert(bob, venues, null, text("bar")) }
        val both = merged(byAnn, byBob)
        val bar = byBob.elements(venues).single()
        assertAll(
            { assertEquals(JsonContent.Object("note" to text("Later")), both["venues"]) },
            { assertEquals(emptyList(), both.elements(venues)) },
            { assertNull(both[venues / bar]) },
            { assertEquals(listOf(bar), both.piece { byAnn.remove(ann, venues) }.elements(venues), "it shows when the object goes") },
        )
    }

    // ---- Paths and ids ----

    @Test
    fun pathsAndIdsCanBeCompared() {
        val (bar, cafe) = shortlist.elements(venues)
        assertAll(
            { assertEquals(JsonPath("a") / "b" / bar, JsonPath("a") / "b" / bar) },
            { assertNotEquals(JsonPath("a") / bar, JsonPath("a") / cafe) },
            { assertNotEquals(JsonPath("a") / "b", JsonPath("a")) },
            { assertEquals(setOf(bar, cafe), shortlist.elements(venues).take(2).toSet()) },
            { assertTrue("venues/[Ann#" in (venues / bar / "price").toString(), "${venues / bar / "price"}") },
        )
    }

    // ---- What travels ----

    @Serializable
    private class Room(val name: String, val doc: JsonCrdt)

    /** It needs no name after it was read, as it once did. Whoever writes says so with each write. */
    @Test
    fun aDocumentIsReadBackAndWrittenAtOnce() {
        val bytes = Cbor.encodeToByteArray(JsonCrdt.serializer(), shortlist)
        val back = Cbor.decodeFromByteArray(JsonCrdt.serializer(), bytes)
        val room = Json.decodeFromString(Room.serializer(), Json.encodeToString(Room.serializer(), Room("Friday", shortlist)))
        assertAll(
            { assertEquals(shortlist, back) },
            { assertEquals(text("Dinner"), back.piece { it.set(bob, JsonPath("title"), text("Dinner")) }["title"]) },
            { assertEquals(shortlist, room.doc, "a document in a class of the app") },
        )
    }

    /** What a write sends does not grow with what stands beside it (#2469). */
    @Test
    fun aChangeIsAsSmallInALargeDocumentAsInASmallOne() {
        fun changes(size: Int): List<Int> {
            val doc = start.piece { it.set(ann, venues, JsonContent.List(List(size) { n -> venue("venue ${n % 10}", 10) })) }
                .piece { it.set(ann, JsonPath("notes"), JsonContent.Object((1..size).associate { n -> "n$n" to text("$n") })) }
            val first = doc.elements(venues).first()
            return listOf(
                doc.set(bob, venues / first / "price", JsonContent.Value(12)),
                doc.set(bob, JsonPath("notes") / "n1", text("new")),
                doc.insert(bob, venues, first, venue("pier", 5)),
                doc.remove(bob, venues / first),
            ).map { Cbor.encodeToByteArray(JsonCrdt.serializer(), it.delta).size }
        }
        val (small, large) = changes(10) to changes(2_000)
        assertAll(
            // A number that has grown takes a few bytes more.
            { assertTrue(small.zip(large).all { (few, many) -> many - few <= 20 }, "$small, and $large in a large one") },
            { assertTrue(large.all { it < 150 }, "$large") },
        )
    }

    /** Every change arrives twice and in any order. Whoever has them all has the same bytes. */
    @Test
    fun changesInAnyOrderAndTwiceGiveTheSameBytes() {
        val removed = shortlist.elements(venues)[1]
        val changes = listOf(
            shortlist,
            shortlist.remove(ann, venues / removed).delta,
            shortlist.set(bob, venues / removed / "price", JsonContent.Value(1)).delta,
            shortlist.insert(bob, venues, removed, text("pier")).delta,
            shortlist.set(ann, venues / "note", text("Later")).delta,
        )
        val seen = List(40) { seed ->
            val order = (changes + changes).shuffled(kotlin.random.Random(seed))
            Cbor.encodeToByteArray(JsonCrdt.serializer(), order.fold(start, JsonCrdt::piece)).toHexString()
        }
        assertEquals(1, seen.toSet().size)
    }
}
