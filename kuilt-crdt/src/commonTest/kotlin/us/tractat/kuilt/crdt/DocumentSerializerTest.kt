@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.crdt.recreate.Alphabets
import us.tractat.kuilt.crdt.recreate.HistorySearch
import us.tractat.kuilt.crdt.recreate.RandomHistories
import us.tractat.kuilt.crdt.recreate.WrittenDocument
import us.tractat.kuilt.crdt.recreate.clean
import us.tractat.kuilt.crdt.recreate.cleanAndLong
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a [Document] is written as, and what is refused when somebody sends it (#3126). */
class DocumentSerializerTest {
    private val ann = ReplicaId("Ann")
    private val bob = ReplicaId("Bob")
    private val start: Document = CausalMap.empty()

    private fun path(vararg keys: String): List<PathStep> = keys.map(PathStep::Key)
    private fun value(value: JsonValue): JsonContent = JsonContent.Value(value)
    private fun text(value: String): JsonContent = value(JsonValue.Str(value))
    private fun written(document: Document): ByteArray = Cbor.encodeToByteArray(DocumentSerializer, document)
    private fun read(bytes: ByteArray): Document = Cbor.decodeFromByteArray(DocumentSerializer, bytes)

    /** The four fields as they are, to write what no document would. */
    @Serializable
    private class Raw(val f: Int, val by: List<String>, val n: LongArray, val s: List<String>)

    private fun raw(vararg numbers: Long, by: List<String> = listOf("Ann"), texts: List<String> = listOf("p")): ByteArray =
        Cbor.encodeToByteArray(Raw.serializer(), Raw(f = 1, by, numbers, texts))

    private fun refusal(bytes: ByteArray): String = assertFailsWith<IllegalArgumentException> { read(bytes) }.message.orEmpty()

    // ---- The bytes ----

    /** Every kind of value, an object, a list with changed and removed elements, two authors, and a conflict. */
    private fun dinner(): Document {
        val scalars = listOf(
            JsonValue.Null, JsonValue.Bool(true), JsonValue.Bool(false), JsonValue.Num(3.0), JsonValue.Num(-2.5), JsonValue.Str("Café"),
        )
        val byAnn = start.piece { it.set(ann, path("poll"), JsonContent.Object(mapOf("open" to value(JsonValue.Bool(true)), "votes" to JsonContent.Object()))) }
            .piece { it.set(ann, path("venues"), JsonContent.List(scalars.map(::value))) }
        val third = PathStep.Element(checkNotNull(byAnn["venues"]).order()[2])
        val byBob = byAnn.piece { it.insert(bob, path("venues"), third.position, text("Café")) }
            .piece { it.insert(bob, path("venues"), null, JsonContent.List()) }
            .piece { it.set(bob, path("poll", "votes", "Bob"), text("Park")) }
        return byAnn.piece { it.remove(ann, path("venues") + third) }.piece { it.set(ann, path("poll", "votes", "Bob"), text("Café")) }.piece(byBob)
    }

    /**
     * A whole document, a change to one, and a remove, on every target. These bytes last: a build that writes others, or cannot
     * read these, cannot share a document with one that is out. The page says what may be added, and how.
     */
    @Test
    fun aDocumentIsItsCommittedBytes() {
        val whole = dinner()
        val change = whole.set(bob, path("poll", "open"), value(JsonValue.Bool(false))).delta
        val removal = whole.remove(bob, path("venues")).delta
        assertAll(
            { assertBothWays(EMPTY, start) },
            { assertBothWays(WHOLE, whole) },
            { assertBothWays(CHANGE, change) },
            { assertBothWays(REMOVAL, removal) },
        )
    }

    /** Which numbers are written as whole ones, and which by their bits. The border is where a `Double` stops holding every whole number. */
    @Test
    fun numbersAreTheirCommittedBytes() {
        val numbers = listOf(9007199254740992.0, 9007199254740994.0, -9007199254740992.0, -9007199254740994.0, 0.0, -0.0, Double.NaN, 1e300)
        assertBothWays(NUMBERS, start.set(ann, path("p"), JsonContent.List(numbers.map { value(JsonValue.Num(it)) })).delta)
    }

    /** Where a run is cut: a step of 1 and a step of 3, each longer than a run may be, a pair, and one alone. */
    @Test
    fun runsAreTheirCommittedBytes() {
        val seqs = (1L..3L) + (5L..24L) + (30L..60L step 3) + listOf(70L, 75L, 100L)
        assertBothWays(RUNS, CausalMap.decoded(Causal(DotMap(), DotContext.witnessing(seqs.map { Dot(ann, it) }))))
    }

    /** The same dots in runs of 3 and 5, which no build writes. They are read, and written again in the one form. */
    @Test
    fun runsThatAreCutInAnotherWayAreReadAndWrittenInTheOneForm() {
        val eight = CausalMap.decoded(Causal(DotMap<String, DocumentNode>(), DotContext.witnessing((2L..9L).map { Dot(ann, it) })))
        val cut = raw(0, 2, 0, 2, 0, 0, 4, 0, 0, texts = emptyList())
        assertAll({ assertEquals(eight, read(cut)) }, { assertEquals(written(eight).toHexString(), written(read(cut)).toHexString()) })
    }

    // ---- A kind of value from a later version ----

    /** Kind 6, with two numbers and two texts. One of them is the key too, and the other is new. */
    private fun fromALaterVersion() = raw(1, 0, 1, 0, 1, 0, 1, 6, 2, 2, Long.MIN_VALUE, 7, 1, 0, texts = listOf("p", "x"))

    @Test
    fun aValueOfALaterKindIsItsCommittedBytes() {
        val document = read(fromALaterVersion())
        assertAll(
            { assertBothWays(NEWER, document) },
            { assertEquals(JsonContent.Value(JsonValue.Newer(6, listOf(Long.MIN_VALUE, 7), listOf("p", "x"))), document.read(path("p"))) },
        )
    }

    /** An old build in a room with newer ones keeps it, merges it, copies it and replaces it, as any other value. */
    @Test
    fun aValueOfALaterKindIsKeptMergedCopiedAndReplaced() {
        val theirs = read(fromALaterVersion())
        val later = checkNotNull(theirs.read(path("p")))
        val beside = start.set(bob, path("p"), text("mine")).delta
        val both = theirs.piece(beside)
        val copied = both.piece { it.set(bob, path("q"), checkNotNull(it.read(path("p")))) }
        val replaced = both.piece { it.set(bob, path("p"), text("ours")) }
        val removed = theirs.piece { it.remove(bob, path("p")) }
        assertAll(
            { assertEquals(both, beside.piece(theirs)) },
            { assertEquals((later as JsonContent.Value).candidates + JsonValue.Str("mine"), (both.read(path("p")) as JsonContent.Value).candidates) },
            { assertEquals(both.read(path("p")), read(written(copied)).read(path("q"))) },
            { listOf(both, copied, replaced, removed).forEach { assertEquals(it, read(written(it))) } },
            { assertEquals(text("ours"), replaced.read(path("p"))) },
            { assertEquals(null, removed.read(path("p"))) },
        )
    }

    private fun assertBothWays(hex: String, document: Document) = assertAll(
        { assertEquals(hex, written(document).toHexString()) },
        { assertEquals(document, read(hex.hexToByteArray())) },
        { assertEquals(hex, written(read(hex.hexToByteArray())).toHexString(), "written again") },
    )

    /** A remove names all that it takes away, as runs. A run is short, so a long list takes several. */
    @Test
    fun removingALongListIsASmallMessage() {
        val long = start.piece { it.set(ann, path("p"), JsonContent.List(List(100) { value(JsonValue.Num(it.toDouble())) })) }
            .piece { it.set(bob, path("p") + PathStep.Element(checkNotNull(it["p"]).order()[50]), text("x")) }
        val removal = long.remove(bob, path("p")).delta
        assertAll(
            { assertEquals(removal, read(written(removal))) },
            { assertTrue(written(removal).size < 100, "${written(removal).size} bytes") },
        )
    }

    @Test
    fun everyNumberComesBackAsItWas() {
        val numbers = listOf(
            0.0, -0.0, 1.0, -1.0, 0.1, 9007199254740992.0, -9007199254740992.0, 9007199254740994.0, 1e300,
            Double.MIN_VALUE, Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN,
        )
        val document = start.piece { it.set(ann, path("p"), JsonContent.List(numbers.map { value(JsonValue.Num(it)) })) }
        assertAll(
            { assertEquals(document, read(written(document))) },
            { assertEquals(document.read(path("p")), read(written(document)).read(path("p"))) },
        )
    }

    /** There are many NaNs. On native they are not equal to each other, so a document would not be equal to its own copy. */
    @Test
    fun everyNaNIsTheUsualOne() {
        val other = Double.fromBits(Double.NaN.toRawBits() or 1)
        val document = start.set(ann, path("p"), value(JsonValue.Num(other))).delta
        assertAll(
            { assertEquals(start.set(ann, path("p"), value(JsonValue.Num(Double.NaN))).delta, document) },
            { assertEquals(document, read(written(document))) },
        )
    }

    /** Another format than CBOR has the same four fields. */
    @Test
    fun aDocumentCanBeWrittenAsJson() {
        val text = Json.encodeToString(DocumentSerializer, dinner())
        assertEquals(dinner(), Json.decodeFromString(DocumentSerializer, text))
    }

    // ---- Histories, over the bytes ----

    /** Few, as Kotlin/Native is slow at it. `RecreatedKeyDeepSearchTest` has more, on the JVM alone. */
    @Test
    fun historiesKeepThePlainRuleOverTheBytes() {
        val written = WrittenDocument()
        clean("kinds", HistorySearch(written, Alphabets.kinds, people = 2, length = 3, gaps = true).run())
        cleanAndLong("random", RandomHistories(written, people = 3, actions = 14, gaps = true).run(1..5), runs = 5, actions = 14)
        assertTrue(written.passed > 200, "only ${written.passed} documents passed")
    }

    // ---- The limits ----

    private fun nested(levels: Int, shape: (JsonContent) -> JsonContent): JsonContent =
        (1..levels).fold(value(JsonValue.Null)) { inner, _ -> shape(inner) }

    /** A place [depth] deep, in objects. The dots are 1, 2, 3 on the way down. */
    private fun rawPlace(depth: Int): ByteArray {
        val objects = (1 until depth).flatMap { listOf(if (it == 1) 0L else 1L, 3, 0, 1, 1) }
        return raw(depth.toLong(), 0, 1, *objects.toLongArray(), if (depth == 1) 0 else 1, 1, 0, 1, 0)
    }

    @Test
    fun aHundredLevelsAreWrittenAndReadAndOneMoreIsRefused() {
        val shapes = listOf<(JsonContent) -> JsonContent>({ JsonContent.Object(mapOf("k" to it)) }, { JsonContent.List(listOf(it)) })
        for (shape in shapes) {
            val most = start.piece { it.set(ann, path("p"), nested(MAX_DEPTH - 1, shape)) }
            assertAll(
                { assertEquals(most, read(written(most))) },
                { assertFailsWith<IllegalArgumentException> { start.set(ann, path("p"), nested(MAX_DEPTH, shape)) } },
                { assertFailsWith<IllegalArgumentException> { start.set(ann, path("p", "q"), nested(MAX_DEPTH - 1, shape)) } },
                { assertFailsWith<IllegalArgumentException> { start.insert(ann, path("p"), null, nested(MAX_DEPTH - 1, shape)) } },
                { start.insert(ann, path("p"), null, nested(MAX_DEPTH - 2, shape)) },
            )
        }
        val long = path(*Array(MAX_DEPTH) { "k" })
        assertAll(
            { assertEquals(text("x"), read(written(start.set(ann, long, text("x")).delta)).read(long)) },
            { assertFailsWith<IllegalArgumentException> { start.set(ann, long + PathStep.Key("k"), text("x")) } },
            { assertFailsWith<IllegalArgumentException> { start.remove(ann, long + PathStep.Key("k")) } },
            { read(rawPlace(MAX_DEPTH)) },
            { assertTrue("101 deep" in refusal(rawPlace(MAX_DEPTH + 1)), refusal(rawPlace(MAX_DEPTH + 1))) },
        )
    }

    /** One element in the list `p`, whose position has [hops] hops. */
    private fun rawPosition(hops: Int): ByteArray {
        val way = (1..hops).flatMap { listOf(0L, if (it == 1) 1L else 0L, 1L) }
        return raw(hops + 1L, 0, 1, 0, 9, 0, 1, 1, 0, hops.toLong(), 1, *way.toLongArray(), 1, 0, 0, 0)
    }

    /** Two elements, of which the second is as far down as [hops] says, on the way right from the first. */
    private fun twoElements(hops: Int): Document {
        val way = (1..hops).map { Hop(left = false, ann, run = 1, seq = it.toLong()) }
        fun element(at: List<Hop>) = Position(at, age = 1) to DocumentNode(values = DotFun(mapOf(Dot(ann, at.last().seq) to JsonValue.Null)))
        val list = DocumentNode(elements = DotMap(mapOf(element(way.dropLast(1)), element(way))))
        return CausalMap.decoded(Causal(DotMap(mapOf("p" to list)), DotContext.fromParts(mapOf(ann to hops.toLong()), emptySet())))
    }

    @Test
    fun aPositionOf512HopsIsWrittenAndReadAndOneMoreIsRefused() {
        fun Document.between(): Document = piece { insert(bob, path("p"), checkNotNull(this["p"]).order().first(), text("new")) }
        val most = twoElements(MAX_HOPS - 1).between()
        val full = twoElements(MAX_HOPS)
        val refused = assertFailsWith<ListSpotFullException> { full.between() }
        assertAll(
            { assertEquals(MAX_HOPS, checkNotNull(most["p"]).order().maxOf { it.hops.size }) },
            { assertEquals(most, read(written(most))) },
            { assertEquals(full, read(written(full))) },
            { assertTrue("512" in refused.message.orEmpty() && "Let one device set the whole list again" in refused.message.orEmpty(), refused.message) },
            { read(rawPosition(MAX_HOPS)) },
            { assertTrue("513 hops" in refusal(rawPosition(MAX_HOPS + 1)), refusal(rawPosition(MAX_HOPS + 1))) },
        )
    }

    /** Else a small message could fill the memory of whoever reads it, and sorting such a list would take long. */
    @Test
    fun elementsReadTogetherShareTheirHopsInMemory() {
        val (above, below) = checkNotNull(read(written(twoElements(3)))["p"]).order()
        // Two elements at one place, which differ only in their age.
        val (young, old) = checkNotNull(read(raw(3, 0, 1, 0, 9, 0, 1, 2, 0, 1, 1, 0, 1, 1, 1, 0, 0, 0, 1, 0, 1, 1, 0, 1, 0))["p"]).order()
        assertAll({ assertSame(above.way, below.way.before) }, { assertSame(young.way, old.way) }, { assertEquals(young.age + 1, old.age) })
    }

    /** What the exception says is true: a list that is set again has room. */
    @Test
    fun aListThatIsSetAgainHasRoom() {
        val again = twoElements(MAX_HOPS).let { full -> full.piece { it.set(bob, path("p"), checkNotNull(full.read(path("p")))) } }
        assertEquals(1, checkNotNull(again["p"]).order().maxOf { it.hops.size })
    }

    /** Ann's document is as deep as can be, and Bob's has the longest position at its lowest place. */
    @Test
    fun mergingTwoDocumentsAtTheLimitsGivesOneThatCanBeSent() {
        val way = path("p", *Array(MAX_DEPTH - 2) { "k" })
        val byAnn = start.piece { it.set(ann, way, JsonContent.List(listOf(text("a")))) }.piece { it.set(ann, way.dropLast(1) + PathStep.Key("z"), JsonContent.Object(mapOf("y" to text("a")))) }
        val lists = twoElements(MAX_HOPS)
        val deep = way.drop(1).foldRight(checkNotNull(lists["p"])) { _, inner -> DocumentNode(fields = DotMap(mapOf("k" to inner))) }
        val carol = ReplicaId("Carol")
        val byBob = CausalMap.decoded(Causal(DotMap(mapOf("p" to deep.byAnother(carol))), DotContext.fromParts(mapOf(carol to MAX_HOPS.toLong()), emptySet())))
        val both = read(written(byAnn)).piece(read(written(byBob)))
        assertAll(
            { assertEquals(both, byBob.piece(byAnn)) },
            { assertEquals(both, read(written(both))) },
            { assertEquals(3, (both.read(way) as JsonContent.List).elements.size) },
        )
    }

    /** This place as if [author] had written it. */
    private fun DocumentNode.byAnother(author: ReplicaId): DocumentNode = DocumentNode(
        values = DotFun(values.values.mapKeys { Dot(author, it.key.seq) }),
        fields = DotMap(fields.entries.mapValues { it.value.byAnother(author) }),
        elements = DotMap(elements.entries.entries.associate { (at, node) -> Position(at.hops.map { it.copy(author = author) }, at.age) to node.byAnother(author) }),
    )

    // ---- Other formats ----

    /** What the last build before this wrote: an empty document, and one with a text and a list in an object. */
    @Test
    fun anOldJsonCrdtIsRefusedByName() {
        val lenient = Cbor { ignoreUnknownKeys = true }
        assertAll(
            *listOf(OLD_EMPTY, OLD).map(String::hexToByteArray).flatMap { bytes ->
                listOf(
                    { assertTrue("JsonCrdt in the format before" in refusal(bytes), refusal(bytes)) },
                    { assertTrue("JsonCrdt in the format before" in assertFailsWith<IllegalArgumentException> { lenient.decodeFromByteArray(DocumentSerializer, bytes) }.message.orEmpty()) },
                )
            }.toTypedArray(),
        )
    }

    /** Its other fields may have another shape, so it is refused before they are read. */
    @Test
    fun aNewerFormatIsRefusedByName() {
        @Serializable class Newer(val f: Int, val by: Int)
        val bytes = Cbor.encodeToByteArray(Newer.serializer(), Newer(f = 2, by = 7))
        assertTrue("format 2, from a newer kuilt" in refusal(bytes), refusal(bytes))
    }

    @Test
    fun thereIsNoFormatBeforeTheFirst() {
        val bytes = Cbor.encodeToByteArray(Raw.serializer(), Raw(f = 0, listOf("Ann"), longArrayOf(1, 0, 1, 0, 1, 0, 1, 0), listOf("p")))
        assertTrue("format 0, which never existed" in refusal(bytes), refusal(bytes))
    }

    @Test
    fun aDocumentStartsWithItsFormat() {
        @Serializable class NoFormat(val by: List<String>)
        assertTrue("does not start with a format" in refusal(Cbor.encodeToByteArray(NoFormat.serializer(), NoFormat(listOf("Ann")))))
    }

    @Test
    fun halfACharacterIsRefused() {
        val half = "a\uD83D"
        assertAll(
            { assertFailsWith<IllegalArgumentException> { start.set(ann, path("p"), text(half)) } },
            { assertFailsWith<IllegalArgumentException> { start.set(ann, path(half), text("x")) } },
            { assertFailsWith<IllegalArgumentException> { start.set(ann, path("p"), JsonContent.Object(mapOf("\uDE00b" to text("x")))) } },
            { assertFailsWith<IllegalArgumentException> { start.insert(ann, path("p"), null, text(half)) } },
            // CBOR cannot carry it, but JSON can.
            { assertFailsWith<IllegalArgumentException> { Json.decodeFromString(DocumentSerializer, "{\"f\":1,\"by\":[\"Ann\"],\"n\":[1,0,1,0,1,0,1,0],\"s\":[\"\\uD83D\"]}") } },
            { start.set(ann, path("\uD83D\uDE00"), text("\uD83D\uDE00")).delta.let { assertEquals(it, read(written(it))) } },
        )
    }

    /** Half a character in a name would come back as another name, and two such names as one. An empty name is no name, and a long one makes a message slow to read. */
    @Test
    fun aNameThatIsEmptyOrNoTextOrTooLongIsRefusedInWritingAndInReading() {
        fun refusedToWrite(name: String) {
            val who = ReplicaId(name)
            val list = start.piece { it.set(ann, path("p"), JsonContent.List(listOf(text("a")))) }
            assertFailsWith<IllegalArgumentException> { list.set(who, path("p"), text("x")) }
            assertFailsWith<IllegalArgumentException> { list.insert(who, path("p"), null, text("x")) }
            assertFailsWith<IllegalArgumentException> { list.remove(who, path("p")) }
        }
        fun json(name: String) = "{\"f\":1,\"by\":[\"$name\"],\"n\":[1,0,1,0,1,0,1,0],\"s\":[\"p\"]}"
        fun refusedToRead(name: String) = assertFailsWith<IllegalArgumentException> { Json.decodeFromString(DocumentSerializer, json(name)) }
        val most = "é".repeat(MAX_AUTHOR_BYTES / 2)
        assertAll(
            { listOf("", "a\uD83D", "\uDE00", most + "x", "x".repeat(MAX_AUTHOR_BYTES + 1), "é".repeat(MAX_AUTHOR_BYTES)).forEach(::refusedToWrite) },
            { listOf("", "a\\uD83D", "\\uDE00", most + "x", "x".repeat(MAX_AUTHOR_BYTES + 1), "é".repeat(MAX_AUTHOR_BYTES)).forEach(::refusedToRead) },
            { start.set(ReplicaId(most), path("p"), text("x")).delta.let { assertEquals(it, read(written(it))) } },
            { start.set(ReplicaId("\uD83D\uDE00"), path("p"), text("x")).delta.let { assertEquals(it, read(written(it))) } },
        )
    }

    // ---- What no document can hold ----

    /** One value under the key `p`: the smallest document. The others below are this one with one thing wrong. */
    @Test
    fun theSmallestDocumentIsRead() =
        assertEquals(start.set(ann, path("p"), value(JsonValue.Null)).delta, read(raw(1, 0, 1, 0, 1, 0, 1, 0)))

    @Test
    fun whatNoDocumentCanHoldIsRefused() {
        val max = Long.MAX_VALUE
        val wrong = mapOf(
            "holds only dots of its history" to raw(1, 0, 1, 0, 1, 0, 2, 0),
            "each dot once" to raw(1, 0, 2, 0, 1, 0, 1, 0, 0, 1, 0, 0, 0, texts = listOf("p", "q")),
            "keys of an object are not in order" to raw(2, 0, 2, 0, 1, 0, 1, 0, 0, 1, 0, 1, 0, texts = listOf("q", "p")),
            "keys of an object are not in order " to raw(2, 0, 2, 0, 1, 0, 1, 0, 1, 1, 0, 1, 0),
            "dots of a place are not in order" to raw(2, 0, 1, 0, 2, 2, 0, 2, 0, 0, -1, 0),
            "elements of a list are not in order" to raw(3, 0, 1, 0, 9, 0, 1, 2, 0, 1, 1, 0, 1, 2, 1, 0, 0, 0, 0, 1, 0, 0, 0, -1, 1, 0, 0, 0),
            "shares more hops than it says" to raw(3, 0, 1, 0, 9, 0, 1, 2, 0, 1, 1, 0, 1, 1, 1, 0, 0, 0, 0, 1, 1, 0, 0, 0, 1, 0, 1, 0),
            "shares 1 hops with one of 0" to raw(3, 0, 1, 0, 9, 0, 1, 1, 1, 1, 1, 0, 1, 1, 1, 0, 0, 0),
            "needs at least one hop" to raw(3, 0, 1, 0, 9, 0, 1, 1, 0, 0, 1, 1, 0, 1, 0),
            "an empty place" to raw(1, 0, 1, 0, 0),
            "unknown kind 27" to raw(1, 0, 1, 0, 27),
            "an object that nobody wrote" to raw(1, 0, 1, 0, 6, 0, 0),
            "a list that nobody wrote" to raw(1, 0, 1, 0, 18, 0, 0),
            "a count of values, and there are none" to raw(1, 0, 1, 0, 2, 0),
            "single dot is written without a count" to raw(1, 0, 1, 0, 6, 1, 0, 1, 0),
            "9 announced, and only 1 numbers follow" to raw(1, 0, 1, 0, 1, 0, 1, 6, 9, 0),
            "$max announced, and only 2 numbers follow" to raw(1, 0, 1, 0, 1, 0, 1, max, 0, max, 0, 0),
            "no text 1" to raw(1, 0, 1, 0, 1, 0, 1, 6, 0, 1, 0),
            "written as the whole" to raw(1, 0, 1, 0, 1, 0, 1, 4, max),
            "written as the bits" to raw(1, 0, 1, 0, 1, 0, 1, 5, 1.0.toBits()),
            "written as the bits " to raw(1, 0, 1, 0, 1, 0, 1, 5, Double.NaN.toRawBits() or 1),
            "no text 0" to raw(1, 0, 1, 0, 1, 0, 1, 0, texts = emptyList()),
            "no text 4" to raw(1, 0, 1, 5, 1, 0, 1, 0),
            "names each text once" to raw(1, 0, 1, 0, 1, 0, 1, 0, texts = listOf("p", "p")),
            "1 texts that it does not use" to raw(1, 0, 1, 0, 1, 0, 1, 0, texts = listOf("p", "q")),
            "1 numbers too many" to raw(1, 0, 1, 0, 1, 0, 1, 0, 0),
            "cut short" to raw(1, 0, 1, 0, 1, 0, 1),
            "no author 1" to raw(1, 0, 1, 0, 1, 1, 1, 0),
            "Bob, who has no part" to raw(1, 0, 0, 0, 1, 0, 1, 0, 1, 0, by = listOf("Ann", "Bob")),
            "authors are not in order" to raw(1, 0, 1, 0, 1, 0, 1, 0, 1, 0, by = listOf("Bob", "Ann")),
            "a negative number" to raw(-1, 0, 1, 0, 1, 0, 1, 0),
            "9 announced, and only 5 numbers follow" to raw(1, 0, 1, 0, 6, 9, 0, 1, 0, 0, 0),
            "a position has 600 hops" to raw(3, 0, 1, 0, 9, 0, 1, 1, 0, 600, 1, 0, 1, 1),
            "$max announced" to raw(1, 0, max, 0, 1, 0, 1, 0),
            "$max announced " to raw(1, max, 1, 0, 1, 0, 1, 0),
            "a run of 9 dots, where 8" to raw(0, 1, 0, 8, 0, 0, texts = emptyList()),
            "past the highest one" to raw(max, 1, 0, 0, 0, texts = emptyList()),
            "past the highest one " to raw(0, 1, 0, 7, max - 1, 0, texts = emptyList()),
        )
        assertAll(
            *wrong.map { (why, bytes) ->
                {
                    val said = refusal(bytes)
                    assertTrue(why.trim() in said, "expected '$why', and it said '$said'")
                }
            }.toTypedArray(),
        )
    }

    /**
     * Numbers changed at random. Whatever is still read is a document by the checks of [CausalMap] too, has none of what is
     * forbidden, and can be written and read again.
     */
    @Test
    fun aDamagedDocumentIsRefusedOrIsStillADocument() {
        val whole = PackedDocumentWriter(dinner()).packed
        val random = Random(1)
        var refused = 0
        var stillRead = 0
        repeat(4000) {
            val numbers = whole.numbers.copyOf()
            repeat(random.nextInt(1, 3)) {
                val at = random.nextInt(numbers.size)
                numbers[at] = if (random.nextInt(10) == 0) random.nextLong() else numbers[at] + random.nextInt(-2, 3)
            }
            val document = try {
                PackedDocumentReader(PackedDocument(whole.authors, numbers, whole.texts)).document
            } catch (_: IllegalArgumentException) {
                refused++
                return@repeat
            }
            stillRead++
            CausalMap.decoded(document.causal)
            assertEquals(document, read(written(document)))
        }
        assertAll({ assertTrue(refused > 1000, "refused $refused") }, { assertTrue(stillRead > 100, "read $stillRead") })
    }

    private companion object {
        // not wire vectors: a JsonCrdt from before the floor, which is refused by name
        const val OLD_EMPTY = "bf6663617573616cbf6573746f7265bfff67636f6e74657874bf627676bfff65636c6f75649fffffffff"
        const val OLD =
            "bf6663617573616cbf6573746f7265bf646e616d65bfbf677265706c69636163616e6e6373657102ffbf617402616cbf6663" +
                "617573616cbf6573746f7265bfbf677265706c69636163616e6e6373657101ff9f63737472bf6576616c75656644696e6e65" +
                "72ffffff67636f6e74657874bf627676bf63616e6e01ff65636c6f75649fffffffffffff64706f6c6cbfbf677265706c6963" +
                "6163616e6e6373657101ffbf617400616fbf6663617573616cbf6573746f7265bf65766f746573bfbf677265706c69636163" +
                "616e6e6373657101ffbf6174016161bf636f70739fbf617400626964bf676c616d706f727401697265706c69636149646361" +
                "6e6e6373657101ff6176bf617402616cbf6663617573616cbf6573746f7265bfbf677265706c69636163616e6e6373657101" +
                "ff9f63737472bf6576616c7565645061726bffffff67636f6e74657874bf627676bf63616e6e01ff65636c6f75649fffffff" +
                "ffff6161bf676c616d706f72743b7fffffffffffffff697265706c6963614964606373657100ffffff6e636f6d7061637465" +
                "6442656c6f77bfffffffffff67636f6e74657874bf627676bf63616e6e01ff65636c6f75649fffffffffffffff67636f6e74" +
                "657874bf627676bf63616e6e02ff65636c6f75649fffffffff"

        // wire vectors: a JSON document
        const val NUMBERS =
            "bf6166016262799f63416e6eff616e9f0900010009000908000101000127010000041b002000000000000000010100000101" +
                "0000051b4340000000000001000101000001010000043b001fffffffffffff000101000001010000053b3cbffffffffffffe" +
                "0001010000010100000400000101000001010000053b7fffffffffffffff000101000001010000051b7ff800000000000000" +
                "0101000001010000051b7e37e43c8800759cff61739f6170ffff"
        const val RUNS =
            "bf6166016262799f63416e6eff616e9f030700070000070000030005070202020209010418180000ff61739fffff"
        const val NEWER =
            "bf6166016262799f63416e6eff616e9f010001000100010602023b7fffffffffffffff070100ff61739f61706178ffff"
        const val EMPTY =
            "bf6166016262799fff616e9f00ff61739fffff"
        const val WHOLE =
            "bf6166016262799f63416e6e63426f62ff616e9f0d00070002000602000d0107020001002a02000602000a01200100020200" +
                "2003000120030000090120070002020001260301200901000001002001000000000101002001010000020002030000020304" +
                "2101010003050100200100000403000101002301010000053b3ffbffffffffffff0001010000010100000305ff61739f6470" +
                "6f6c6c646f70656e65766f74657363426f6265436166c3a9645061726b6676656e756573ffff"
        const val CHANGE =
            "bf6166016262799f63416e6e63426f62ff616e9f000100010a00010502000100030109010001012001ff61739f64706f6c6c" +
                "646f70656effff"
        const val REMOVAL =
            "bf6166016262799f63416e6e63426f62ff616e9f0002020100010200010100010000ff61739fffff"
    }
}
