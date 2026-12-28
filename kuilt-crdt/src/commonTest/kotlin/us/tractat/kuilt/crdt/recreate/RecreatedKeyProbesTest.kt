package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.DotContext
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The three probes of #3126, each played twice: on [JsonCrdt] as it ships, and on the prototype of
 * `docs/architecture/json-document.md`.
 *
 * **The `today…` tests pin a fault, not a promise.** They go with the fix, and their histories are
 * then played on the real type with the outcome that the prototype's tests ask for.
 */
class RecreatedKeyProbesTest {
    private val a = ReplicaId("A")
    private val b = ReplicaId("B")
    private val poll = listOf("p")
    private val question = listOf("p", "q")
    private val votes = listOf("p", "v")

    /** A person's document, changed by one action after another. */
    private inner class Person<D : Any>(val type: DocumentUnderTest<D>, val id: ReplicaId, var doc: D) {
        fun does(stamp: Int, action: Action): Person<D> = apply {
            doc = type.join(doc, checkNotNull(type.act(doc, emptyList(), id, action, stamp)) { "$action did nothing" })
        }
    }

    /** What both hold after merging, which has to be the same in both orders. */
    private fun <D : Any> merged(type: DocumentUnderTest<D>, base: Person<D>.() -> Unit, byA: Person<D>.() -> Unit, byB: Person<D>.() -> Unit): D {
        val start = Person(type, a, type.empty).apply(base).doc
        val left = Person(type, a, start).apply(byA).doc
        val right = Person(type, b, start).apply(byB).doc
        return type.join(left, right).also { assertEquals(it, type.join(right, left)) }
    }

    /** Votes are 3. A starts the poll again and sets 5, while B sets 4. Both are new, so both should stay. */
    private fun <D : Any> twoVotes(type: DocumentUnderTest<D>): Set<Int> = type.places(
        merged(type, { does(3, Action.Write(votes)) }, { does(0, Action.Remove(poll)); does(5, Action.Write(votes)) }, { does(4, Action.Write(votes)) }),
    ).keys

    @Test
    fun todayAVoteOnARestartedPollIsLost() = assertEquals(setOf(4), twoVotes(TodaysDocument()))

    @Test
    fun aVoteOnARestartedPollStays() = assertEquals(setOf(4, 5), twoVotes(ProposedDocument()))

    /** A starts the poll again with question 2, while B takes the old question 1 away and writes a note, 9. */
    private fun <D : Any> newQuestion(type: DocumentUnderTest<D>): Set<Int> = type.places(
        merged(
            type,
            { does(1, Action.Write(question)) },
            { does(0, Action.Remove(poll)); does(2, Action.Write(question)) },
            { does(0, Action.Remove(question)); does(9, Action.Write(votes)) },
        ),
    ).keys

    @Test
    fun todayTheQuestionOfARestartedPollIsLost() = assertEquals(setOf(9), newQuestion(TodaysDocument()))

    @Test
    fun theQuestionOfARestartedPollStays() = assertEquals(setOf(2, 9), newQuestion(ProposedDocument()))

    /** A starts the list again with element 2, while B takes the old element 1 out. */
    private fun <D : Any> newElement(type: DocumentUnderTest<D>): Set<Int> = type.places(
        merged(
            type,
            { does(1, Action.Insert(atFront = true)) },
            { does(0, Action.Remove(poll)); does(2, Action.Insert(atFront = true)) },
            { does(0, Action.RemoveFirst) },
        ),
    ).keys

    @Test
    fun todayTheFirstElementOfARestartedListIsLost() = assertEquals(emptySet(), newElement(TodaysDocument()))

    @Test
    fun theFirstElementOfARestartedListStays() = assertEquals(setOf(2), newElement(ProposedDocument()))

    /**
     * Not in #3126: a counter in an [ORMap] has the same fault, though it has no dots. It keeps one
     * number for each replica, and a counter that starts again starts below the old number. A
     * counted 3, removes the key and counts 1. B counts 1 more on the old one. A's new 1 is lost: the
     * total should be 2, or 5 if a remove keeps what B wrote on top of.
     */
    @Test
    fun todayACountAfterARemoveIsLostInAnORMap() {
        val base = ORMap.empty<String, GCounter>().piece { it.put(a, "k", GCounter.of(a to 3L)) }
        val byA = base.piece { it.remove("k") }.piece { it.put(a, "k", GCounter.of(a to 1L)) }
        val byB = base.piece { it.put(b, "k", GCounter.of(a to 3L, b to 1L)) }
        assertEquals(4L, byA.piece(byB)["k"]?.value)
    }

    /** Many devices write one value. The history has one number for each of them, where today it has 210 (#4106). */
    @Test
    fun oneHistoryHoldsEachWriterOnce() {
        val writers = (1..20).map { ReplicaId("w$it") }
        val doc = writers.fold(ProposedDocument().empty) { doc, writer ->
            doc.piece(doc.write(writer, listOf(At.Key("p")), Json.Value(JsonValue.Num(1.0))))
        }
        assertAll(
            { assertEquals(writers.size, doc.context.vv.size) },
            { assertEquals(emptySet(), doc.context.cloud) },
            { assertEquals(1, doc["p"]?.dots?.size) },
        )
    }

    /** What a remove leaves behind is one number for each replica, however often the key comes back. */
    @Test
    fun aRemovedKeyLeavesNothingButTheHistory() {
        val path = listOf(At.Key("p"))
        val leaf = Json.Value(JsonValue.Num(1.0))
        val doc = (1..50).fold(ProposedDocument().empty) { doc, _ ->
            doc.piece(doc.write(a, path, leaf)).let { it.piece(it.remove(a, path)) }
        }
        assertAll(
            { assertNull(doc["p"]) },
            { assertEquals(DotContext.witnessing((1L..50L).map { Dot(a, it) }), doc.context) },
        )
    }

    /** An empty object is something, and stays when its last field goes. */
    @Test
    fun anEmptyObjectIsNotNothing() {
        val path = listOf(At.Key("p"))
        val field = path + At.Key("q")
        val made = ProposedDocument().empty.let { it.piece(it.write(a, field, Json.Object())) }
        val emptied = made.piece(made.remove(a, field))
        assertAll(
            { assertEquals(Json.Object(mapOf("q" to Json.Object())), made["p"]?.read()) },
            { assertEquals(Json.Object(), emptied["p"]?.read()) },
            { assertTrue(emptied.piece(emptied.remove(a, path)).keys.isEmpty()) },
        )
    }

    /** B changes an element of a list that A takes away. The element comes back alone, with B's value. */
    @Test
    fun anElementChangedWhileItsListGoesComesBack() {
        val list = listOf(At.Key("p"))
        val one = Json.Value(JsonValue.Num(1.0))
        val nine = Json.Value(JsonValue.Num(9.0))
        val start = ProposedDocument().empty.let { it.piece(it.write(a, list, Json.List(listOf(one, one)))) }
        val byA = start.piece(start.remove(a, list))
        val second = checkNotNull(start["p"]).order().last()
        val byB = start.piece(start.write(b, list + At.Element(second), nine))
        assertEquals(Json.List(listOf(nine)), byA.piece(byB)["p"]?.read())
    }
}
