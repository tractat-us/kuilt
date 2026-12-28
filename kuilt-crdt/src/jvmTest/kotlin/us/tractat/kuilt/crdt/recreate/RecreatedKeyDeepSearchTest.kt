package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [RecreatedKeySearchTest] with one action more, and the clean-up. A few seconds each on the JVM, too slow for the other targets. */
class RecreatedKeyDeepSearchTest {

    @Test
    fun fiveActionsByTwoPeopleKeepThePlainRule() {
        for (alphabet in listOf(Alphabets.fields, Alphabets.list + Action.EditFirst, Alphabets.kinds)) {
            val found = HistorySearch(ProposedDocument(), alphabet, replicas = 2, length = 5, gaps = false).run()
            assertAll(
                { assertTrue(found.recreations > 0, "nothing was recreated: $found") },
                { assertEquals(listOf(0, 0, 0, 0), found.faults, "$found") },
            )
        }
    }

    @Test
    fun aCleanUpChangesNothingThatAReaderSees() {
        val found = cleanUps(CleanUpRule.WHOLE)
        assertAll(
            { assertTrue(found.cleanUps > 0, "nothing was cleaned up: $found") },
            { assertEquals(listOf(0, 0, 0, 0), found.faults, "$found") },
        )
    }

    /** The controls: leave out either half of the rule, and elements move. */
    @Test
    fun aCleanUpThatDoesNotWaitMovesElements() =
        assertTrue(cleanUps(CleanUpRule.WITHOUT_WAITING_FOR_ALL).reordered > 0)

    @Test
    fun aCleanUpThatIgnoresFollowersMovesElements() =
        assertTrue(cleanUps(CleanUpRule.WITHOUT_LOOKING_FOR_FOLLOWERS).reordered > 0)

    private fun cleanUps(rule: CleanUpRule): Findings =
        HistorySearch(ProposedDocument(rule), Alphabets.cleanUp, replicas = 2, length = 5, gaps = false).run()
}
