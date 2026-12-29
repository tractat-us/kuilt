package us.tractat.kuilt.raft

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a node warns of when it refuses somebody who says that it leads (#4899), and how often. It is a learner, and knows the voters b and c. */
class RefusedLeaderLogTest {

    private val a = NodeId("refused-leader-log")
    private val b = NodeId("b")
    private val c = NodeId("c")
    private val d = NodeId("d")
    private val e = NodeId("e")

    /** The lines that [body] makes the node log. */
    private fun logged(body: suspend RaftSimulation.() -> Unit, check: (List<String>) -> Unit) = raftRunTest {
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.raft.RaftEngine") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val sim = RaftSimulation(listOf(a), this, backgroundScope) { _, transport, storage, scope ->
                scope.raftNode(ClusterConfig(setOf(b, c), setOf(a)), transport, storage, RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED)))
            }
            sim.settle()
            sim.body()
        } finally {
            logger.detachAppender(appender)
        }
        check(appender.list.map { it.formattedMessage }.filter { a.value in it })
    }

    private suspend fun RaftSimulation.saysItFollows(voter: NodeId, leader: NodeId, term: Long) {
        deliverPreVoteResponse(to = a, from = voter, term = term, voteGranted = false, proposedTerm = 0, round = -1, follows = leader)
        settle()
    }

    private suspend fun RaftSimulation.leads(leader: NodeId, term: Long) {
        deliverAppendEntries(to = a, from = leader, term = term)
        settle()
    }

    /** b goes back and forth between two terms, and lies in both. */
    @Test
    fun aVoterThatLiesOverAndOverIsWarnedOfOnceForATerm() = logged({
        saysItFollows(b, d, term = 4)
        leads(c, term = 5)
        saysItFollows(b, e, term = 4)
        repeat(50) {
            saysItFollows(b, e, term = 5)
            saysItFollows(b, e, term = 4)
        }
    }) { lines ->
        assertEquals(listOf("term 4", "term 5"), lines.filter { "TWO LEADERS NAMED" in it }.map { it.substringAfter("for ").substringBefore(" —") })
    }

    private val noVoucher = "None of the voters that it knows"

    @Test
    fun aStrangerThatIsRefusedOverAndOver() = logged({ repeat(70) { leads(d, term = 5) } }) { lines ->
        val line = lines.single { "WEDGE SUSPECTED" in it }
        assertAll({ assertTrue("gate=LeaderAuthority" in line, line) }, { assertTrue(noVoucher in line, line) })
    }

    /** b is a voter that the node knows, and nobody was asked anything. */
    @Test
    fun aKnownVoterThatIsTooFarAheadIsNoMatterOfVouching() = logged({ repeat(70) { leads(b, term = 5_000_000_000_000L) } }) { lines ->
        val line = lines.single { "WEDGE SUSPECTED" in it }
        assertAll({ assertTrue("gate=TermJump" in line, line) }, { assertTrue(noVoucher !in line, line) })
    }
}
