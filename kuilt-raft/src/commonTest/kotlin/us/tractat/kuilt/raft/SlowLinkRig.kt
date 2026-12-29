@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val KIB = 1024

/** The slowest pace that a link promises with both ends sending, in bytes a second: 64 KiB in each 10 s. */
internal const val SLOWEST = 64 * KIB / 10

/** Long enough for what a repeat would have put on the link behind the last entry to arrive, and be seen. */
internal val REST_OF_THE_LINK = 30.seconds

/** Timings for a slow link: two heartbeats and more within the shortest election timeout. */
internal fun patient(heartbeat: Duration = 2.seconds) = RaftConfig(
    electionTimeoutMin = 5.seconds,
    electionTimeoutMax = 8.seconds,
    heartbeatInterval = heartbeat,
    expectVirtualTime = true,
    random = Random(RAFT_TEST_SEED),
)

internal fun TestScope.slowGroup(config: RaftConfig, maxPayloadBytes: Int? = null, n: Int = 2) =
    raftSim(this, backgroundScope, n = n, config = config, maxPayloadBytes = maxPayloadBytes)

internal fun RaftSimulation.idOf(node: RaftNode) = nodes.entries.first { it.value === node }.key

/** Every link to and from [node] at [pace], by default the slowest that a link promises. */
internal fun RaftSimulation.slowLinkTo(node: NodeId, pace: Int = SLOWEST) = nodeIds.filter { it != node }.forEach {
    network.setLinkPace(it, node, pace)
    network.setLinkPace(node, it, pace)
}

/** Gives the nodes [on] a log of term 1. Call it before anything suspends: the nodes read their storage when they first run. */
internal suspend fun fill(sim: RaftSimulation, entries: Int, bytes: Int, on: List<NodeId>, sizeOf: (Long) -> Int = { bytes }) {
    val log = (1L..entries).map { LogEntry(it, term = 1L, command = ByteArray(sizeOf(it)) { _ -> it.toByte() }) }
    sim.nodeIds.forEach { sim.storages.getValue(it).saveTerm(1L) }
    on.forEach { sim.storages.getValue(it).appendEntries(log) }
}

/** Every node that became the leader, in order. */
internal fun TestScope.leadersOf(sim: RaftSimulation): List<NodeId> {
    val leaders = mutableListOf<NodeId>()
    sim.nodes.forEach { (id, node) ->
        backgroundScope.launch { node.role.collect { if (it is RaftRole.Leader) leaders += id } }
    }
    return leaders
}
