package us.tractat.kuilt.crdt.recreate

import kotlin.test.Test

/** [StoredDocumentSearchTest] with more people, more actions and more seeds. Too slow for the other targets. */
class StoredDocumentDeepSearchTest {

    @Test
    fun fourActionsByThreePeopleKeepThePlainRule() {
        for ((name, alphabet) in Alphabets.withoutLists) {
            clean(name, HistorySearch(StoredDocument, alphabet, people = 3, length = 4, gaps = false).run())
        }
    }

    @Test
    fun fourActionsWithGapsKeepThePlainRule() {
        for ((name, alphabet) in Alphabets.withoutLists) {
            clean(name, HistorySearch(StoredDocument, alphabet, people = 3, length = 4, gaps = true).run())
        }
    }

    @Test
    fun manyLongRandomHistoriesKeepThePlainRule() {
        for (gaps in listOf(false, true)) clean("gaps=$gaps", RandomHistories(StoredDocument, people = 4, actions = 31, gaps).run(1..3000))
    }
}
