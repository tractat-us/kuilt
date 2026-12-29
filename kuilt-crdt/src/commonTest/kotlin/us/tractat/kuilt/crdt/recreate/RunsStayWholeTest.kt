package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.Fugue
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.test.Test
import kotlin.test.assertEquals

/** [RunsStayWhole] for the list of the prototype and for [Fugue], which make the same promise in different ways. */
class RunsStayWholeTest {
    @Test
    fun runsInADocumentStayWholeWhenAllHaveSeenTheSame() = check(ProposedList, together = true)

    @Test
    fun runsInADocumentStayWholeWhenEachHasSeenAnotherPart() = check(ProposedList, together = false)

    @Test
    fun runsInADocumentStayWholeWhenSomeChangesAreMissing() = check(ProposedListWithGaps, together = false)

    @Test
    fun runsInAFugueStayWhole() = listOf(true, false).forEach { check(FugueList, it) }
}

/** On Kotlin/Native a document takes too long for more. The JVM has more seeds in `RecreatedKeyDeepSearchTest`. */
internal fun <L> check(type: ListUnderTest<L>, together: Boolean, seeds: IntRange = 1..150) {
    for (typing in Typing.entries) {
        val found = RunsStayWhole(type, together).play(typing, seeds)
        assertEquals(Mixed(runs = 3 * seeds.count(), withAnotherRun = 0, withAnotherElement = 0, first = null), found, "$typing")
    }
}

private object FugueList : ListUnderTest<Fugue<Int>> {
    override val empty: Fugue<Int> = Fugue.empty()
    override fun insert(list: Fugue<Int>, author: ReplicaId, index: Int, value: Int): Fugue<Int> = list.insertAt(author, index, value).first
    override fun remove(list: Fugue<Int>, author: ReplicaId, index: Int): Fugue<Int> = checkNotNull(list.removeAt(index)).first
    override fun merge(left: Fugue<Int>, right: Fugue<Int>): Fugue<Int> = left.piece(right)
    override fun read(list: Fugue<Int>): List<Int> = list.toList()
}
