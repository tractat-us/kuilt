package us.tractat.kuilt.crdt.recreate

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [RecreatedKeySearchTest] with more people, more actions and more seeds. A few seconds each, too slow for the other
 * targets, and in parts so that no test runs for long on a slow machine.
 *
 * Four actions with gaps are played by two people only, for time. With three it was done once by hand, for
 * `docs/architecture/json-document.md`. Three people with gaps are in [RecreatedKeySearchTest], with three actions.
 */
class RecreatedKeyDeepSearchTest {

    @Test
    fun fourActionsAboutKeysKeepThePlainRule() = fourActions(Alphabets.aboutKeys, people = 3, gaps = false)

    @Test
    fun fourActionsAboutElementsKeepThePlainRule() = fourActions(Alphabets.aboutElements, people = 3, gaps = false)

    @Test
    fun fourActionsAboutKeysWithGapsKeepThePlainRule() = fourActions(Alphabets.aboutKeys, people = 2, gaps = true)

    @Test
    fun fourActionsAboutElementsWithGapsKeepThePlainRule() = fourActions(Alphabets.aboutElements, people = 2, gaps = true)

    private fun fourActions(alphabets: Map<String, List<Action>>, people: Int, gaps: Boolean) {
        for ((name, alphabet) in alphabets) clean(name, HistorySearch(StoredDocument, alphabet, people, length = 4, gaps).run())
    }

    @Test
    fun manyLongRandomHistoriesKeepThePlainRule() = longHistories(gaps = false)

    @Test
    fun manyLongRandomHistoriesWithGapsKeepThePlainRule() = longHistories(gaps = true)

    private fun longHistories(gaps: Boolean) =
        cleanAndLong("gaps=$gaps", RandomHistories(StoredDocument, people = 4, actions = 20, gaps).run(1..800), runs = 800, actions = 20)

    @Test
    fun historiesKeepThePlainRuleOverTheBytes() {
        for ((name, alphabet) in Alphabets.all) {
            clean(name, HistorySearch(WrittenDocument(), alphabet, people = 2, length = 3, gaps = true).run())
        }
        cleanAndLong("random", RandomHistories(WrittenDocument(), people = 4, actions = 20, gaps = true).run(1..40), runs = 40, actions = 20)
    }

    @Test
    fun manyRunsAtOneSpotStayWhole() = check(StoredList, together = true, 1..2000)

    @Test
    fun manyRunsStayWhole() = check(StoredList, together = false, 1..2000)

    @Test
    fun manyRunsWithGapsStayWhole() = check(StoredListWithGaps, together = false, 1..2000)

    /**
     * People who hear of each other while they type can still get mixed, but rarely. Without the rule that one's own
     * neighbour goes before a newer one, it is more than twice as often: 55 lists of 2,000
     * forwards, 95 backwards, and 102 where each goes their own way.
     */
    @Test
    fun runsInADocumentMostlyStayWholeWhileTheirAuthorsHearOfEachOther() {
        for (typing in Typing.entries) {
            val mixed = RunsStayWhole(StoredList, together = false).playWhileHearing(typing, 1..2000)
            assertTrue(mixed <= 30, "$typing: $mixed of 2000 lists are mixed")
        }
    }
}
