@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A transport that breaks what [RaftTransport.sendTo] asks for: what carries data takes longer than a heartbeat, so later
 * heartbeats overtake it. The leader takes each copy for lost and sends another. The answer to any copy has to bring it on.
 */
class MessagesOutOfOrderTest {
    @Test
    fun heartbeatsOvertakeEachChunkOfASnapshot() = raftRunTest { bringsUpToDate(snapshot = true, takes = 60.milliseconds) }

    @Test
    fun severalHeartbeatsOvertakeEachChunkOfASnapshot() = raftRunTest { bringsUpToDate(snapshot = true, takes = 120.milliseconds) }

    @Test
    fun heartbeatsOvertakeEachBatchOfEntries() = raftRunTest { bringsUpToDate(snapshot = false, takes = 80.milliseconds) }

    @Test
    fun severalHeartbeatsOvertakeEachBatchOfEntries() = raftRunTest { bringsUpToDate(snapshot = false, takes = 120.milliseconds) }

    /** One of three voters missed 96 KiB. Then all that carries some of it [takes] so long, and nothing else is slow. */
    private suspend fun TestScope.bringsUpToDate(snapshot: Boolean, takes: Duration) {
        val config = RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED))
        val sim = raftSim(this, backgroundScope, n = 3, config = config)
        val late = sim.nodeIds.last()
        val others = sim.nodeIds - late
        sim.partitionOff(late)
        fill(sim, entries = 96, bytes = KIB, on = others)
        val leader = sim.awaitLeader(among = others.toSet(), within = 30.seconds)
        sim.awaitCommit(97, on = others, within = 30.seconds)
        if (snapshot) {
            leader.snapshots.value = Snapshot(96L, sim.stateBytes(sim.idOf(leader), 96L))
            sim.awaitTrue("the snapshot is stored") { leader.compactionFloor.value == 96L }
        }
        var overtaken = 0
        sim.network.loses = { (from, to, m) ->
            val carries = m is RaftMessage.InstallSnapshot || m is RaftMessage.AppendEntries && m.entries.isNotEmpty()
            val isLate = to == late && carries
            if (isLate) {
                overtaken++
                val bytes = raftCbor.encodeToByteArray<RaftMessage>(m)
                backgroundScope.launch {
                    delay(takes)
                    sim.network.deliver(from, to, bytes)
                }
            }
            isLate
        }
        sim.heal()
        sim.awaitCommit(97, within = 5.seconds)
        assertTrue(overtaken > 5, "$overtaken messages took longer than a heartbeat")
    }
}
