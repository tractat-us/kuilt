package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** The store under a shared document: one history for all of it, written by path (#3126). */
class DocumentTest {
    private val ann = ReplicaId("Ann")
    private val bob = ReplicaId("Bob")
    private val start: Document = CausalMap.empty()

    private fun path(vararg keys: String): List<PathStep> = keys.map(PathStep::Key)
    private fun text(value: String): JsonContent = JsonContent.Value(JsonValue.Str(value))
    private fun texts(vararg values: String): JsonContent = JsonContent.Value(values.mapTo(mutableSetOf()) { JsonValue.Str(it) })
    private fun fields(vararg fields: Pair<String, JsonContent>): JsonContent = JsonContent.Object(mapOf(*fields))

    private val poll = start.piece { it.set(ann, path("poll"), fields("question" to text("Where?"), "votes" to text("3"))) }

    /** What both hold after merging [byAnn] and [byBob], which has to be the same in both orders. */
    private fun merged(byAnn: Document, byBob: Document): Document =
        byAnn.piece(byBob).also { assertEquals(it, byBob.piece(byAnn)) }

    @Test
    fun aVoteOnARestartedPollStays() {
        val byAnn = poll.piece { it.remove(ann, path("poll")) }.piece { it.set(ann, path("poll", "votes"), text("5")) }
        val byBob = poll.piece { it.set(bob, path("poll", "votes"), text("4")) }
        assertEquals(fields("votes" to texts("4", "5")), merged(byAnn, byBob).read(path("poll")))
    }

    @Test
    fun theQuestionOfARestartedPollStays() {
        val byAnn = poll.piece { it.remove(ann, path("poll")) }.piece { it.set(ann, path("poll", "question"), text("When?")) }
        val byBob = poll.piece { it.remove(bob, path("poll", "question")) }.piece { it.set(bob, path("poll", "note"), text("Hi")) }
        assertEquals(fields("question" to text("When?"), "note" to text("Hi")), merged(byAnn, byBob).read(path("poll")))
    }

    /** Bob changes one field of what Ann removes. That field comes back, and nothing that he did not touch. */
    @Test
    fun onlyWhatWasChangedComesBack() {
        val byAnn = poll.piece { it.remove(ann, path("poll")) }
        val byBob = poll.piece { it.set(bob, path("poll", "votes"), text("4")) }
        assertEquals(fields("votes" to text("4")), merged(byAnn, byBob).read(path("poll")))
    }

    @Test
    fun setReplacesAllThatItsAuthorSaw() {
        val byAnn = poll.piece { it.set(ann, path("poll"), fields("question" to text("When?"))) }
        val byBob = poll.piece { it.set(bob, path("poll", "note"), text("Hi")) }
        assertAll(
            { assertEquals(fields("question" to text("When?")), byAnn.read(path("poll"))) },
            { assertEquals(fields("question" to text("When?"), "note" to text("Hi")), merged(byAnn, byBob).read(path("poll"))) },
        )
    }

    @Test
    fun anObjectStaysWhenItsLastFieldGoes() {
        val one = start.piece { it.set(ann, path("poll", "note"), text("Hi")) }
        assertEquals(JsonContent.Object(), one.piece { it.remove(ann, path("poll", "note")) }.read(path("poll")))
    }

    /** Two people write different kinds at one key. The reader sees the object, and the value is kept. */
    @Test
    fun aValueUnderAnObjectIsKept() {
        val anObject = start.piece { it.set(ann, path("poll", "note"), text("Hi")) }
        val both = merged(anObject, start.piece { it.set(bob, path("poll"), text("cancelled")) })
        assertAll(
            { assertEquals(fields("note" to text("Hi")), both.read(path("poll"))) },
            { assertEquals(text("cancelled"), both.piece(anObject.remove(ann, path("poll"))).read(path("poll"))) },
            { assertNull(both.piece { it.remove(ann, path("poll")) }.read(path("poll")), "who saw both takes both away") },
        )
    }

    @Test
    fun aWriteBelowAValueTakesItsPlace() {
        val value = start.piece { it.set(ann, path("poll"), text("later")) }
        val then = value.piece { it.set(bob, path("poll", "note"), text("Hi")) }
        assertEquals(fields("note" to text("Hi")), then.read(path("poll")))
    }

    /** What a reader got can be written elsewhere, a conflict too. */
    @Test
    fun aConflictCanBeCopied() {
        val conflict = merged(start.piece { it.set(ann, path("a"), text("1")) }, start.piece { it.set(bob, path("a"), text("2")) })
        val copied = conflict.piece { it.set(ann, path("b"), checkNotNull(it.read(path("a")))) }
        assertAll(
            { assertEquals(texts("1", "2"), copied.read(path("b"))) },
            { assertEquals(text("3"), conflict.piece { it.set(ann, path("a"), text("3")) }.read(path("a")), "a later write settles it") },
        )
    }

    @Test
    fun nothingIsReadWhereNothingStands() = assertAll(
        { assertNull(start.read(path("poll"))) },
        { assertNull(poll.read(path("poll", "note"))) },
        { assertNull(poll.read(path("poll", "votes", "deeper"))) },
    )

    /** It is told apart from a remove that somebody made, which has to travel. */
    @Test
    fun removingWhatIsNotThereChangesNothing() = assertAll(
        { assertEquals(start, poll.remove(ann, path("note")).delta) },
        { assertEquals(start, poll.remove(ann, path("poll", "note")).delta) },
        { assertEquals(start, poll.remove(ann, path("poll", "votes", "deeper")).delta) },
        { assertEquals(start, start.remove(ann, path("poll", "votes")).delta) },
    )

    /** A nested write sends itself, however much stands beside it (#2469). Bytes come with the encoding. */
    @Test
    fun aNestedWriteCarriesOnlyItself() {
        fun change(size: Int): Document {
            val wide = JsonContent.Object((1..size).associate { "f$it" to text("$it") })
            return start.piece { it.set(ann, path("poll"), wide) }.set(bob, path("poll", "f1"), text("new")).delta
        }
        val (small, large) = change(10) to change(1_000)
        assertAll(
            { assertEquals(small, large) },
            { assertEquals(fields("f1" to text("new")), large.read(path("poll"))) },
        )
    }

    /** What is removed leaves one number for each writer, and nothing else. */
    @Test
    fun aRemovedKeyLeavesOnlyTheHistory() {
        val worn = (1..300).fold(start) { doc, n ->
            doc.piece { it.set(ann, path("poll", "votes"), text("$n")) }.piece { it.remove(ann, path("poll")) }
        }
        assertAll(
            { assertEquals(emptySet(), worn.keys) },
            { assertEquals(setOf(ann), worn.context.vv.keys) },
            { assertEquals(emptySet(), worn.context.cloud) },
        )
    }

    /** Every check that two orders of merging give one document rests on this, and so does [CausalMap]. */
    @Test
    fun placesThatDifferInOnePartAreNotEqual() {
        val dot = Dot(ann, 1)
        val anObject = DocumentNode(objects = DotSet(setOf(dot)))
        val places = listOf(
            DocumentNode(),
            anObject,
            DocumentNode(values = DotFun(mapOf(dot to JsonValue.Null))),
            DocumentNode(fields = DotMap(mapOf("x" to anObject))),
            DocumentNode(lists = DotSet(setOf(dot))),
            DocumentNode(elements = DotMap(mapOf(Position.between(null, null, dot) to anObject))),
        )
        assertAll(*places.flatMap { a -> places.filter { it !== a }.map { b -> { assertNotEquals(a, b) } } }.toTypedArray())
    }

    private fun list(vararg elements: JsonContent): JsonContent = JsonContent.List(elements.asList())
    private fun Document.elementsAt(vararg keys: String): List<Position> =
        keys.drop(1).fold(this[keys.first()]) { node, key -> node?.at(PathStep.Key(key)) }?.order().orEmpty()

    /** Three venues, written in one go. */
    private val venues = start.piece { it.set(ann, path("venues"), list(text("bar"), text("café"), text("park"))) }

    @Test
    fun anElementGoesWhereItIsPut() {
        val (bar, _, park) = venues.elementsAt("venues")
        fun after(place: Position?) = venues.piece { it.insert(bob, path("venues"), place, text("new")) }.read(path("venues"))
        assertAll(
            { assertEquals(list(text("new"), text("bar"), text("café"), text("park")), after(null)) },
            { assertEquals(list(text("bar"), text("new"), text("café"), text("park")), after(bar)) },
            { assertEquals(list(text("bar"), text("café"), text("park"), text("new")), after(park)) },
            { assertEquals(list(text("new")), start.piece { it.insert(bob, path("a", "b"), null, text("new")) }.read(path("a", "b")), "a list is made if missing") },
        )
    }

    /** Ann removes the venue that Bob just pointed at. The new one goes to where it stood. */
    @Test
    fun anElementCanBePutAfterOneThatIsGone() {
        val (_, cafe, _) = venues.elementsAt("venues")
        val without = venues.piece { it.remove(ann, path("venues") + PathStep.Element(cafe)) }
        val then = without.piece { it.insert(bob, path("venues"), cafe, text("new")) }
        assertEquals(list(text("bar"), text("new"), text("park")), then.read(path("venues")))
    }

    /** Bob changes the price while Ann removes the venue. It comes back in its place, with a price and no name. */
    @Test
    fun anElementChangedWhileItIsRemovedComesBackWithOnlyWhatWasChanged() {
        val base = venues.piece { it.insert(ann, path("venues"), it.elementsAt("venues")[0], fields("name" to text("pier"), "price" to text("1"))) }
        val pier = PathStep.Element(base.elementsAt("venues")[1])
        val byAnn = base.piece { it.remove(ann, path("venues") + pier) }
        val byBob = base.piece { it.set(bob, path("venues") + pier + PathStep.Key("price"), text("2")) }
        assertAll(
            { assertEquals(list(text("bar"), text("café"), text("park")), byAnn.read(path("venues"))) },
            { assertEquals(list(text("bar"), fields("price" to text("2")), text("café"), text("park")), merged(byAnn, byBob).read(path("venues"))) },
            { assertEquals(text("2"), merged(byAnn, byBob).read(path("venues") + pier + PathStep.Key("price"))) },
        )
    }

    /** Somebody sends two elements that stand at one spot, and differ in their age alone. Equal documents still read the same. */
    @Test
    fun equalDocumentsReadTheSameAlsoIfAPositionWasUsedTwice() {
        val hops = Position.between(null, null, Dot(ann, 1)).hops
        fun sent(age: Long, dot: Dot, value: String): Document {
            val element = DocumentNode(values = DotFun(mapOf(dot to JsonValue.Str(value))))
            val list = DocumentNode(elements = DotMap(mapOf(Position(hops, age) to element)))
            return CausalMap.decoded(Causal(DotMap(mapOf("venues" to list)), DotContext.of(dot)))
        }
        val first = sent(age = 1, Dot(ann, 1), "Café")
        val second = sent(age = 2, Dot(ann, 2), "Park")
        val seen = listOf(first.piece(second), second.piece(first)).map { it.read(path("venues")) }
        assertAll(
            { assertEquals(first.piece(second), second.piece(first)) },
            { assertEquals(List(2) { list(text("Café"), text("Park")) }, seen) },
        )
    }

    /** What is not there can be removed, as with a field. It cannot be written, since nothing says what it was. */
    @Test
    fun anElementThatIsGoneCannotBeWritten() {
        val gone = path("venues") + PathStep.Element(venues.elementsAt("venues")[0])
        val without = venues.piece { it.remove(ann, gone) }
        assertAll(
            { assertEquals(start, without.remove(bob, gone).delta) },
            { assertNull(without.read(gone)) },
            { assertFailsWith<IllegalArgumentException> { without.set(bob, gone, text("bar")) } },
            { assertFailsWith<IllegalArgumentException> { without.set(bob, gone + PathStep.Key("price"), text("1")) } },
            { assertFailsWith<IllegalArgumentException> { without.insert(bob, gone, null, text("1")) } },
        )
    }

    /** An object, a list and a value at one key, each by somebody who knew of none. They show in that order. */
    @Test
    fun aReaderSeesAnObjectBeforeAListBeforeAValue() {
        val anObject = start.piece { it.set(ann, path("p"), fields("x" to text("1"))) }
        val aList = start.piece { it.insert(bob, path("p"), null, text("2")) }
        val aValue = start.piece { it.set(ReplicaId("Cy"), path("p"), text("3")) }
        val all = merged(merged(aList, aValue), anObject)
        assertAll(
            { assertEquals(fields("x" to text("1")), all.read(path("p"))) },
            { assertEquals(list(text("2")), all.piece(anObject.remove(ann, path("p"))).read(path("p"))) },
            { assertEquals(text("3"), all.piece(anObject.remove(ann, path("p"))).piece(aList.remove(bob, path("p"))).read(path("p"))) },
        )
    }

    @Test
    fun anEmptyListIsSomething() {
        val empty = venues.elementsAt("venues").fold(venues) { doc, it -> doc.piece(doc.remove(ann, path("venues") + PathStep.Element(it))) }
        assertAll(
            { assertEquals(list(), empty.read(path("venues"))) },
            { assertEquals(list(), start.piece { it.set(ann, path("p"), list()) }.read(path("p"))) },
        )
    }

    /** [CausalMap] looks inside a place too, so a dot that is written twice there is refused. */
    @Test
    fun aDotCannotStandInTwoKindsAtOnePlace() {
        assertFailsWith<IllegalArgumentException> {
            start.apply(ann, "poll", DocumentNode()) { slot ->
                val dot = slot.mint()
                CausalMap.Change(DocumentNode(values = DotFun(mapOf(dot to JsonValue.Null)), objects = DotSet(setOf(dot))))
            }
        }
    }

    @Test
    fun aPathNeedsAStepAndAValueNeedsACandidate() = assertAll(
        { assertFailsWith<IllegalArgumentException> { start.set(ann, emptyList(), text("1")) } },
        { assertFailsWith<IllegalArgumentException> { start.remove(ann, emptyList()) } },
        { assertFailsWith<IllegalArgumentException> { start.read(emptyList()) } },
        { assertFailsWith<IllegalArgumentException> { start.insert(ann, emptyList(), null, text("1")) } },
        { assertFailsWith<IllegalArgumentException> { start.read(listOf(PathStep.Element(venues.elementsAt("venues")[0]))) } },
        { assertFailsWith<IllegalArgumentException> { JsonContent.Value(emptySet()) } },
    )
}
