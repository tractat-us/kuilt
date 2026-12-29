@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Voter changes under random leader changes, crashes, partitions and compaction, on a transport whose
 * payload budget holds one or two entries, so that batches are cut nearly everywhere (#4654).
 *
 * After every step, no two nodes may have committed different entries at one index. At the end the
 * network heals, and the cluster must accept one more membership change. It can only do that once every
 * joint configuration a dead leader left behind has been finished by a later one.
 *
 * Each change goes to a random two to five of the nodes, so it can drop several voters at once, swap
 * some, and let the ack of a voter being removed commit the Joint (#4662). It never goes to one voter:
 * a node cut off with an older configuration can then refuse the only leader for good, a known trade-off
 * that `docs/raft-wedge-diagnosis-and-recovery.md` describes.
 *
 * `FollowerJointCommitTest` holds the same faults one frame at a time.
 */
class JointTransitionExplorationTest {

    private val ids = (1..5).map { NodeId("n$it") }
    private val everyone = ClusterConfig(ids.toSet())

    @Test
    fun voterChangesNeverDivergeAndAlwaysFinish() = raftRunTest {
        val total = Tally()
        for (seed in SEEDS) total += explore(seed)
        assertAll(
            { assertEquals(emptySet<String>(), total.violations, "nodes agree on every committed entry: $total") },
            { assertTrue(total.jointsCommitted > SEEDS.count(), "rig: voter changes ran: $total") },
            { assertTrue(total.leaderTerms > SEEDS.count() * 2, "rig: leadership changed hands: $total") },
            { assertTrue(total.followersAheadOfTheSimple > 0, "rig: followers committed a Joint before holding its Simple: $total") },
        )
    }

    private suspend fun TestScope.explore(seed: Int): Tally {
        val random = Random(seed)
        val config = fastRaftConfig().copy(random = Random(seed))
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val sim = RaftSimulation(ids, this, scope, maxPayloadBytes = BUDGET) { _, transport, storage, nodeScope ->
            nodeScope.raftNode(everyone, transport, storage, config)
        }
        for (from in ids) for (to in ids) {
            if (from != to) sim.network.setLinkLatency(from, to, random.nextInt(1, 4).milliseconds)
        }
        val tally = Tally()
        val ledger = mutableMapOf<Long, LogEntry>()
        val leaderTerms = mutableSetOf<Long>()
        sim.awaitLeader()
        repeat(STEPS) { step ->
            sim.act(random, scope, step)
            repeat(random.nextInt(1, 20)) {
                delay(1.milliseconds)
                sim.check(ledger, leaderTerms, tally)
            }
        }
        sim.heal()
        ids.filter { it !in sim.nodes }.forEach { sim.restart(it) }
        sim.settleOn(everyone, seed)
        sim.check(ledger, leaderTerms, tally)
        ids.forEach { sim.crash(it) }
        scope.coroutineContext.job.cancel()
        tally.jointsCommitted = ledger.values.count { it.config?.old != null }
        tally.leaderTerms = leaderTerms.size
        return tally
    }

    private suspend fun RaftSimulation.act(random: Random, scope: CoroutineScope, step: Int) {
        val down = ids.filter { it !in nodes }
        when (random.nextInt(12)) {
            0 -> {
                heal()
                val side = ids.shuffled(random).take(random.nextInt(1, 3)).toSet()
                partition(side, ids.toSet() - side)
            }
            1, 2 -> heal()
            3 -> if (down.size < 2) crash((ids - down.toSet()).random(random))
            4, 5 -> down.forEach { restart(it) }
            6 -> nodes.values.forEach { node ->
                val through = node.commitIndex.value
                if (through > 0L && random.nextBoolean()) node.snapshots.value = Snapshot(through, byteArrayOf(1))
            }
            7, 8, 9 -> {
                val target = ClusterConfig(ids.shuffled(random).take(random.nextInt(2, ids.size + 1)).toSet())
                leaders().forEach { leader ->
                    scope.launchIgnoringRefusal { leader.changeVoters(target) }
                    // Commands on the heels of the change are what sit above the Joint when it commits.
                    repeat(3) { n -> scope.launchIgnoringRefusal { leader.propose(command("$step/$n")) } }
                }
            }
            else -> leaders().forEach { leader ->
                repeat(3) { n -> scope.launchIgnoringRefusal { leader.propose(command("$step/$n")) } }
            }
        }
    }

    private suspend fun RaftSimulation.check(ledger: MutableMap<Long, LogEntry>, leaderTerms: MutableSet<Long>, tally: Tally) {
        for ((id, node) in nodes) {
            val storage = storages.getValue(id)
            val committed = node.commitIndex.value
            val log = storage.entries(1L)
            for (entry in log) {
                if (entry.index > committed) break
                val known = ledger.getOrPut(entry.index) { entry }
                if (known != entry) tally.violations += "${id.value} committed ${entry.brief()} where ${known.brief()} was committed"
            }
            if (node.role.value is RaftRole.Leader) {
                leaderTerms += storage.term()
            } else {
                val last = log.lastOrNull { it.config != null }
                if (last?.config?.old != null && last.index <= committed) tally.followersAheadOfTheSimple++
            }
        }
    }

    /** Commit one last membership change, whoever ends up leading. Fails with a dump if nobody can. */
    private suspend fun RaftSimulation.settleOn(target: ClusterConfig, seed: Int) {
        repeat(SETTLE_ATTEMPTS) {
            try {
                changeMembershipOnLeader(target)
                return
            } catch (_: LeadershipLostException) {
                delay(1.milliseconds)
            }
        }
        throw AssertionError(dumpState("seed $seed never settled"))
    }

    private fun RaftSimulation.leaders() = nodes.values.filter { it.role.value is RaftRole.Leader }

    private fun LogEntry.brief() = "($index, term $term, ${if (config != null) "config" else "command or no-op"})"

    private fun command(name: String) = name.padEnd(COMMAND_BYTES).encodeToByteArray()

    private fun CoroutineScope.launchIgnoringRefusal(block: suspend () -> Unit) {
        launch {
            try {
                block()
            } catch (_: NotLeaderException) {
            } catch (_: LeadershipLostException) {
            } catch (_: MembershipChangeInProgressException) {
            } catch (_: VoterHasNotAnsweredException) {
            }
        }
    }

    private data class Tally(
        var jointsCommitted: Int = 0,
        var leaderTerms: Int = 0,
        /** Sightings of a follower whose committed prefix ends its log's configurations with a Joint. */
        var followersAheadOfTheSimple: Int = 0,
        val violations: MutableSet<String> = mutableSetOf(),
    ) {
        operator fun plusAssign(other: Tally) {
            jointsCommitted += other.jointsCommitted
            leaderTerms += other.leaderTerms
            followersAheadOfTheSimple += other.followersAheadOfTheSimple
            violations += other.violations
        }
    }

    private companion object {
        /**
         * Ten seeds that find both faults this test is for: a follower that appends for itself, and a new
         * leader that leaves a committed Joint unfinished. The ten before them find only the first.
         */
        val SEEDS = 10..19
        const val STEPS = 40
        const val BUDGET = 420
        const val COMMAND_BYTES = 90
        const val SETTLE_ATTEMPTS = 20
    }
}
