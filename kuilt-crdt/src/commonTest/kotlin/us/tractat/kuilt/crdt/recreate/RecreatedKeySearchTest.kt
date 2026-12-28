package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every short history of a shared document in which keys are removed and written again (#3126),
 * against the plain rule of [HistorySearch]. `docs/architecture/json-document.md` rests on it.
 *
 * Longer histories are in `RecreatedKeyDeepSearchTest`, on the JVM alone.
 */
class RecreatedKeySearchTest {

    /** The control: the search has to find the fault in the document as it ships. */
    @Test
    fun todaysDocumentLosesWritesAndBringsRemovedOnesBack() {
        for (alphabet in listOf(Alphabets.fields, Alphabets.list)) {
            val found = HistorySearch(TodaysDocument(), alphabet, replicas = 2, length = 4, gaps = false).run()
            assertAll(
                { assertTrue(found.recreations > 0, "nothing was recreated: $found") },
                { assertTrue(found.lost > 0, "expected lost writes: $found") },
                { assertTrue(found.ghosts > 0, "expected removed writes to come back: $found") },
            )
        }
    }

    /** The smallest fix: no dot is ever minted twice, and nothing else changes. It ends one of the two faults. */
    @Test
    fun dotsThatNeverRepeatEndTheLossButNotTheReturnOfRemovedWrites() {
        val fresh = TodaysDocument { replica, stamp -> ReplicaId("${replica.value}~$stamp") }
        for (alphabet in listOf(Alphabets.fields, Alphabets.list)) {
            val found = HistorySearch(fresh, alphabet, replicas = 2, length = 4, gaps = false).run()
            assertAll(
                { assertEquals(0, found.lost, "$found") },
                { assertTrue(found.ghosts > 0, "expected removed writes to come back: $found") },
            )
        }
    }

    @Test
    fun fieldsKeepThePlainRule() = clean(Alphabets.fields, replicas = 3, length = 4)

    @Test
    fun listsKeepThePlainRuleAndTheirOrder() = clean(Alphabets.list + Action.EditFirst, replicas = 3, length = 4)

    @Test
    fun aKeyThatChangesKindKeepsThePlainRule() = clean(Alphabets.kinds, replicas = 3, length = 4)

    /**
     * A change may arrive before one that its author built on. Values still follow the plain rule. The
     * order of a list need not: somebody who has an element, but not the one it stands after, sees it
     * at the front, and may put a new one beside it there.
     */
    @Test
    fun changesThatArriveWithGapsKeepThePlainRuleForValues() {
        for (alphabet in listOf(Alphabets.fields, Alphabets.list + Action.EditFirst, Alphabets.kinds)) {
            val found = HistorySearch(ProposedDocument(), alphabet, replicas = 2, length = 4, gaps = true).run()
            assertAll(
                { assertTrue(found.recreations > 0, "nothing was recreated: $found") },
                { assertEquals(listOf(0, 0, 0), listOf(found.lost, found.ghosts, found.diverged), "$found") },
            )
        }
    }

    private fun clean(alphabet: List<Action>, replicas: Int, length: Int) {
        val found = HistorySearch(ProposedDocument(), alphabet, replicas, length, gaps = false).run()
        assertAll(
            { assertTrue(found.recreations > 0, "nothing was recreated: $found") },
            { assertEquals(listOf(0, 0, 0, 0), found.faults, "$found") },
        )
    }
}
