package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every short history of a shared document in which things are removed and written again (#3126), and
 * long ones drawn at random, against the plain [Rule]. `docs/architecture/json-document.md` rests on it.
 *
 * These are kept small, as Kotlin/Native needs over ten times as long as the JVM. `RecreatedKeyDeepSearchTest` has
 * four actions and more seeds, on the JVM alone.
 */
class RecreatedKeySearchTest {
    private val whatAForgetfulDocumentCanDo = listOf(Alphabets.fields, Alphabets.list)

    /** The control: the search has to find the fault of #3126 in a document that has it. */
    @Test
    fun aForgetfulDocumentLosesWritesAndBringsRemovedOnesBack() {
        for (alphabet in whatAForgetfulDocumentCanDo) {
            val found = HistorySearch(ForgetfulDocument(), alphabet, people = 2, length = 4, gaps = false).run()
            assertAll(
                { assertTrue(found.lost > 0, "expected lost writes: $found") },
                { assertTrue(found.ghosts > 0, "expected removed writes to come back: $found") },
            )
        }
    }

    /** The smallest fix: no name is ever used twice, and nothing else changes. It ends one of the two faults. */
    @Test
    fun dotsThatNeverRepeatEndTheLossButNotTheReturnOfRemovedWrites() {
        val fresh = ForgetfulDocument { replica, stamp -> ReplicaId("${replica.value}~$stamp") }
        for (alphabet in whatAForgetfulDocumentCanDo) {
            val found = HistorySearch(fresh, alphabet, people = 2, length = 4, gaps = false).run()
            assertAll(
                { assertEquals(0, found.lost, "$found") },
                { assertTrue(found.ghosts > 0, "expected removed writes to come back: $found") },
            )
        }
    }

    @Test
    fun everyShortHistoryKeepsThePlainRule() {
        for ((name, alphabet) in Alphabets.all) {
            clean(name, HistorySearch(StoredDocument, alphabet, people = 3, length = 3, gaps = false).run())
        }
    }

    /** A change may arrive before one that its author built on. */
    @Test
    fun everyShortHistoryWithGapsKeepsThePlainRule() {
        for ((name, alphabet) in Alphabets.all) {
            clean(name, HistorySearch(StoredDocument, alphabet, people = 3, length = 3, gaps = true).run())
        }
    }

    @Test
    fun longRandomHistoriesKeepThePlainRule() {
        for (gaps in listOf(false, true)) {
            cleanAndLong("gaps=$gaps", RandomHistories(StoredDocument, people = 3, actions = 14, gaps).run(1..60), runs = 60, actions = 14)
        }
    }
}

internal fun clean(name: String, found: Findings) = assertAll(
    { assertTrue(found.recreations > 0, "$name: nothing was recreated: $found") },
    { assertEquals(listOf(0, 0, 0, 0, 0), found.faults, "$name: $found") },
)

/** Long histories say little if most of their draws came to nothing. */
internal fun cleanAndLong(name: String, found: Findings, runs: Int, actions: Int) = assertAll(
    { clean(name, found) },
    { assertTrue(found.histories > runs * (actions - 1), "$name: only ${found.histories} actions in $runs histories") },
)
