@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.raft.internal.ForwardOutcome
import us.tractat.kuilt.raft.internal.RaftEngine
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a node does whose log holds an entry that its kuilt is too old to read (#4572). It keeps the entry and passes it on, gives its app nothing
 * from there on, and takes no more proposals from it.
 *
 * `v1` and `v2` run a newer kuilt, made up here, which writes entries that need 1. `v3` runs this one, which reads up to 0.
 */
class TooOldForItsLogTest {
    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")
    private val three = ClusterConfig(setOf(v1, v2, v3))

    @Test
    fun itsAppGetsNothingFromTheFirstSuchEntryOn() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val a = leader.propose(bytes("a"))
        val x = leader.proposeNeeding(1, bytes("X"))
        leader.propose(bytes("b"))
        val y = leader.proposeNeeding(1, bytes("Y"))
        sim.awaitCommit(y.index, on = setOf(v1, v2))
        sim.awaitTheLogOf(v3, y.index)
        delay(20)

        val old = sim.nodes.getValue(v3)
        val replayed = replay(old)
        assertAll(
            { assertEquals("aXbY", sim.applied(v1), "the newer ones read all of it") },
            { assertFalse(sim.nodes.getValue(v1).needsUpdate.value) },
            { assertEquals("a", sim.applied(v3)) },
            { assertEquals(a.index, old.commitIndex.value) },
            { assertEquals("a", replayed.text()) },
            { assertTrue(old.needsUpdate.value) },
        )
        assertEquals(listOf(0, 1, 0, 1), sim.storages.getValue(v3).entries(a.index).filter { !it.isNoOp }.map { it.needs }, "it keeps all of them")
        assertEquals(x, sim.storages.getValue(v3).entries(x.index).first())
        sim.checkInvariants()
    }

    @Test
    fun soItIsAfterARestart() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val a = leader.propose(bytes("a"))
        leader.proposeNeeding(1, bytes("X"))
        val b = leader.propose(bytes("b"))
        sim.awaitTheLogOf(v3, b.index)

        sim.crash(v3)
        sim.restart(v3)
        testScheduler.runCurrent()
        assertTrue(sim.nodes.getValue(v3).needsUpdate.value, "it says so before it has heard from anybody")
        val c = leader.propose(bytes("c"))
        sim.awaitTheLogOf(v3, c.index)
        delay(20)

        assertEquals("a", sim.applied(v3))
        assertEquals(a.index, sim.nodes.getValue(v3).commitIndex.value)
        assertTrue(sim.nodes.getValue(v3).needsUpdate.value)
        sim.checkInvariants()
    }

    /** An update is a restart with a newer kuilt. The node has kept everything, so its app gets it now. */
    @Test
    fun anUpdatedNodeGivesItsAppAllOfIt() = raftRunTest {
        val newer = mutableSetOf(v1, v2)
        val sim = mixed(newer)
        val leader = sim.newerLeader()
        leader.propose(bytes("a"))
        leader.proposeNeeding(1, bytes("X"))
        val b = leader.propose(bytes("b"))
        sim.awaitTheLogOf(v3, b.index)

        sim.crash(v3)
        newer += v3
        sim.restart(v3)
        sim.awaitCommit(b.index, on = setOf(v3))

        assertEquals("aXb", sim.applied(v3))
        assertFalse(sim.nodes.getValue(v3).needsUpdate.value)
    }

    @Test
    fun itCanReadItsLogAgainOnceAnotherLeaderDropsTheEntry() = raftRunTest {
        val sim = alone()
        val old = sim.nodes.getValue(v3)
        sim.deliverAppendEntries(to = v3, from = v1, term = 5, entries = listOf(entry(1), entry(2, needs = 1)), leaderCommit = 1)
        sim.settle()
        assertTrue(old.needsUpdate.value, "an entry that is not committed yet counts too")
        assertEquals(1L, old.commitIndex.value)

        sim.deliverAppendEntries(to = v3, from = v2, term = 6, prevLogIndex = 1, prevLogTerm = 1, entries = listOf(entry(2, term = 6)), leaderCommit = 2)
        sim.settle()

        assertFalse(old.needsUpdate.value)
        assertEquals(2L, old.commitIndex.value)
        assertEquals(listOf(1L, 2L), replay(old).filterIsInstance<Committed.Entry>().map { it.entry.index })
    }

    @Test
    fun itsAppGetsNothingOfASnapshotThatItCannotRead() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val a = leader.propose(bytes("a"))
        sim.awaitCommit(a.index)
        val old = sim.nodes.getValue(v3)
        sim.partitionOff(v3)
        leader.proposeNeeding(1, bytes("X"))
        val b = leader.propose(bytes("b"))
        sim.compact(leader, b.index)
        leader.propose(bytes("c"))
        val installs = sim.collectInstalls(v3)
        sim.settle()
        sim.heal()
        val stored = sim.storages.getValue(v3)
        sim.awaitStored("v3 has the snapshot") { stored.loadSnapshot()?.meta?.lastIncludedIndex == b.index }
        val d = sim.proposeOnLeader(bytes("d"), among = setOf(v1, v2))
        sim.awaitTheLogOf(v3, d.index)
        delay(20)

        assertEquals(1, stored.loadSnapshot()?.meta?.needs)
        val replayed = replay(old)
        assertAll(
            { assertTrue(old.needsUpdate.value) },
            { assertEquals("a", sim.applied(v3)) },
            { assertEquals(a.index, old.commitIndex.value) },
            { assertEquals(emptyList<Committed>(), installs) },
            { assertEquals(emptyList<Committed>(), replayed) },
        )

        sim.crash(v3)
        sim.restart(v3)
        sim.awaitTrue("v3 has read its storage") { sim.nodes.getValue(v3).needsUpdate.value }
        sim.awaitTheLogOf(v3, sim.proposeOnLeader(bytes("e"), among = setOf(v1, v2)).index)
        delay(20)
        val again = sim.nodes.getValue(v3)
        val replayedAgain = replay(again)
        assertAll(
            { assertEquals("", sim.applied(v3)) },
            { assertEquals(0L, again.commitIndex.value) },
            { assertEquals(emptyList<Committed>(), replayedAgain) },
        )
        sim.checkInvariants()
    }

    /** The voters are not the app's. A node that did not take them from the snapshot could end up on its own. */
    @Test
    fun itTakesTheVotersFromSuchASnapshot() = raftRunTest {
        val sim = alone()
        val four = ClusterConfig(setOf(v1, v2, v3, NodeId("v4")))
        sim.deliverInstallSnapshot(
            to = v3, from = v1, term = 5, lastIncludedIndex = 7, lastIncludedTerm = 4, config = ConfigPayload(old = null, new = four), needs = 1,
        )
        sim.settle()

        assertEquals(four, sim.nodes.getValue(v3).membership.value)
        assertTrue(sim.nodes.getValue(v3).needsUpdate.value)
    }

    @Test
    fun aSnapshotNeedsWhatItsEntriesNeed() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val stored = sim.storages.getValue(sim.idOf(leader))
        val a = leader.propose(bytes("a"))
        sim.compact(leader, a.index)
        assertEquals(0, stored.loadSnapshot()?.meta?.needs)
        val x = leader.proposeNeeding(1, bytes("X"))
        sim.compact(leader, x.index)
        assertEquals(1, stored.loadSnapshot()?.meta?.needs)
        val b = leader.propose(bytes("b"))
        sim.compact(leader, b.index)
        assertEquals(1, stored.loadSnapshot()?.meta?.needs, "X is in this one as well")
    }

    /** Its app was not given `X`. So a snapshot of its own that says it goes past `X` would lose it. */
    @Test
    fun itsAppCannotCompactTheEntryAway() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val a = leader.propose(bytes("a"))
        val x = leader.proposeNeeding(1, bytes("X"))
        val b = leader.propose(bytes("b"))
        sim.awaitTheLogOf(v3, b.index)
        delay(20)
        val old = sim.nodes.getValue(v3)

        for (tooFar in listOf(x.index, b.index)) {
            old.snapshots.value = Snapshot(tooFar, bytes("?"))
            delay(5)
            assertEquals(0L, old.compactionFloor.value, "a snapshot through $tooFar")
        }
        sim.compact(old, a.index)
        assertEquals(1, sim.storages.getValue(v3).entries().first { it.index == x.index }.needs)
        assertTrue(old.needsUpdate.value)
    }

    @Test
    fun itFailsItsAppsProposalsAtOnceWhoeverLeads() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val x = leader.proposeNeeding(1, bytes("X"))
        sim.awaitTheLogOf(v3, x.index)
        sim.settle()
        val old = sim.nodes.getValue(v3)
        val last = sim.storages.getValue(v3).entries().last().index

        assertFailsWith<LogNeedsUpdateException>("a follower") { withTimeout(1.seconds) { old.propose(bytes("p")) } }
        assertFailsWith<LogNeedsUpdateException>("with a request id") { withTimeout(1.seconds) { old.propose(bytes("p"), requestId = 7) } }
        sim.partitionOff(v3)
        sim.crash(v3)
        sim.restart(v3)
        val back = sim.awaitNode(v3) { it.needsUpdate.value }
        assertNull(back.leader.value)
        assertFailsWith<LogNeedsUpdateException>("without a leader") { withTimeout(1.seconds) { back.propose(bytes("p")) } }
        assertEquals(last, sim.storages.getValue(v3).entries().last().index)
    }

    /** The newer ones are gone, so one of the two old ones leads. */
    @Test
    fun soItIsOnAnOldNodeThatWinsAnElection() = raftRunTest {
        val sim = mixed(newer = setOf(v1))
        val leader = sim.newerLeader()
        val x = leader.proposeNeeding(1, bytes("X"))
        sim.awaitTheLogOf(v2, x.index)
        sim.awaitTheLogOf(v3, x.index)
        val before = sim.storages.getValue(v3).term()
        sim.crash(v1)
        sim.awaitStored("a new term with an entry of its own") { sim.storages.getValue(v3).entries().last().term > before }

        for (id in listOf(v2, v3)) {
            assertFailsWith<LogNeedsUpdateException>("$id") { withTimeout(1.seconds) { sim.nodes.getValue(id).propose(bytes("p")) } }
        }
        assertEquals("", sim.applied(v2) + sim.applied(v3))
        sim.checkInvariants()
    }

    @Test
    fun soItIsOnALearner() = raftRunTest {
        val sim = mixed(boot = ClusterConfig(setOf(v1, v2), setOf(v3)))
        val leader = sim.newerLeader()
        val x = leader.proposeNeeding(1, bytes("X"))
        sim.awaitTheLogOf(v3, x.index)
        sim.settle()
        val old = sim.nodes.getValue(v3)
        assertEquals(RaftRole.Learner, old.role.value)
        assertFailsWith<LogNeedsUpdateException> { withTimeout(1.seconds) { old.propose(bytes("p")) } }
        assertEquals("", sim.applied(v3))
    }

    /** It decided on `p` before it knew. The others may have done something since that it cannot see. */
    @Test
    fun aProposalThatWaitsForALeaderFailsToo() = raftRunTest {
        val sim = alone()
        sim.network.recording = true
        val old = sim.nodes.getValue(v3)
        val waiting = async { runCatchingCancellable { withTimeout(1.seconds) { old.propose(bytes("p")) } } }
        sim.settle()
        assertFalse(waiting.isCompleted, "it waits for a leader")

        sim.deliverAppendEntries(to = v3, from = v1, term = 5, entries = listOf(entry(1, needs = 1)))

        assertIs<LogNeedsUpdateException>(waiting.await().exceptionOrNull())
        assertEquals(emptyList(), sim.network.sent.filter { it.message is RaftMessage.Forward }, "and it is sent to nobody")
    }

    /** `p` is with the leader already, so only the leader's answer says what became of it. */
    /** The two ways on from there. If one of them left out what the command needs, every old app would be given it. */
    @Test
    fun aProposalThatWaitedForALeaderIsForwardedWithWhatItNeeds() = raftRunTest {
        val sim = mixed(newer = setOf(v1, v2, v3))
        sim.crash(v2)
        sim.crash(v3)
        sim.settle()
        sim.network.recording = true
        val x = async { sim.nodes.getValue(v1).proposeNeeding(1, bytes("X")) }
        sim.settle()
        assertFalse(x.isCompleted, "rig: it waits")
        fun forwards() = sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.Forward>()
        assertEquals(emptyList(), forwards(), "rig: for a leader")

        sim.deliverAppendEntries(to = v1, from = v2, term = 50)
        sim.settle()

        assertEquals(listOf(1), forwards().map { it.needs })
        x.cancel()
    }

    @Test
    fun aProposalThatWaitedForItsOwnNodeToLeadIsWrittenWithWhatItNeeds() = raftRunTest {
        val sim = mixed(boot = ClusterConfig(setOf(v1)))
        val only = sim.nodes.getValue(v1)
        assertFalse(only.role.value is RaftRole.Leader, "rig: it waits")

        val x = only.proposeNeeding(1, bytes("X"))

        assertEquals(1, sim.storages.getValue(v1).entries(x.index).first().needs)
    }

    @Test
    fun aProposalThatIsWithTheLeaderWaitsForItsAnswer() = raftRunTest {
        val sim = alone()
        val old = sim.nodes.getValue(v3)
        sim.deliverAppendEntries(to = v3, from = v1, term = 5)
        sim.settle()
        sim.network.recording = true
        val sent = async { runCatchingCancellable { withTimeout(1.seconds) { old.propose(bytes("p")) } } }
        sim.settle()
        val forward = sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.Forward>().single()

        sim.deliverAppendEntries(to = v3, from = v1, term = 5, entries = listOf(entry(1, needs = 1)))
        sim.settle()
        assertTrue(old.needsUpdate.value)
        assertFalse(sent.isCompleted)

        sim.deliverForwardResponse(to = v3, from = v1, forward.clientRequestId, ForwardOutcome.Committed(2, 5))
        assertEquals(2L, sent.await().getOrThrow().index)
    }

    /** An old leader that took it would write an entry that every old node hands to its app. */
    @Test
    fun anOldLeaderRefusesAProposalThatItCannotRead() = raftRunTest {
        val sim = mixed(newer = setOf(v1))
        sim.awaitLeader().let { if (sim.idOf(it) == v1) it.transferLeadership(v2) }
        val leader = sim.awaitLeader(among = setOf(v2, v3))
        val before = sim.storages.getValue(sim.idOf(leader)).entries().last().index
        sim.awaitNode(v1) { it.leader.value == sim.idOf(leader) }
        sim.network.recording = true
        val newer = sim.nodes.getValue(v1)

        val refused = assertFailsWith<ForwardedProposalFailedException> { withTimeout(1.seconds) { newer.proposeNeeding(1, bytes("X")) } }
        val a = newer.propose(bytes("a"))
        sim.awaitCommit(a.index)

        val answer = sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.ForwardResponse>().first()
        assertAll(
            { assertEquals(0, answer.knows) },
            { assertTrue("reads up to 0" in refused.message.orEmpty(), refused.message) },
            { assertEquals(before + 1, a.index, "X was not written") },
            { assertEquals("a", sim.applied(v3)) },
        )
    }

    @Test
    fun aNewerLeaderWritesWhatAFollowerForwardsWithWhatItNeeds() = raftRunTest {
        val sim = mixed()
        val leader = sim.newerLeader()
        val follower = sim.nodes.getValue(if (sim.idOf(leader) == v1) v2 else v1)
        sim.awaitNode(sim.idOf(follower)) { it.leader.value == sim.idOf(leader) }
        val x = follower.proposeNeeding(1, bytes("X"))
        sim.awaitTheLogOf(v3, x.index)
        assertEquals(1, x.needs)
        assertEquals(1, sim.storages.getValue(v3).entries(x.index).first().needs)
    }

    @Test
    fun itSaysInEachAnswerThatItIsTooOld() = raftRunTest {
        val sim = alone()
        sim.network.recording = true
        suspend fun answerTo(send: suspend () -> Unit): RaftMessage {
            sim.network.sent.clear()
            send()
            sim.settle()
            return sim.network.sent.map { it.message }.first { it is RaftMessage.AppendEntriesResponse || it is RaftMessage.InstallSnapshotResponse }
        }
        fun RaftMessage.tooOld() = if (this is RaftMessage.AppendEntriesResponse) tooOld else (this as RaftMessage.InstallSnapshotResponse).tooOld

        val before = answerTo { sim.deliverAppendEntries(to = v3, from = v1, term = 5, entries = listOf(entry(1))) }
        val stored = answerTo { sim.deliverAppendEntries(v3, v1, 5, prevLogIndex = 1, prevLogTerm = 1, entries = listOf(entry(2, needs = 1)), leaderCommit = 2) }
        val heartbeat = answerTo { sim.deliverAppendEntries(to = v3, from = v1, term = 5, prevLogIndex = 2, prevLogTerm = 1) }
        val gap = answerTo { sim.deliverAppendEntries(to = v3, from = v1, term = 5, prevLogIndex = 9, prevLogTerm = 5) }
        val stale = answerTo { sim.deliverAppendEntries(to = v3, from = v1, term = 4) }
        val staleChunk = answerTo { sim.deliverInstallSnapshot(to = v3, from = v1, term = 4, lastIncludedIndex = 3, lastIncludedTerm = 4) }
        val firstChunk = answerTo { sim.deliverInstallSnapshot(v3, v1, 5, lastIncludedIndex = 3, lastIncludedTerm = 5, done = false, needs = 1) }
        val haveIt = answerTo { sim.deliverInstallSnapshot(to = v3, from = v1, term = 5, lastIncludedIndex = 2, lastIncludedTerm = 1, needs = 1) }
        val installed = answerTo { sim.deliverInstallSnapshot(to = v3, from = v1, term = 5, lastIncludedIndex = 4, lastIncludedTerm = 5, needs = 1) }
        val after = answerTo { sim.deliverAppendEntries(to = v3, from = v1, term = 5, prevLogIndex = 4, prevLogTerm = 5, entries = listOf(entry(5, term = 5))) }

        assertFalse(before.tooOld())
        assertEquals(
            emptyList(),
            listOf(
                "stored" to stored, "heartbeat" to heartbeat, "gap" to gap, "stale" to stale, "staleChunk" to staleChunk,
                "firstChunk" to firstChunk, "haveIt" to haveIt, "installed" to installed, "after" to after,
            ).filterNot { it.second.tooOld() }.map { it.first },
            "the answers that do not say it",
        )
    }

    /** What an entry needs takes room in the message too. If that were not counted, the largest command would never arrive. */
    @Test
    fun aCommandLeavesRoomForWhatItNeeds() = raftRunTest {
        val budget = 1024
        val long = ClientIdentity.Durable(ClientId("c".repeat(200)), issuedThrough = 0L)
        val transport = InMemoryRaftNetwork(budget).transport(v1)
        val node = RaftEngine(
            ClusterConfig(setOf(v1)), transport, InMemoryRaftStorage(), fastRaftConfig(), backgroundScope, onMetric = null, identity = long, knows = Int.MAX_VALUE,
        )
        suspend fun reserved(needs: Int) = assertFailsWith<PayloadTooLarge> { node.proposeNeeding(needs, ByteArray(budget)) }.reservedBytes

        assertEquals("needs".length + 1 + 5, reserved(needs = Int.MAX_VALUE) - reserved(needs = 0), "the name and the number")
    }

    /** As above, for each part of a snapshot. */
    @Test
    fun aPartOfASnapshotLeavesRoomForWhatItNeeds() = raftRunTest {
        val ids = (1..3).map { NodeId("v$it".padEnd(100, 'x')) }
        val voters = ConfigPayload(old = null, new = ClusterConfig(ids.toSet()))
        suspend fun firstPart(needs: Int): Int {
            val config = fastRaftConfig()
            val sim = RaftSimulation(ids, this, backgroundScope, maxPayloadBytes = 1024) { _, transport, storage, scope ->
                RaftEngine(voters.new, transport, storage, config, scope, onMetric = null, knows = Int.MAX_VALUE)
            }
            ids.forEach { sim.crash(it) }
            sim.storages.getValue(ids[0]).saveSnapshot(SnapshotMeta(5, 1, voters, needs), ByteArray(3000))
            sim.network.recording = true
            sim.restart(ids[0])
            sim.restart(ids[1])
            fun parts() = sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.InstallSnapshot>()
            sim.awaitTrue("a part of the snapshot is sent") { parts().isNotEmpty() }
            ids.take(2).forEach { sim.crash(it) }
            assertEquals(needs, parts().first().needs)
            return parts().first().data.size
        }
        assertEquals("needs".length + 1 + 5, firstPart(needs = 0) - firstPart(needs = Int.MAX_VALUE), "the name and the number")
    }

    /** Each test here leans on [RaftSimulation.checkInvariants] for it. So the check is made to fail once for each way in which an app is given something. */
    @Test
    fun theSimulationSeesAnAppThatIsGivenTooMuch() = raftRunTest {
        val behind = Committed.Entry(entry(4))
        suspend fun seen(leak: (RaftNode) -> RaftNode, state: suspend (RaftSimulation) -> Unit): Boolean {
            val config = fastRaftConfig()
            val sim = RaftSimulation(listOf(v1, v2, v3), this, backgroundScope, knows = { 0 }) { id, transport, storage, scope ->
                val node = RaftEngine(three, transport, storage, config, scope, onMetric = null, knows = 0)
                if (id == v3) leak(node) else node
            }
            sim.crash(v1)
            sim.crash(v2)
            sim.settle()
            state(sim)
            delay(20)
            return runCatchingCancellable { sim.checkInvariants() }.exceptionOrNull()?.message.orEmpty().startsWith("given to an app")
        }
        class ByCommitted(node: RaftNode) : RaftNode by node { override val committed = node.committed.andThen(behind) }
        class ByReplay(node: RaftNode) : RaftNode by node { override fun committedFrom(fromIndex: Long) = committed.andThen(behind) }
        class ByIndex(node: RaftNode) : RaftNode by node {
            override val commitIndex = MutableStateFlow(0L).also { backgroundScope.launch { delay(10); it.value = 4L } }
        }
        val anEntry: suspend (RaftSimulation) -> Unit = {
            it.deliverAppendEntries(to = v3, from = v1, term = 5, entries = listOf(entry(1), entry(2, needs = 1), entry(3), entry(4)), leaderCommit = 4)
        }
        val aSnapshot: suspend (RaftSimulation) -> Unit = {
            it.deliverInstallSnapshot(to = v3, from = v1, term = 5, lastIncludedIndex = 3, lastIncludedTerm = 5, needs = 1)
        }
        for ((what, state) in listOf("an entry" to anEntry, "a snapshot" to aSnapshot)) {
            val results = listOf<(RaftNode) -> RaftNode>({ it }, ::ByCommitted, ::ByReplay, ::ByIndex).map { seen(it, state) }
            assertEquals(listOf(false, true, true, true), results, "behind $what: as it is, by committed, by committedFrom, by commitIndex")
        }
    }

    /** What the node gives, and [last] once the log has reached the disk. */
    private fun Flow<Committed>.andThen(last: Committed): Flow<Committed> = merge(this, flow { delay(10); emit(last) })

    /** `v3` alone is up. The test plays its leader. */
    private suspend fun TestScope.alone(): RaftSimulation {
        val sim = mixed()
        sim.crash(v1)
        sim.crash(v2)
        sim.settle()
        return sim
    }

    private fun TestScope.mixed(newer: Set<NodeId> = setOf(v1, v2), boot: ClusterConfig = three): RaftSimulation {
        val config = fastRaftConfig()
        fun knows(id: NodeId) = if (id in newer) 1 else 0
        return RaftSimulation(listOf(v1, v2, v3), this, backgroundScope, knows = ::knows) { id, transport, storage, scope ->
            RaftEngine(boot, transport, storage, config, scope, onMetric = null, knows = knows(id))
        }
    }

    private suspend fun RaftSimulation.newerLeader(): RaftNode {
        val first = awaitLeader()
        if ((first as RaftEngine).knows > 0) return first
        val newer = nodes.entries.first { (it.value as RaftEngine).knows > 0 }.key
        first.transferLeadership(newer)
        return awaitLeader(among = setOf(newer))
    }

    private suspend fun RaftNode.proposeNeeding(needs: Int, command: ByteArray) = (this as RaftEngine).proposeNeeding(needs, command)

    private fun RaftSimulation.idOf(node: RaftNode) = nodes.entries.first { it.value === node }.key

    private fun RaftSimulation.applied(id: NodeId) = appliedState(id).decodeToString()

    private suspend fun RaftSimulation.compact(node: RaftNode, through: Long) {
        awaitTrue("commit $through") { node.commitIndex.value >= through }
        node.snapshots.value = Snapshot(through, stateBytes(idOf(node), through))
        awaitTrue("compacted through $through") { node.compactionFloor.value == through }
    }

    /** Its [RaftNode.commitIndex] stops, so what it has shows on its disk. */
    private suspend fun RaftSimulation.awaitTheLogOf(id: NodeId, index: Long) =
        awaitStored("$id has the log up to $index") { (storages.getValue(id).entries().lastOrNull()?.index ?: 0L) >= index }

    private suspend fun RaftSimulation.awaitStored(what: String, cond: suspend () -> Boolean) {
        repeat(500) {
            if (cond()) return
            delay(1)
        }
        throw AssertionError(dumpState(what))
    }

    /** What [RaftNode.committedFrom] gives now. */
    private suspend fun TestScope.replay(node: RaftNode): List<Committed> {
        val seen = mutableListOf<Committed>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { node.committedFrom(1L).collect { seen += it } }
        delay(1)
        job.cancel()
        return seen
    }

    private fun List<Committed>.text() = filterIsInstance<Committed.Entry>().joinToString("") { it.entry.command.decodeToString() }

    private fun bytes(text: String) = text.encodeToByteArray()
    private fun entry(index: Long, term: Long = 1, needs: Int = 0) = LogEntry(index, term, byteArrayOf(9), needs = needs)
}
