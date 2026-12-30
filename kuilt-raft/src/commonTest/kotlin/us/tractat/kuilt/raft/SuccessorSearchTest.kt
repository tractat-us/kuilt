@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.raft.internal.SuccessorSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What [SuccessorSearch] leaves running, and whose snapshot counts. Whom else it chooses, and when, is in `CaretakerTest`. */
class SuccessorSearchTest {
    private val voter = NodeId("n1")

    /** An ordinary leader has come. The wait would go on for up to 32 seconds here, and nobody needs it. */
    @Test
    fun nothingWaitsOnceItIsForgotten() = raftRunTest {
        val (search, scope) = searchThatWaits()
        search.forget()
        assertEquals(0, running(scope))
    }

    /** It is elected a second time while it still waits, so there are two waits, and the older one is the longer. */
    @Test
    fun nothingWaitsOnceItIsForgottenInALaterTerm() = raftRunTest {
        val (search, scope) = searchThatWaits()
        search.begin(setOf(voter))
        search.forget()
        assertEquals(0, running(scope))
    }

    /** The longer wait is there for a voter that had no turn yet. This one gets its snapshot anew before each of its turns. */
    @Test
    fun aVoterThatHadATurnDoesNotWaitForItsOwnSnapshot() = raftRunTest {
        val search = SuccessorSearch(backgroundScope, shortestWait = 1.seconds)
        search.begin(setOf(voter))
        search.answered(voter, tooOld = false)
        var bytes = 0L
        repeat(8) {
            search.handedOverTo(voter)
            search.hasOfItsSnapshot(voter, ++bytes)
        }
        repeat(33) {
            search.hasOfItsSnapshot(voter, ++bytes)
            delay(1.seconds)
        }
        assertTrue(search.isNext(voter, upToDate = setOf(voter), heardSince = setOf(voter)), "32 waits have gone by")
    }

    private fun TestScope.searchThatWaits(): Pair<SuccessorSearch, CoroutineScope> {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val search = SuccessorSearch(scope, shortestWait = 1.seconds)
        search.begin(setOf(voter))
        search.hasOfItsSnapshot(NodeId("n2"), bytes = 1)
        repeat(6) { search.handedOverTo(voter) }
        assertTrue(running(scope) > 0, "the rig: it waits")
        return search to scope
    }

    private fun running(scope: CoroutineScope) = scope.coroutineContext.job.children.count { it.isActive }
}
