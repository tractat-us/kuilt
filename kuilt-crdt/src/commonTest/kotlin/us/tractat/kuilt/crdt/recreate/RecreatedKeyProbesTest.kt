package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.DotContext
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Single histories, by hand. First the three probes of #3126, each played twice: on [JsonCrdt] as
 * it ships, and on the prototype of `docs/architecture/json-document.md`.
 *
 * **The `today…` tests pin a fault, not a promise.** They go with the fix, and their histories are
 * then played on the real type with the outcome that the prototype's tests ask for.
 */
class RecreatedKeyProbesTest {
    private val a = ReplicaId("A")
    private val b = ReplicaId("B")
    private val c = ReplicaId("C")
    private val poll = listOf(Go.Key("poll"))
    private val question = poll + Go.Key("question")
    private val votes = poll + Go.Key("votes")

    /** A person's document, changed by one edit after another. */
    private class Person<D : Any>(val type: DocumentUnderTest<D>, val id: ReplicaId, var doc: D) {
        fun does(edit: Edit) {
            doc = type.join(doc, checkNotNull(type.act(doc, id, edit)) { "no such edit: $edit" })
        }

        fun put(path: List<Go>, value: Int) = does(Edit.Put(path, stamped(value)))
        fun insert(path: List<Go>, index: Int, value: Int) = does(Edit.Insert(path, index, stamped(value)))
        fun remove(path: List<Go>) = does(Edit.Remove(path))
    }

    /** What both hold after merging, which has to be the same in both orders. */
    private fun <D : Any> merged(type: DocumentUnderTest<D>, base: Person<D>.() -> Unit, byA: Person<D>.() -> Unit, byB: Person<D>.() -> Unit): D {
        val start = Person(type, a, type.empty).apply(base).doc
        val left = Person(type, a, start).apply(byA).doc
        val right = Person(type, b, start).apply(byB).doc
        return type.join(left, right).also { assertEquals(it, type.join(right, left)) }
    }

    private fun values(vararg values: Int): Json = Json.Value(values.flatMapTo(mutableSetOf()) { stamped(it).candidates })
    private fun list(vararg values: Int): Json = Json.List(values.map { values(it) })
    private fun <D : Any> DocumentUnderTest<D>.poll(state: D): Json? = view(state)["poll"]

    /** Votes are 3. A starts the poll again and sets 5, while B sets 4. Both are new, so both should stay. */
    private fun <D : Any> twoVotes(type: DocumentUnderTest<D>): Json? =
        type.poll(merged(type, { put(votes, 3) }, { remove(poll); put(votes, 5) }, { put(votes, 4) }))

    @Test
    fun todayAVoteOnARestartedPollIsLost() = assertEquals(Json.Object(mapOf("votes" to values(4))), twoVotes(TodaysDocument()))

    @Test
    fun aVoteOnARestartedPollStays() = assertEquals(Json.Object(mapOf("votes" to values(4, 5))), twoVotes(ProposedDocument))

    /** A starts the poll again with question 2, while B takes the old question 1 away and votes 9. */
    private fun <D : Any> newQuestion(type: DocumentUnderTest<D>): Json? =
        type.poll(merged(type, { put(question, 1) }, { remove(poll); put(question, 2) }, { remove(question); put(votes, 9) }))

    @Test
    fun todayTheQuestionOfARestartedPollIsLost() = assertEquals(Json.Object(mapOf("votes" to values(9))), newQuestion(TodaysDocument()))

    @Test
    fun theQuestionOfARestartedPollStays() =
        assertEquals(Json.Object(mapOf("question" to values(2), "votes" to values(9))), newQuestion(ProposedDocument))

    /** A starts the list again with element 2, while B takes the old element 1 out. */
    private fun <D : Any> newElement(type: DocumentUnderTest<D>): Json? =
        type.poll(merged(type, { insert(poll, 0, 1) }, { remove(poll); insert(poll, 0, 2) }, { remove(poll + Go.Index(0)) }))

    @Test
    fun todayTheFirstElementOfARestartedListIsLost() = assertEquals(list(), newElement(TodaysDocument()))

    @Test
    fun theFirstElementOfARestartedListStays() = assertEquals(list(2), newElement(ProposedDocument))

    /**
     * Not in #3126: a counter in an [ORMap] has the same fault, though it has no dots. It keeps one number
     * for each replica, and one that starts again starts below the old number. A counted 3, removes the
     * key and counts 1, while B counts 1. If B puts back the whole counter that it read, A's old 3
     * hides A's new 1, and the total is 4. If B puts only what it counted, the total is 2, which is right.
     */
    @Test
    fun todayACountAfterARemoveIsLostIfAnotherPutsTheWholeCounterBack() {
        val base = ORMap.empty<String, GCounter>().piece { it.put(a, "k", GCounter.of(a to 3L)) }
        val byA = base.piece { it.remove("k") }.piece { it.put(a, "k", GCounter.of(a to 1L)) }
        fun total(byB: GCounter) = byA.piece(base.piece { it.put(b, "k", byB) })["k"]?.value
        assertAll(
            { assertEquals(4L, total(GCounter.of(a to 3L, b to 1L))) },
            { assertEquals(2L, total(GCounter.of(b to 1L))) },
        )
    }

    /** A set in an [ORMap] loses nothing, but a removed member comes back if its author adds another. */
    @Test
    fun todayARemovedMemberOfASetInAnORMapComesBack() {
        val base = ORMap.empty<String, GSet<String>>().piece { it.put(b, "k", GSet.of("old")) }
        val byB = base.piece { it.put(b, "k", GSet.of("new")) }
        assertEquals(GSet.of("old", "new"), base.piece { it.remove("k") }.piece(byB)["k"])
    }

