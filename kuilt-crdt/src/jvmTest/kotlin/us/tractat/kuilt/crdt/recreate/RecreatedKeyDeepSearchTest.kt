package us.tractat.kuilt.crdt.recreate

import kotlin.test.Test
import kotlin.test.assertTrue

/** [RecreatedKeySearchTest] with more people, more actions and more seeds. A few seconds each, too slow for the other targets. */
class RecreatedKeyDeepSearchTest {

    @Test
    fun fourActionsByThreePeopleKeepThePlainRule() {
        for ((name, alphabet) in Alphabets.all) {
            clean(name, HistorySearch(StoredDocument, alphabet, people = 3, length = 4, gaps = false).run())
        }
    }

    @Test
    fun fourActionsWithGapsKeepThePlainRule() {
        for ((name, alphabet) in Alphabets.all) {
            clean(name, HistorySearch(StoredDocument, alphabet, people = 2, length = 4, gaps = true).run())
        }
    }

    @Test
    fun manyLongRandomHistoriesKeepThePlainRule() {
        for (gaps in listOf(false, true)) {
            cleanAndLong("gaps=$gaps", RandomHistories(StoredDocument, people = 4, actions = 20, gaps).run(1..800), runs = 800, actions = 20)
        }
    }

    @Test
    fun manyRunsStayWhole() {
        for (together in listOf(true, false)) check(StoredList, together, 1..2000)
        check(StoredListWithGaps, together = false, 1..2000)
    }

    /**
     * People who hear of each other while they type can still get mixed, but rarely. Without the rule that one's own
     * neighbour goes before a newer one, it is more than twice as often: 53 and 96 lists of 2,000.
     */
    @Test
    fun runsInADocumentMostlyStayWholeWhileTheirAuthorsHearOfEachOther() {
        for (typing in listOf(Typing.FORWARDS, Typing.BACKWARDS)) {
            val mixed = RunsStayWhole(StoredList, together = false).playWhileHearing(typing, 1..2000)
            assertTrue(mixed <= 30, "$typing: $mixed of 2000 lists are mixed")
        }
    }
}
