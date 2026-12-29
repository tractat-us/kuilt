@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024
private const val FAST = 12_500_000

/**
 * A load that the links can carry never makes a backlog that grows (#4833).
 *
 * The leader has only so much on its way to a peer. With a fixed amount of 64 KiB, that was all it sent in one round trip,
 * and with more load than that the entries came later and later, for as long as the load lasted.
 */
class SteadyLoadTest {
    @Test
    fun twoMebibytesEachSecondOverALongWay() = staysLevel(perSecond = 2000, bytes = KIB, roundTrip = 50.milliseconds)

    @Test
    fun aRoundTripOfATenthOfASecond() = staysLevel(perSecond = 1000, bytes = KIB, roundTrip = 100.milliseconds)

    @Test
    fun aRoundTripOfAFifthOfASecond() = staysLevel(perSecond = 500, bytes = KIB, roundTrip = 200.milliseconds)

    @Test
    fun entriesOfWhichTwoDoNotFitInTheSmallestWindow() = staysLevel(perSecond = 100, bytes = 40 * KIB, roundTrip = 50.milliseconds)

    private fun staysLevel(perSecond: Int, bytes: Int, roundTrip: Duration) = raftRunTest {
        val config = RaftConfig(600.milliseconds, 1200.milliseconds, 50.milliseconds, expectVirtualTime = true, random = Random(RAFT_TEST_SEED))
        val sim = raftSim(this, backgroundScope, n = 3, config = config)
        for (a in sim.nodeIds) for (b in sim.nodeIds - a) {
            sim.network.setLinkPace(a, b, FAST)
            sim.network.setLinkLatency(a, b, roundTrip / 2)
        }
        val leader = sim.awaitLeader(within = 30.seconds)
        sim.awaitCommit(1, within = 10.seconds)
        delay(500)
        val seconds = 4
        val took = List(seconds) { mutableListOf<Long>() }
        repeat(perSecond * seconds) { nth ->
            backgroundScope.launch {
                delay(nth * 1000L / perSecond)
                val start = testScheduler.currentTime
                leader.propose(ByteArray(bytes))
                took[nth / perSecond] += testScheduler.currentTime - start
            }
        }
        delay(seconds.seconds + roundTrip * 2)

        assertAll(
            { assertEquals(List(seconds) { perSecond }, took.map { it.size }, "what was committed of each second's load") },
            { assertTrue(took.last().max() < 1.5 * roundTrip.inWholeMilliseconds, "slowest commit in each second: ${took.map { it.maxOrNull() }}") },
        )
    }

    /**
     * The window grows on a slow link too, until an answer is late. Then it goes back, so a read never waits behind more than the
     * link carries in a few seconds. A window that stayed at its largest would take 10 s on this one.
     */
    @Test
    fun aReadDoesNotWaitBehindAFullWindowOnASlowLink() = raftRunTest {
        val config = RaftConfig(2.seconds, 3.seconds, 200.milliseconds, expectVirtualTime = true, random = Random(RAFT_TEST_SEED))
        val sim = raftSim(this, backgroundScope, n = 2, config = config)
        val leader = sim.awaitLeader(within = 30.seconds)
        sim.awaitCommit(1, within = 5.seconds)
        for (a in sim.nodeIds) for (b in sim.nodeIds - a) sim.network.setLinkPace(a, b, 100 * KIB)
        repeat(4096) { backgroundScope.launch { leader.propose(ByteArray(KIB)) } }

        val reads = mutableListOf<Long>()
        while (leader.commitIndex.value < 4096) {
            val start = testScheduler.currentTime
            leader.readIndex()
            reads += testScheduler.currentTime - start
            delay(100)
        }

        assertAll(
            { assertTrue(reads.size > 10, "rig: ${reads.size} reads") },
            { assertTrue(reads.max() < 4000, "the reads took $reads ms") },
        )
    }

    /** What the voter forwards fills its link to the leader, so its answers come late. Entries reach it as quickly as ever. */
    @Test
    fun aVoterWhoseWayBackIsBusyKeepsUp() = busyWayBack(entryBytes = 8 * KIB, losesSomeFirst = false)

    @Test
    fun aVoterWhoseWayBackIsBusyCatchesUpAfterALoss() = busyWayBack(entryBytes = 8 * KIB, losesSomeFirst = true)

    @Test
    fun aVoterWhoseWayBackIsBusyWithLargeEntriesCatchesUp() = busyWayBack(entryBytes = 32 * KIB, losesSomeFirst = true)

    private fun busyWayBack(entryBytes: Int, losesSomeFirst: Boolean) = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 3, config = RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED)))
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.nodes.entries.first { it.value === leader }.key
        val busy = sim.nodeIds.first { it != leaderId }
        val voter = sim.nodes.getValue(busy)
        sim.awaitCommit(1, within = 5.seconds)
        sim.network.setLinkPace(busy, leaderId, 256 * KIB)
        if (losesSomeFirst) sim.network.loses = { it.to == busy }
        repeat(20) { leader.propose(ByteArray(KIB)) }
        repeat(24) {
            backgroundScope.launch {
                while (true) if (!commits { voter.propose(ByteArray(entryBytes)) }) delay(5)
            }
        }
        delay(100)
        sim.network.loses = null

        delay(27.seconds)
        val before = leader.commitIndex.value
        delay(3.seconds)

        assertAll(
            { assertTrue(leader.commitIndex.value - before > 600 * KIB / entryBytes, "rig: the load goes on") },
            { assertTrue(leader.commitIndex.value - voter.commitIndex.value <= 2, "${leader.commitIndex.value} are committed. The voter has ${voter.commitIndex.value}") },
        )
    }

    /** All of it has to arrive within one election timeout, or the transfer is given up. */
    @Test
    fun leadershipGoesToAVoterThatLacksAMebibyte() = raftRunTest {
        val config = RaftConfig(400.milliseconds, 600.milliseconds, 50.milliseconds, expectVirtualTime = true, random = Random(RAFT_TEST_SEED))
        val sim = raftSim(this, backgroundScope, n = 3, config = config)
        for (a in sim.nodeIds) for (b in sim.nodeIds - a) sim.network.setLinkLatency(a, b, 25.milliseconds)
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.nodes.entries.first { it.value === leader }.key
        val next = sim.nodeIds.first { it != leaderId }
        sim.awaitCommit(1, within = 5.seconds)
        sim.network.loses = { (it.message as? RaftMessage.AppendEntries)?.entries.orEmpty().isNotEmpty() && it.to == next }
        repeat(1024) { backgroundScope.launch { leader.propose(ByteArray(KIB)) } }
        delay(1500)
        sim.network.loses = null

        leader.transferLeadership(next)

        sim.awaitRole(next, RaftRole.Leader, within = 5.seconds)
    }

    /** Whether [propose] went through. */
    private suspend fun commits(propose: suspend () -> Unit): Boolean = try {
        propose()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}
