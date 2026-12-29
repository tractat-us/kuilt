package us.tractat.kuilt.crdt.recreate

import kotlin.test.Test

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
}
