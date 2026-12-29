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
        val doc = JsonCrdt.empty().piece { it.edit(ann) { set(JsonPath("title"), JsonContent.Value("Dinner")) } }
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
        { assertEquals(JsonContent.Value(JsonValue.Num(-1.0)), JsonContent.Value(-1)) },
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

    /** Two without an id would take each other's writes for their own, and both would be lost. */
    @Test
    fun aWriteWithoutAnIdIsRefused() {
        val nobody = ReplicaId("")
        assertAll(
            { assertFailsWith<IllegalArgumentException> { shortlist.set(nobody, venues, text("1")) } },
            { assertFailsWith<IllegalArgumentException> { shortlist.insert(nobody, venues, null, text("1")) } },
            { assertFailsWith<IllegalArgumentException> { shortlist.remove(nobody, venues) } },
        )
    }

    /** On native, two of the many NaNs are not equal as plain `Double`s in a data class. */
    @Test
    fun numbersCompareTheSameOnEveryTarget() {
        val nans = listOf(Double.NaN, Double.fromBits(0x7ff8000000000001L), Double.fromBits(0x7ff8000000000000L or Long.MIN_VALUE))
        assertAll(
            { assertEquals(1, nans.map { JsonContent.Value(it) }.toSet().size) },
            { assertEquals(2, setOf(JsonValue.Num(0.0), JsonValue.Num(-0.0)).size) },
            { assertEquals(JsonContent.Value(Int.MIN_VALUE), JsonContent.Value(-2147483648.0)) },
        )
    }

    // ---- Two people at once ----

    @Test
    fun nestedObjectMerge() {
        val name = JsonPath("profile") / "name"
        val city = JsonPath("profile") / "city"
        val byAnn = JsonCrdt.empty().piece { it.edit(ann) { set(name, JsonContent.Value("Ann")) } }
        val byBob = JsonCrdt.empty().piece { it.edit(bob) { set(city, JsonContent.Value("Paris")) } }
        val both = JsonContent.Object("name" to JsonContent.Value("Ann"), "city" to JsonContent.Value("Paris"))
        assertEquals(both, byAnn.piece(byBob)["profile"])
    }

    @Test
    fun addWinsOverConcurrentRemove() {
        val title = JsonPath("title")
        val both = JsonCrdt.empty().piece { it.edit(ann) { set(title, JsonContent.Value("Dinner")) } }
        val byAnn = both.piece { it.edit(ann) { remove(title) } }
        val byBob = both.piece { it.edit(bob) { set(title, JsonContent.Value("Lunch")) } }
        assertEquals(JsonContent.Value("Lunch"), byAnn.piece(byBob)["title"])
    }

    @Test
    fun concurrentScalarWritesProduceMultiValue() {
        val title = JsonPath("title")
        val byAnn = JsonCrdt.empty().piece { it.edit(ann) { set(title, JsonContent.Value("Dinner")) } }
        val byBob = JsonCrdt.empty().piece { it.edit(bob) { set(title, JsonContent.Value("Lunch")) } }
        val both = byAnn.piece(byBob)
        val settled = both.piece { it.edit(ann) { set(title, JsonContent.Value("Dinner")) } }
        assertAll(
            { assertEquals(setOf<JsonValue>(JsonValue.Str("Dinner"), JsonValue.Str("Lunch")), (both["title"] as JsonContent.Value).candidates) },
            { assertEquals(JsonContent.Value("Dinner"), settled["title"]) },
        )
    }

    /** Bob and Ann each write twice at one place. The old document hid Ann's writes behind Bob's, as it gave them names that Bob had seen. */
    @Test
    fun everyWriteIsSeenWhateverItsAuthorWroteBefore() {
        val title = JsonPath("title")
        val both = start.piece { it.set(ann, title, text("a")) }
        val conflict = merged(both.piece { it.set(ann, title, text("b")) }, both.piece { it.set(bob, title, text("p")) })
        val again = conflict.piece { it.set(ann, title, text("c")) }
        assertAll(
            { assertEquals(values("b", "p"), conflict["title"]) },
            { assertEquals(text("c"), again["title"]) },
            { assertEquals(text("d"), again.piece { it.set(ann, title, text("d")) }["title"]) },
        )
    }

    /** Whoever wrote one side of a conflict can settle it, for all. */
    @Test
    fun oneMoreWriteByEitherSettlesAConflict() {
        val title = JsonPath("title")
        val conflict = merged(start.piece { it.set(ann, title, text("Draft")) }, start.piece { it.set(bob, title, text("Final")) })
        assertEquals(List(2) { text("Settled") }, listOf(ann, bob).map { who -> conflict.piece(conflict.set(who, title, text("Settled")))["title"] })
    }

    @Test
    fun aWriteAfterARemoveIsSeenBesideAnother() {
        val title = JsonPath("title")
        val both = start.piece { it.set(ann, title, text("a")) }
        val again = both.piece { it.remove(ann, title) }.piece { it.set(ann, title, text("b")) }
        val conflict = merged(again, both.piece { it.set(bob, title, text("p")) })
        assertAll(
            { assertEquals(text("b"), again["title"]) },
            { assertEquals(values("b", "p"), conflict["title"]) },
            { assertEquals(text("c"), conflict.piece { it.set(ann, title, text("c")) }["title"]) },
        )
    }

    /** Two phones with the same document show the same, also an app that shows only the first of something. */
    @Test
    fun equalDocumentsAreReadInOneOrder() {
        val places = JsonPath("places")
        val byAnn = start.piece { it.set(ann, places / "b", text("1")) }.piece { it.set(ann, JsonPath("title"), text("Paris")) }.piece { it.set(ann, JsonPath("z"), text("1")) }
        val byBob = start.piece { it.set(bob, places / "a", text("2")) }.piece { it.set(bob, JsonPath("title"), text("Rome")) }.piece { it.set(bob, JsonPath("c"), text("1")) }
        val docs = listOf(byAnn.piece(byBob), byBob.piece(byAnn))
        fun JsonContent?.fields() = (this as JsonContent.Object).fields.keys.toList()
        assertAll(
            { assertEquals(1, docs.toSet().size) },
            { assertEquals(1, docs.map { it.hashCode() }.toSet().size) },
            { assertEquals(List(2) { listOf("Paris", "Rome").map { JsonValue.Str(it) } }, docs.map { (it["title"] as JsonContent.Value).candidates.toList() }) },
            { assertEquals(List(2) { listOf("a", "b") }, docs.map { it["places"].fields() }) },
            { assertEquals(List(2) { listOf("c", "places", "title", "z") }, docs.map { it.keys.toList() }) },
            { assertEquals(docs.map { it.keys.toList() }, docs.map { it.content.fields() }) },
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

    /**
     * Bob has the list on his screen. Ann's object arrives in its place, and then he taps the price of the bar. Nobody sees the bar
     * any more, so his write must not take away what everybody does see.
     */
    @Test
    fun aWriteThroughAnElementUnderAnObjectIsRefused() {
        val byBob = start.piece { it.insert(bob, venues, null, venue("bar", 40)) }
        val bar = venues / byBob.elements(venues).single()
        val both = merged(byBob, start.piece { it.set(ann, venues / "note", text("Later")) })
        assertAll(
            { assertFailsWith<ElementGoneException> { both.set(bob, bar / "price", JsonContent.Value(3)) } },
            { assertFailsWith<ElementGoneException> { both.set(bob, bar, text("pub")) } },
            { assertFailsWith<ElementGoneException> { both.insert(bob, bar / "dishes", null, text("soup")) } },
            { assertEquals(start, both.remove(bob, bar).delta) },
            { assertEquals(start, both.remove(bob, bar / "price").delta) },
        )
    }

    /** The same tap one step shorter: Bob adds something after the bar. Only if he names no element does he mean the place itself. */
    @Test
    fun anInsertAfterAnElementTakesNothingElseAway() {
        val byBob = start.piece { it.insert(bob, venues, null, text("bar")) }
        val bar = byBob.elements(venues).single()
        val anObject = byBob.piece { it.set(ann, venues / "note", text("Later")) }
        val aValue = byBob.piece { it.set(ann, venues, text("none")) }
        val hidden = merged(byBob, start.piece { it.set(ann, venues / "note", text("Later")) })
        assertAll(
            *listOf(anObject, aValue, hidden).flatMap { doc ->
                listOf(
                    { assertFailsWith<ElementGoneException> { doc.insert(bob, venues, bar, text("pier")) }; Unit },
                    { assertTrue(text("pier") in (doc.piece { it.insert(bob, venues, null, text("pier")) }["venues"] as JsonContent.List).elements) },
                )
            }.toTypedArray(),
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

    /**
     * An app that writes under a new id at each start leaves that id in the document, once, and nothing else. The document
     * before this one kept a list of all earlier writers for each of them, 405 kB after 100 starts (#4106).
     */
    @Test
    fun aNewIdAtEachStartCostsItsNameOnce() {
        val idBytes = 71
        fun id(start: Int) = ReplicaId("$start".padStart(idBytes, '-'))
        fun afterStarts(starts: Int, keys: Int) = (1..starts).fold(JsonCrdt.empty()) { doc, i ->
            doc.piece { it.edit(id(i)) { set(JsonPath("k${i % keys}"), text("v$i")) } }
        }
        fun size(doc: JsonCrdt) = Cbor.encodeToByteArray(JsonCrdt.serializer(), doc).size
        assertAll(
            *listOf(1 to 100, 1 to 400, 20 to 1_000).map { (keys, starts) ->
                {
                    val doc = afterStarts(starts, keys)
                    assertEquals(keys, doc.keys.sumOf { (doc[it] as JsonContent.Value).candidates.size }, "one value for each key")
                    val most = 50 + 20 * keys + (idBytes + 5) * starts
                    assertTrue(size(doc) <= most, "$starts starts on $keys keys take ${size(doc)} bytes, and at most $most are right")
                }
            }.toTypedArray(),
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
