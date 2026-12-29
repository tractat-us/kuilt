@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A node that reuses its storage handle after a truncate that landed and then threw can acknowledge
 * entries its disk no longer holds, and no commit ever rests on such an acknowledgement (#3011).
 *
 * [DurableStoreRaftStorage] adopts a new log in memory only once the write returns. When a truncate
 * lands and then throws, the engine dies, and a node restarted on the same handle still has the
 * dropped entries. `DurableStoreIndeterminateWriteTest` pins that gap. This suite asks what the
 * engine can do with it.
 *
 * ## Why it cannot reach a commit
 *
 * Say the truncate happened at term T.
 *
 * - **Every dropped entry is from a term below T.** The engine makes T durable before it truncates.
 *   It truncates because the leader of T holds a different entry at that index, and one leader's log
 *   agrees with every entry of its own term, so no entry of term T was among those dropped.
 * - **A leader counts copies only of entries from its own term** (§5.4.2), and the restarted node
 *   answers success only to leaders of term T or later. So a dropped entry is never itself counted.
 *   It commits only underneath a later entry that is.
 * - **Acknowledging that later entry takes an append**, and an append rewrites the whole cached log.
 *   The dropped entries are back on disk before the acknowledgement leaves.
 *
 * Votes are safe for a plainer reason: the longer cached log only makes the node refuse more
 * candidates, and term and vote are a record of their own.
 *
 * A snapshot install truncates too, and there the reused handle pairs the new snapshot with the old
 * log. That is what a crash between the two writes leaves on disk anyway. The snapshot covers
 * committed entries, so a log that disagrees with it agrees with no later leader either.
 *
 * ## What this does not cover
 *
 * Here a failed write has either landed by the time it throws or never lands. [DurableStore.write]
 * also allows one that lands **after** the caller stopped waiting. That one could overwrite a later,
 * acknowledged append, which none of the argument above rules out.
 */
class LandedTruncateReuseTest {

    private val f = NodeId("f")
    private val a = NodeId("a")
    private val b = NodeId("b")
    private val learner = NodeId("learner")

    /**
     * The trace the issue describes, one frame at a time, ending in the acknowledgement it worries
     * about: a match index above anything on the node's disk.
     *
     * `a` leads term 1 and sends `f` entries 1 to 3. `b` leads term 2 and replaces them from 2 on, and
     * that truncate lands and throws. `f` restarts on its old handle, and `a` leads term 3 with entries
     * 1 to 3 still in its log.
     */
    @Test
    fun aReplyCanAttestDroppedEntriesAndTheNextAppendPutsThemBack() = raftRunTest {
        val disk = Disk()
        val rig = Rig(this, listOf(f), ClusterConfig(voters = setOf(f, a, b)), fastRaftConfig().copy(electionTimeoutMin = 1.seconds, electionTimeoutMax = 2.seconds), mapOf(f to disk))
        val sim = rig.sim
        val old = (1L..3L).map { LogEntry(it, term = 1L, command = byteArrayOf(it.toByte())) }

        sim.deliverAppendEntries(to = f, from = a, term = 1L, entries = old)
        sim.settle()
        disk.failTruncate = 1.0
        sim.deliverAppendEntries(
            to = f, from = b, term = 2L, prevLogIndex = 1L, prevLogTerm = 1L,
            entries = listOf(LogEntry(2L, term = 2L, command = byteArrayOf())),
        )
        sim.settle()
        val diedOnTruncate = disk.dead
        val onDisk = disk.durableIndices()
        disk.failTruncate = 0.0
        rig.restart(f, reuseHandle = true)
        sim.settle()

        // A batch cut to the transport's budget can end below the leader's no-op, so a leader can send this.
        sim.deliverAppendEntries(to = f, from = a, term = 3L, prevLogIndex = 2L, prevLogTerm = 1L, entries = old.drop(2))
        sim.settle()
        val attested = rig.replies.last()
        val onDiskAtReply = disk.durableIndices()

        // The first entry that term 3's leader may count. Acknowledging it is what needs the append.
        sim.deliverAppendEntries(
            to = f, from = a, term = 3L, prevLogIndex = 3L, prevLogTerm = 1L,
            entries = listOf(LogEntry(4L, term = 3L, command = byteArrayOf(), isNoOp = true)),
        )
        sim.settle()
        val countable = rig.replies.last()

        rig.restart(f, reuseHandle = false)
        sim.settle()
        sim.deliverAppendEntries(to = f, from = a, term = 3L, prevLogIndex = 4L, prevLogTerm = 3L)
        sim.settle()

        assertAll(
            { assertTrue(diedOnTruncate, "rig: the truncate threw and stopped the node") },
            { assertEquals(listOf(1L), onDisk, "rig: and it had landed") },
            { assertEquals(3L, attested.matchIndex, "the reused handle acknowledges the dropped entries") },
            { assertEquals(listOf(1L), onDiskAtReply, "which are not on disk when it does") },
            { assertEquals(4L, countable.matchIndex, "the leader's own entry is acknowledged") },
            { assertEquals(4L, countable.durableIndex, "and by then everything up to it is on disk") },
            { assertEquals(4L, rig.replies.last().matchIndex, "so a crash after that loses nothing acknowledged") },
        )
    }

    /**
     * The same question put to whole clusters under random faults: truncates, prefix discards,
     * appends and snapshots that land and throw, reused handles, crashes, partitions, leader changes,
     * membership changes and compaction.
     *
     * Two properties, checked after every step. Nodes never commit different entries at one index, and
     * the highest committed index is **on disk** at a majority of the voters that committed it. The
     * second is the issue's question asked directly: it fails as soon as a commit counted a copy that
     * is only in a cache, without waiting for the crash that would lose it.
     *
     * Membership changes move the learner, or take one voter out and put it back. Wider voter moves can
     * stop the leader's engine for a reason that has nothing to do with this suite (#4662).
     */
    @Test
    fun noCommitRestsOnAnAcknowledgementOfDroppedEntries() = everyCommitIsOnDisk(0 until SEEDS / 2)

    /** The other half of the seeds: all of them in one test come close to its limit on Apple targets (#4703). */
    @Test
    fun noCommitRestsOnAnAcknowledgementOfDroppedEntriesInTheOtherSeeds() = everyCommitIsOnDisk(SEEDS / 2 until SEEDS)

    private fun everyCommitIsOnDisk(seeds: IntRange) = raftRunTest {
        val total = Tally()
        for (seed in seeds) total += explore(seed)
        assertAll(
            { assertEquals(emptyList(), total.violations, "every commit is on disk at a majority: $total") },
            { assertTrue(total.landedTruncates > 0, "rig: truncates landed and threw: $total") },
            { assertTrue(total.staleReuses > 0, "rig: nodes restarted on a handle ahead of its disk: $total") },
            { assertTrue(total.attestedDropped > 0, "rig: and acknowledged entries not on disk: $total") },
            { assertTrue(total.landedInstalls > 0, "rig: snapshot installs were cut short: $total") },
            { assertTrue(total.configCommits > 0, "rig: membership changes committed: $total") },
            { assertTrue(total.leaderTerms > seeds.count(), "rig: leadership changed hands: $total") },
        )
    }

    /** The control: when disks drop appends they reported as written, the same exploration reports it. */
    @Test
    fun theExplorationReportsACommitThatIsNotOnDisk() = raftRunTest {
        val found = (0 until SEEDS).firstNotNullOfOrNull { seed ->
            explore(seed, losesAppends = true).violations.firstOrNull()
        }
        assertTrue(found != null, "a disk that loses acknowledged appends must be caught")
    }

    // ── Exploration ──────────────────────────────────────────────────────────

    private suspend fun TestScope.explore(seed: Int, losesAppends: Boolean = false): Tally {
        val random = Random(seed)
        val voters = (1..5).map { NodeId("n$it") }
        val ids = voters + learner
        val everyone = ClusterConfig(voters.toSet(), setOf(learner))
        val disks = ids.associateWith { Disk(random, losesAppends) }
        val config = fastRaftConfig().copy(random = Random(seed))
        forkedAroundALandedTruncate(ids, disks)
        val rig = Rig(this, ids, everyone, config, disks, maxPayloadBytes = BUDGET, loss = Random(seed))
        rig.sim.partitionOff(ids[2])
        for (from in ids) for (to in ids) {
            if (from != to) rig.sim.network.setLinkLatency(from, to, random.nextInt(1, 6).milliseconds)
        }
        disks.values.forEach {
            it.failTruncate = 0.5
            it.failOther = 0.02
        }
        val tally = Tally()
        val ledger = mutableMapOf<Long, LogEntry>()
        val leaderTerms = mutableSetOf<Long>()
        rig.losesFramesFrom = N2_CACHED + 1L
        rig.burstAtTheFirstLeader()
        delay(OPENING)
        rig.losesFramesFrom = null
        repeat(STEPS) { step ->
            rig.act(random, step)
            delay(random.nextInt(1, 25).milliseconds)
            rig.check(everyone, ledger, tally)
            ids.filter { rig.sim.nodes[it]?.role?.value is RaftRole.Leader && !disks.getValue(it).dead }
                .forEach { leaderTerms += disks.getValue(it).handle().term() }
        }
        ids.forEach { rig.sim.crash(it) }
        rig.close()
        rig.unexpected.mapTo(tally.violations) { "a node died of $it" }
        tally.landedTruncates = disks.values.sumOf { it.landedTruncates }
        tally.landedInstalls = disks.values.sumOf { it.landedInstalls }
        tally.staleReuses = rig.staleReuses
        tally.attestedDropped = rig.replies.count { it.matchIndex > it.durableIndex }
        tally.configCommits = ledger.values.count { it.config != null }
        tally.leaderTerms = leaderTerms.size
        return tally
    }

    /**
     * Where every exploration starts, because random faults almost never arrive here: the moment after
     * the issue's truncate. `n1` led term 1 and left entries 2 to 6 on itself and 2 to 4 on `n2`, none
     * of them committed. `n3` won term 2, replaced `n2`'s entries from 2 on, and that truncate landed
     * and threw. `n2` is about to start again on its old handle, and `n1` can still win term 3.
     *
     * The delays, the tight budget and the lost frames then matter. A leader that hears two rejections
     * backs up twice, and sends entries `n2` already has, one to a frame. If the first resend is lost,
     * the one after it reaches `n2` first, and `n2` acknowledges it without a write.
     */
    private suspend fun forkedAroundALandedTruncate(ids: List<NodeId>, disks: Map<NodeId, Disk>) {
        val (n1, n2, n3) = ids
        val first = LogEntry(1L, term = 1L, command = byteArrayOf(), isNoOp = true)
        val old = (2L..6L).map { LogEntry(it, term = 1L, command = "old/$it".padEnd(COMMAND_BYTES).encodeToByteArray()) }
        disks.values.forEach { it.appendEntries(listOf(first)) }
        disks.getValue(n1).saveTermAndVotedFor(1L, n1)
        disks.getValue(n1).appendEntries(old)
        disks.getValue(n2).appendEntries(old.filter { it.index <= N2_CACHED })
        (ids - n1).forEach { disks.getValue(it).saveTermAndVotedFor(2L, n3) }
        disks.getValue(n3).appendEntries(listOf(LogEntry(2L, term = 2L, command = byteArrayOf(), isNoOp = true)))
        disks.getValue(n2).landATruncate(from = 2L)
    }

    /**
     * Propose several times at once as soon as somebody leads. Each proposal sends every follower a
     * frame, so a follower with a short log answers several rejections and the leader backs up once for
     * each: past the end of that log, into entries the follower already has.
     */
    private suspend fun Rig.burstAtTheFirstLeader() {
        repeat(OPENING_POLLS) {
            val leader = leaders().firstOrNull()?.second
            if (leader != null) {
                repeat(BURST) { n -> launchIgnoringRefusal { leader.propose("burst/$n".padEnd(COMMAND_BYTES).encodeToByteArray()) } }
                return
            }
            delay(1.milliseconds)
        }
    }

    /** One random action. Dead nodes come back often, or the cluster would soon stop. */
    private suspend fun Rig.act(random: Random, step: Int) {
        val dead = sim.nodeIds.filter { disks.getValue(it).dead }
        if (dead.isNotEmpty() && random.nextInt(3) > 0) {
            restart(dead.random(random), reuseHandle = random.nextInt(4) > 0)
            return
        }
        val ids = sim.nodeIds
        when (random.nextInt(12)) {
            0, 1 -> {
                sim.heal()
                // Half the time, cut off a leader with one follower: what it writes there is replaced later.
                val leader = leaders().map { it.first }.randomOrNull(random)?.takeIf { random.nextBoolean() }
                val side = (listOfNotNull(leader) + ids.shuffled(random)).distinct().take(random.nextInt(1, 3)).toSet()
                sim.partition(side, ids.toSet() - side)
            }
            2 -> sim.dropLink(ids.random(random), ids.random(random))
            3, 4 -> sim.heal()
            5 -> restart(ids.random(random), reuseHandle = false)
            6 -> leaders().forEach { (_, leader) ->
                val now = leader.membership.value
                val learners = if (learner in now.learners) emptySet() else setOf(learner)
                val voters = ids.toSet() - learner
                val target = when {
                    random.nextBoolean() -> ClusterConfig(now.voters, learners)
                    now.voters == voters -> ClusterConfig(voters - voters.random(random), now.learners)
                    else -> ClusterConfig(voters, now.learners)
                }
                launchIgnoringRefusal { leader.changeVoters(target) }
            }
            7 -> ids.forEach { id ->
                val node = sim.nodes[id] ?: return@forEach
                val through = node.commitIndex.value
                if (through > 0L && random.nextBoolean()) node.snapshots.value = Snapshot(through, byteArrayOf(1))
            }
            else -> leaders().forEach { (id, leader) ->
                repeat(random.nextInt(1, 4)) { n ->
                    launchIgnoringRefusal { leader.propose("$id/$step/$n".padEnd(COMMAND_BYTES).encodeToByteArray()) }
                }
            }
        }
    }

    private suspend fun Rig.check(bootstrap: ClusterConfig, ledger: MutableMap<Long, LogEntry>, tally: Tally) {
        for ((id, node) in sim.nodes) {
            val committed = node.commitIndex.value
            for (entry in disks.getValue(id).liveEntries().filter { it.index <= committed }) {
                val known = ledger.getOrPut(entry.index) { entry }
                if (known != entry) tally.violations += "$id committed $entry where $known was committed"
            }
        }
        val top = ledger.keys.maxOrNull() ?: return
        // A committed joint entry needed a majority of its new side, whichever config committed it.
        val voters = ledger.filterKeys { it <= top }.values.filter { it.config != null }.maxByOrNull { it.index }
            ?.config?.new?.voters ?: bootstrap.voters
        val holders = voters.filter { disks.getValue(it).holdsDurably(ledger.getValue(top)) }
        if (holders.size <= voters.size / 2) tally.violations += "index $top is on disk only at $holders of $voters"
    }

    private data class Tally(
        var landedTruncates: Int = 0,
        var landedInstalls: Int = 0,
        var staleReuses: Int = 0,
        var attestedDropped: Int = 0,
        var configCommits: Int = 0,
        var leaderTerms: Int = 0,
        val violations: MutableList<String> = mutableListOf(),
    ) {
        operator fun plusAssign(other: Tally) {
            landedTruncates += other.landedTruncates
            landedInstalls += other.landedInstalls
            staleReuses += other.staleReuses
            attestedDropped += other.attestedDropped
            configCommits += other.configCommits
            leaderTerms += other.leaderTerms
            violations += other.violations
        }
    }

    // ── Rig ──────────────────────────────────────────────────────────────────

    /** A success reply, with the last index on the sender's disk at the moment it was sent. */
    private class Reply(val matchIndex: Long, val durableIndex: Long)

    /** A [RaftSimulation] whose nodes keep their state on [disks] and may die of a storage failure. */
    private class Rig(
        test: TestScope,
        ids: List<NodeId>,
        bootstrap: ClusterConfig,
        config: RaftConfig,
        val disks: Map<NodeId, Disk>,
        maxPayloadBytes: Int? = null,
        private val loss: Random? = null,
    ) {
        val replies = mutableListOf<Reply>()
        val unexpected = mutableListOf<Throwable>()

        /** While set, every frame whose first entry has this index is lost, on top of the random loss. */
        var losesFramesFrom: Long? = null
        var staleReuses = 0
            private set

        /**
         * Two deaths are expected. One is the storage failure itself. The other is a refusal to start: a
         * snapshot install cut between its two writes leaves the old log above the new snapshot, and the
         * engine will not run on a log whose terms decrease. A node that will not start acknowledges nothing.
         */
        private val scope = CoroutineScope(
            test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job) +
                CoroutineExceptionHandler { _, failure ->
                    val refusedToStart = failure is CorruptDurableStateException && "terms decrease" in failure.message.orEmpty()
                    if (failure !is DiskFailure && !refusedToStart) unexpected += failure
                },
        )

        val sim = RaftSimulation(ids, test, scope, maxPayloadBytes) { id, transport, _, nodeScope ->
            nodeScope.raftNode(bootstrap, Watched(transport, disks.getValue(id)), disks.getValue(id), if (id == ids.first()) config else config.patient())
        }

        /** Twice the election timeout, so the first node usually leads first: see [forkedAroundALandedTruncate]. */
        private fun RaftConfig.patient() =
            copy(electionTimeoutMin = electionTimeoutMin * 2, electionTimeoutMax = electionTimeoutMax * 2)

        fun leaders(): List<Pair<NodeId, RaftNode>> = sim.nodes.entries
            .filter { (id, node) -> node.role.value is RaftRole.Leader && !disks.getValue(id).dead }
            .map { it.key to it.value }

        /** Start [id] again, on the handle it had or on one freshly opened from its disk. */
        suspend fun restart(id: NodeId, reuseHandle: Boolean) {
            sim.crash(id)
            val disk = disks.getValue(id)
            if (reuseHandle) {
                if ((disk.handle().entries(1L).lastOrNull()?.index ?: 0L) > disk.lastDurableIndex()) staleReuses++
            } else {
                disk.reopen()
            }
            disk.dead = false
            sim.restart(id)
        }

        fun launchIgnoringRefusal(block: suspend () -> Unit) {
            scope.launch {
                try {
                    block()
                } catch (_: NotLeaderException) {
                } catch (_: LeadershipLostException) {
                } catch (_: MembershipChangeInProgressException) {
                } catch (_: VoterHasNotAnsweredException) {
                }
            }
        }

        fun close() = scope.coroutineContext.job.cancel()

        private inner class Watched(private val inner: RaftTransport, private val disk: Disk) : RaftTransport by inner {
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                val reply = raftCbor.decodeFromByteArray(RaftMessage.serializer(), message)
                if (reply is RaftMessage.AppendEntriesResponse && reply.success) {
                    replies += Reply(reply.matchIndex, disk.lastDurableIndex())
                }
                val lost = reply is RaftMessage.AppendEntries && loss != null &&
                    (loss.nextInt(LOSE_ONE_IN) == 0 || reply.entries.firstOrNull()?.index == losesFramesFrom)
                if (!lost) inner.sendTo(peer, message)
            }
        }
    }

    private class DiskFailure : Exception("landed, then failed")

    /**
     * One node's storage: a [DurableStoreRaftStorage] handle over a store whose writes can land and
     * then throw. The store outlives the handle, as a disk outlives a process.
     */
    private class Disk(private val random: Random = Random(0), private val losesAppends: Boolean = false) : RaftStorage {
        private val store = LandThenThrowStore()
        private var open: DurableStoreRaftStorage? = null

        /** The chance that a truncate or a prefix discard lands and then throws. */
        var failTruncate = 0.0

        /** The same for any other write. */
        var failOther = 0.0

        /** A write has thrown, which stops the engine using this disk until it is restarted. */
        var dead = false
        var landedTruncates = 0
            private set

        /** Truncates of the whole log, which only a snapshot install asks for. */
        var landedInstalls = 0
            private set

        suspend fun handle(): DurableStoreRaftStorage = open ?: DurableStoreRaftStorage.open(store).also { open = it }

        suspend fun reopen() {
            open = DurableStoreRaftStorage.open(store)
        }

        /** The entries an engine reads: a snapshot install cut short can leave older ones under its snapshot. */
        suspend fun liveEntries(): List<LogEntry> =
            handle().entries((handle().loadSnapshot()?.meta?.lastIncludedIndex ?: 0L) + 1L)

        /** Truncate as the engine would, landing and then throwing, without counting it as the engine's. */
        suspend fun landATruncate(from: Long) {
            store.failure = DiskFailure()
            assertFailsWith<DiskFailure> { handle().truncateFrom(from) }
        }

        suspend fun durableIndices(): List<Long> = DurableStoreRaftStorage.open(store).entries(1L).map { it.index }

        suspend fun lastDurableIndex(): Long = DurableStoreRaftStorage.open(store).let { durable ->
            maxOf(durable.entries(1L).lastOrNull()?.index ?: 0L, durable.loadSnapshot()?.meta?.lastIncludedIndex ?: 0L)
        }

        suspend fun holdsDurably(entry: LogEntry): Boolean = DurableStoreRaftStorage.open(store).let { durable ->
            entry in durable.entries(entry.index) || (durable.loadSnapshot()?.meta?.lastIncludedIndex ?: 0L) >= entry.index
        }

        private suspend fun landing(chance: Double, write: suspend (DurableStoreRaftStorage) -> Unit) {
            val thrown = if (random.nextBoolean()) DiskFailure() else CancellationException("landed, then cancelled")
            store.failure = thrown.takeIf { random.nextDouble() < chance }
            if (store.failure != null) dead = true
            write(handle())
        }

        override suspend fun truncateFrom(index: Long) = landing(failTruncate) {
            if (dead) if (index == 0L) landedInstalls++ else landedTruncates++
            it.truncateFrom(index)
        }

        override suspend fun discardLogPrefix(throughIndex: Long) = landing(failTruncate) { it.discardLogPrefix(throughIndex) }
        override suspend fun saveSnapshot(meta: SnapshotMeta, state: ByteArray) = landing(failOther) { it.saveSnapshot(meta, state) }
        override suspend fun appendEntries(entries: List<LogEntry>) = landing(failOther) {
            store.loses = losesAppends
            it.appendEntries(entries)
            store.loses = false
        }

        override suspend fun term() = handle().term()
        override suspend fun saveTerm(term: Long) = landing(failOther) { it.saveTerm(term) }
        override suspend fun votedFor() = handle().votedFor()
        override suspend fun saveVotedFor(nodeId: NodeId?) = landing(failOther) { it.saveVotedFor(nodeId) }
        override suspend fun saveTermAndVotedFor(term: Long, votedFor: NodeId?) = landing(failOther) { it.saveTermAndVotedFor(term, votedFor) }
        override suspend fun leaderForTerm() = handle().leaderForTerm()
        override suspend fun saveLeaderForTerm(term: Long, leaderId: NodeId) = landing(failOther) { it.saveLeaderForTerm(term, leaderId) }
        override suspend fun entries(fromIndex: Long) = handle().entries(fromIndex)
        override suspend fun loadSnapshot() = handle().loadSnapshot()
    }

    private class LandThenThrowStore(private val backing: DurableStore = InMemoryDurableStore()) : DurableStore by backing {
        /** Thrown by the next write, once it has landed. */
        var failure: Exception? = null

        /** Writes report success and store nothing. */
        var loses = false

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (!loses) backing.write(key, bytes)
            failure?.let {
                failure = null
                throw it
            }
        }
    }

    private companion object {
        const val SEEDS = 12
        const val STEPS = 40

        /** Room for one [COMMAND_BYTES] entry in a frame and no more. */
        const val BUDGET = 420
        const val COMMAND_BYTES = 90
        const val OPENING_POLLS = 200
        const val BURST = 4

        /** The last entry on `n2`'s handle, though not on its disk, when an exploration starts. */
        const val N2_CACHED = 4L

        /** How long the opening loses the frames that would put those entries back at once. */
        val OPENING = 20.milliseconds
        const val LOSE_ONE_IN = 4
    }
}