    /** B writes a value where C, who has both, takes the only element out of A's list. The value stays. */
    @Test
    fun removingAnElementLeavesWhatStandsBesideItsList() {
        val both = merged(ProposedDocument, {}, { insert(votes, 0, 1) }, { put(poll, 7) })
        val after = Person(ProposedDocument, c, both).apply { remove(votes + Go.Index(0)) }.doc
        assertEquals(mapOf(7 to listOf("poll")), ProposedDocument.held(after))
    }

    /** B changes some elements of a list that A takes away. They come back in their order, and new ones go where they are put. */
    @Test
    fun changedElementsOfARemovedListKeepTheirOrder() {
        for (changed in listOf(listOf(0, 1, 2), listOf(2, 0), listOf(1, 2), listOf(2))) {
            val both = merged(
                ProposedDocument,
                { insert(poll, 0, 3); insert(poll, 0, 2); insert(poll, 0, 1) },
                { remove(poll) },
                { changed.forEach { put(poll + Go.Index(it), 10 * (it + 1)) } },
            )
            val left = changed.sorted().map { 10 * (it + 1) }
            val then = Person(ProposedDocument, c, both).apply { insert(poll, 0, 88); insert(poll, 2, 99) }.doc
            assertAll(
                { assertEquals(list(*left.toIntArray()), ProposedDocument.poll(both)) },
                { assertEquals(list(88, left.first(), 99, *left.drop(1).toIntArray()), ProposedDocument.poll(then)) },
            )
        }
    }

    /** B puts elements beside ones that A takes away. */
    @Test
    fun elementsAddedToARemovedListKeepTheirOrder() {
        val both = merged(
            ProposedDocument, { insert(poll, 0, 1); insert(poll, 1, 2); insert(poll, 2, 3) }, { remove(poll) }, { insert(poll, 3, 33); insert(poll, 1, 11) },
        )
        assertEquals(list(11, 33), ProposedDocument.poll(both))
    }

    /** The search writes no list of more than one element, so this does: all in one go, and then changed while it is removed. */
    @Test
    fun aListWrittenInOneGoKeepsItsOrder() {
        val written = Json.List((1..4).map(::stamped))
        val both = merged(ProposedDocument, { does(Edit.Put(poll, written)) }, { remove(poll) }, { put(poll + Go.Index(3), 40); put(poll + Go.Index(1), 20) })
        assertAll(
            { assertEquals(list(1, 2, 3, 4), ProposedDocument.poll(Person(ProposedDocument, a, ProposedDocument.empty).apply { does(Edit.Put(poll, written)) }.doc)) },
            { assertEquals(list(20, 40), ProposedDocument.poll(both)) },
        )
    }

    /** A has an element in the list, and B one after it. Then both type after that: A backwards, B forwards. */
    @Test
    fun whatTwoPeopleTypeAtOneSpotDoesNotMix() {
        val start = Person(ProposedDocument, a, ProposedDocument.empty).apply { insert(poll, 0, 1) }.doc
            .let { Person(ProposedDocument, b, it).apply { insert(poll, 1, 2) }.doc }
        val byA = Person(ProposedDocument, a, start).apply { for (value in listOf(14, 13, 12, 11)) insert(poll, 2, value) }.doc
        val byB = Person(ProposedDocument, b, start).apply { for (index in 0..3) insert(poll, 2 + index, 21 + index) }.doc
        assertEquals(list(1, 2, 21, 22, 23, 24, 11, 12, 13, 14), ProposedDocument.poll(byA.piece(byB)))
    }

    /** An object stays when its last field goes, also if somebody took it away while that field was written. */
    @Test
    fun anObjectStaysWhenItsLastFieldGoes() {
        val both = merged(ProposedDocument, { put(question, 1) }, { remove(poll) }, { put(votes, 4) })
        val after = Person(ProposedDocument, c, both).apply { remove(votes) }.doc
        assertAll(
            { assertEquals(Json.Object(mapOf("votes" to values(4))), ProposedDocument.poll(both)) },
            { assertEquals(Json.Object(), ProposedDocument.poll(after)) },
        )
    }

    /** Many devices write one value. The history has one number for each of them, where today it has 210 (#4106). */
    @Test
    fun oneHistoryHoldsEachWriterOnce() {
        val writers = (1..20).map { ReplicaId("w$it") }
        val doc = writers.fold(ProposedDocument.empty) { doc, writer -> doc.piece(doc.write(writer, listOf(At.Key("poll")), stamped(1))) }
        assertAll(
            { assertEquals(writers.size, doc.context.vv.size) },
            { assertEquals(emptySet(), doc.context.cloud) },
            { assertEquals(1, doc["poll"]?.dots?.size) },
        )
    }

    /** What a remove leaves behind is one number for each replica, however often the key comes back. A list leaves no more. */
    @Test
    fun aRemovedListLeavesNothingButTheHistory() {
        val person = Person(ProposedDocument, a, ProposedDocument.empty)
        repeat(20) { person.insert(poll, 0, it); person.insert(poll, 1, it); person.remove(poll + Go.Index(0)); person.remove(poll) }
        assertAll(
            { assertNull(person.doc["poll"]) },
            // Two inserts each time, and a dot for the value and for the list in each.
            { assertEquals(DotContext.witnessing((1L..80L).map { Dot(a, it) }), person.doc.context) },
        )
    }
}
