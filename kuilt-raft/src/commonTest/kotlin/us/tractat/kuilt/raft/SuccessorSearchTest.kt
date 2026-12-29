@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.raft.internal.SuccessorSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What [SuccessorSearch] leaves running. Whom it chooses, and when, is in `CaretakerTest`. */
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

    private fun TestScope.searchThatWaits(): Pair<SuccessorSearch, CoroutineScope> {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val search = SuccessorSearch(scope, shortestWait = 1.seconds)
        search.begin(setOf(voter))
        repeat(6) { search.handedOverTo(voter, gettingASnapshot = emptySet(), heardSince = setOf(voter)) }
        assertTrue(running(scope) > 0, "the rig: it waits")
        return search to scope
    }

    private fun running(scope: CoroutineScope) = scope.coroutineContext.job.children.count { it.isActive }
}
