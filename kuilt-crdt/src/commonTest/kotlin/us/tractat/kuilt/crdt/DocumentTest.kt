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
        )
        assertAll(*places.flatMap { a -> places.filter { it !== a }.map { b -> { assertNotEquals(a, b) } } }.toTypedArray())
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
        { assertFailsWith<IllegalArgumentException> { JsonContent.Value(emptySet()) } },
    )
}
