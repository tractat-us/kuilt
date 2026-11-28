@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * [RaftNode.mayHaveProposed] on the engine (#3731): two runs of one single-voter node over one
 * storage, the second asked about the first run's entry and its own. Each arm asserts the client ids
 * its rig depends on before it asserts the answer.
 */
class MayHaveProposedTest {

    /** A new process draws a new auto id, so the earlier run's entry is provably not this run's. */
    @Test
    fun anEarlierRunsEntryIsRuledOutUnderAFreshAutoId() = raftRunTest {
        val (earlier, own) = twoRuns(ClientIdentity.Auto, firstSeed = 1L, secondSeed = 2L)
        assertAll(
            { assertNotEquals(earlier.entry.dedupKey?.clientId, own.dedupKey?.clientId, "the rig: the runs drew different ids") },
            { assertFalse(earlier.node.mayHaveProposed(earlier.entry), "the earlier run's entry is ruled out") },
            { assertTrue(earlier.node.mayHaveProposed(own), "this run's own entry is not") },
            { assertTrue(earlier.node.mayHaveProposed(earlier.entry.copy(dedupKey = null)), "an entry with no key is not") },
        )
    }

    /**
     * A re-mint mid-run must not rule out what this run proposed before it. The second run reuses the
     * first's seed, so it starts under the first run's id, meets the first run's serial on replay and
     * re-mints. The id it held before the re-mint still counts, so the earlier entry answers `true`:
     * the case where `true` is the honest answer, since this run cannot tell it from its own.
     */
    @Test
    fun anIdHeldBeforeAReMintStillCounts() = raftRunTest {
        val (earlier, own) = twoRuns(ClientIdentity.Auto, firstSeed = 1L, secondSeed = 1L)
        val foreign = own.copy(dedupKey = DedupKey(ClientId("auto:solo-0000000000000000"), 1L))
        assertAll(
            { assertNotEquals(earlier.entry.dedupKey?.clientId, own.dedupKey?.clientId, "the rig: the second run re-minted") },
            { assertTrue(earlier.node.mayHaveProposed(earlier.entry), "an entry under the id held before the re-mint") },
            { assertTrue(earlier.node.mayHaveProposed(own), "an entry under the re-minted id") },
            { assertFalse(earlier.node.mayHaveProposed(foreign), "an entry under an id never held") },
        )
    }

    /** A durable id is the same in every run, so the earlier run's entry cannot be ruled out. */
    @Test
    fun aDurableIdCannotRuleOutAnEarlierRun() = raftRunTest {
        val durable = ClientIdentity.Durable(ClientId("c"), issuedThrough = 1L)
        val (earlier, own) = twoRuns(durable, firstSeed = 1L, secondSeed = 2L, requestIds = 1L to 2L)
        assertAll(
            { assertEquals(earlier.entry.dedupKey?.clientId, own.dedupKey?.clientId, "the rig: both runs stamp the durable id") },
            { assertTrue(earlier.node.mayHaveProposed(earlier.entry), "the earlier run's entry is not ruled out") },
        )
    }

    /** The first run's committed entry, and the second run's node. */
    private class Earlier(val entry: LogEntry, val node: RaftNode)

    /**
     * Run one node, commit one entry, stop it, then start it again on the same storage under
     * [identity] and commit another. [requestIds] are the explicit serials a durable id needs; an
     * auto id proposes without one.
     */
    private suspend fun TestScope.twoRuns(
        identity: ClientIdentity,
        firstSeed: Long,
        secondSeed: Long,
        requestIds: Pair<Long, Long>? = null,
    ): Pair<Earlier, LogEntry> {
        val storage = InMemoryRaftStorage()
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val first = singleVoterNode(firstScope, storage, identity, fastRaftConfig().copy(random = Random(firstSeed)))
        first.node.awaitLeadership()
        val old = first.propose(requestIds?.first)
        first.awaitCommit(old.index)
        firstScope.cancel()

        val second = singleVoterNode(backgroundScope, storage, identity, fastRaftConfig().copy(random = Random(secondSeed)))
        second.node.awaitLeadership()
        second.awaitCommit(old.index)
        // Let the replayed entry reach the collision check before this run stamps anything.
        delay(20.milliseconds)
        val own = second.propose(requestIds?.second)
        second.awaitCommit(own.index)
        return Earlier(storage.entries().single { it.index == old.index }, second.node) to own
    }

    private suspend fun SingleVoterHarness.propose(requestId: Long?): LogEntry =
        if (requestId == null) node.propose("x".encodeToByteArray()) else node.propose("x".encodeToByteArray(), requestId)
}
