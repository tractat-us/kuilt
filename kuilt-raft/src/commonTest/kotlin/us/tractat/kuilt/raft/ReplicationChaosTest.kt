@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val FAST = 12_500_000

/**
 * What the leader sends stays right through losses, slow and stopped links, partitions, restarts, compaction and transfers
 * (#4833). Each run is made from its seed alone, so a failure names the seed that brings it back.
 *
 * At every commit: each node has one command for each index and no gap, and a majority holds what is committed. After the
 * trouble one voter's way back stays slow. Then everybody still gets everything, and the leader comes to rest.
 *
 * The membership stays as it is. That has its own chaos test in [ChaosTest]. A run takes a native test seconds, so there are
 * few here, and more on the JVM.
 */
class ReplicationChaosTest {
    /** As a `Seam` carries them: what arrives, arrives once and in its order. */
    @Test
    fun aLinkThatLosesMessages() = chaosRuns(1..2, keepsOrder = true)

    /** More than a `Seam` may do, but for a link that is replaced. */
    @Test
    fun aLinkThatAlsoRepeatsMessagesAndMixesThemUp() = chaosRuns(3..4, keepsOrder = false)
}

/** One run for each of the [seeds]. */
internal fun chaosRuns(seeds: IntRange, keepsOrder: Boolean) = raftRunTest {
    val saw = seeds.map { ChaosRun(this, it, keepsOrder).go() }
    val runs = seeds.count()
    assertAll(
        { assertEquals(runs, saw.size, "runs") },
        { assertTrue(saw.sumOf { it.commits } > 100 * runs, "rig: ${saw.sumOf { it.commits }} commits") },
        { assertTrue(saw.sumOf { it.lost } > 100 * runs, "rig: ${saw.sumOf { it.lost }} messages lost") },
        { assertTrue(saw.sumOf { it.restarts } > runs / 2, "rig: ${saw.sumOf { it.restarts }} restarts") },
        { assertTrue(saw.all { it.installs > 0 }, "rig: snapshots installed in each run: ${saw.map { it.installs }}") },
    )
}

/** What happened in one run, which shows that there was trouble. */
private class Counts(var commits: Int = 0, var lost: Int = 0, var restarts: Int = 0, var installs: Int = 0)

private class ChaosRun(private val test: TestScope, private val seed: Int, private val keepsOrder: Boolean) {
    private val random = Random(seed)
    private val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext[Job]))
    private val size = if (random.nextInt(4) == 0) 5 else 3
    private val sim = raftSim(
        test,
        scope,
        n = size,
        config = RaftConfig(expectVirtualTime = true, random = Random(seed * 31L + 7)),
        maxPayloadBytes = if (random.nextInt(5) == 0) 8 * 1024 else null,
    )
    private val ids = sim.nodeIds
    private val chosen = mutableMapOf<Long, LogEntry>()
    private val problems = mutableListOf<String>()
    private val down = mutableSetOf<NodeId>()
    private val stopped = mutableSetOf<Pair<NodeId, NodeId>>()
    private var proposals = 0

    private var losses = 0.0
    private var repeats = 0.0
    private var delays = 0.0

    private val counts = Counts()

    suspend fun go(): Counts {
        ids.forEach(::watch)
        oneNeedsASnapshot()
        sim.network.loses = ::loses
        val load = scope.launch { propose() }
        val end = test.testScheduler.currentTime + 6000
        while (test.testScheduler.currentTime < end) {
            delay(random.nextLong(20, 400))
            something()
        }
        load.cancel()
        comeToRest()
        scope.cancel()
        assertTrue(problems.isEmpty(), "seed $seed: ${problems.distinct().take(5)}")
        return counts
    }

    /** So that no run depends on its seed for one. It gets the snapshot in the trouble that follows. */
    private suspend fun oneNeedsASnapshot() {
        val leader = sim.awaitLeader(within = 30.seconds)
        val away = sim.nodes.entries.first { it.value !== leader }.key
        val others = ids.toSet() - away
        sim.awaitCommit(1, within = 5.seconds)
        sim.partitionOff(away)
        val last = List(5) { sim.proposeOnLeader(command(), among = others, within = 30.seconds) }.last().index
        sim.awaitCommit(last, on = others, within = 30.seconds)
        others.forEach { sim.nodes.getValue(it).snapshots.value = Snapshot(last, ByteArray(20_000)) }
        sim.awaitTrue("the others dropped their entries") { others.all { sim.nodes.getValue(it).compactionFloor.value == last } }
        sim.heal()
    }

    private suspend fun propose() {
        while (true) {
            delay(random.nextLong(1, 40))
            val node = (if (random.nextInt(4) == 0) sim.nodes.values.randomOrNull(random) else sim.leader()) ?: continue
            repeat(if (random.nextInt(10) == 0) 60 else 1) {
                val command = command()
                scope.launch { quietly { node.propose(command) } }
            }
        }
    }

    /** Most are small. Some are near a batch, and a few larger than the smallest window. No two are the same. */
    private fun command(): ByteArray {
        val bytes = when (random.nextInt(40)) {
            0 -> if (sim.network.maxPayloadBytes == null) 90_000 else 5000
            in 1..8 -> 3000
            else -> random.nextInt(8, 700)
        }
        val nth = ++proposals
        return ByteArray(bytes).also { for (i in 0..2) it[i] = (nth shr 8 * i).toByte() }
    }

    private fun something() {
        losses = listOf(0.0, 0.02, 0.1, 0.4).random(random)
        if (!keepsOrder) {
            repeats = listOf(0.0, 0.1).random(random)
            delays = listOf(0.0, 0.05, 0.3).random(random)
        }
        when (random.nextInt(12)) {
            0, 1 -> ids.shuffled(random).take(random.nextInt(1, size)).toSet().let { sim.partition(it, ids.toSet() - it) }
            2, 3 -> sim.heal()
            4 -> if (down.size < (size - 1) / 2) (ids - down).random(random).let { sim.crash(it); down += it }
            5, 6 -> everybodyUp()
            7 -> sim.nodes.values.randomOrNull(random)?.let(::compact)
            8 -> sim.leader()?.let { leader -> ids.random(random).let { to -> scope.launch { quietly { leader.transferLeadership(to) } } } }
            9 -> stopsReadingForAWhile(link())
            else -> link().let { (from, to) -> sim.network.setLinkPace(from, to, listOf(20_000, 100_000, FAST).random(random), window = 4096) }
        }
    }

    private fun link(): Pair<NodeId, NodeId> = ids.random(random).let { from -> from to (ids - from).random(random) }

    private fun compact(node: RaftNode) {
        val through = node.commitIndex.value
        if (through > 3) node.snapshots.value = Snapshot(through - random.nextLong(0, 3), ByteArray(random.nextInt(1, 40_000)))
    }

    private fun stopsReadingForAWhile(link: Pair<NodeId, NodeId>) {
        if (!stopped.add(link)) return
        sim.network.stopReading(link.first, link.second)
        scope.launch {
            delay(random.nextLong(20, 600))
            sim.network.resume(link.first, link.second)
            stopped -= link
        }
    }

    private fun everybodyUp() = down.toList().forEach {
        sim.restart(it)
        watch(it)
        counts.restarts++
        down -= it
    }

    private fun loses(message: InMemoryRaftNetwork.Sent): Boolean {
        if (random.nextDouble() < losses) return true.also { counts.lost++ }
        if (random.nextDouble() < repeats) comesLater(message)
        return (random.nextDouble() < delays).also { if (it) comesLater(message) }
    }

    private fun comesLater(message: InMemoryRaftNetwork.Sent) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(message.message)
        scope.launch {
            delay(random.nextLong(1, 300))
            sim.network.deliver(message.from, message.to, bytes)
        }
    }

    private fun watch(id: NodeId) {
        val node = sim.nodes.getValue(id)
        var last = 0L
        scope.launch {
            node.committed.collect {
                val index = when (it) {
                    is Committed.Entry -> it.entry.index
                    is Committed.Internal -> it.index
                    is Committed.Install -> it.snapshot.throughIndex.also { counts.installs++ }
                }
                val follows = if (it is Committed.Install) index >= last else last == 0L || index == last + 1
                if (!follows) problems += "$id went from $last to $index"
                last = index
                counts.commits++
                if (it is Committed.Entry) checkCommitted(id, it.entry)
            }
        }
    }

    private suspend fun checkCommitted(id: NodeId, entry: LogEntry) {
        val first = chosen.getOrPut(entry.index) { entry }
        if (!first.sameAs(entry)) problems += "$id has another command at ${entry.index}"
        if (first !== entry) return
        val holders = sim.storages.values.count { stored ->
            (stored.loadSnapshot()?.meta?.lastIncludedIndex ?: 0L) >= entry.index ||
                stored.entries(entry.index).firstOrNull()?.let { it.index == entry.index && it.sameAs(entry) } == true
        }
        if (holders <= size / 2) problems += "$id committed ${entry.index}, which $holders of $size hold"
    }

    private fun LogEntry.sameAs(other: LogEntry): Boolean = term == other.term && command.contentEquals(other.command)

    /** One voter lacks something, and its answers go slowly from then on. */
    private suspend fun comeToRest() {
        sim.network.loses = null
        sim.heal()
        everybodyUp()
        for (from in ids) for (to in ids - from) sim.network.setLinkPace(from, to, FAST)
        delay(6.seconds)   // the largest entry takes most of that on the slowest link
        sim.awaitLeader(within = 60.seconds)
        val leader = sim.nodes.entries.first { it.value.role.value is RaftRole.Leader }.key
        val slow = (ids - leader).random(random)
        sim.partitionOff(slow)
        repeat(10) { sim.proposeOnLeader(command(), among = ids.toSet() - slow, within = 60.seconds) }
        (ids - slow).forEach { sim.network.setLinkPace(slow, it, bytesPerSecond = random.nextInt(300, 1000), window = 1) }
        sim.heal()
        val last = sim.proposeOnLeader(byteArrayOf(9, 9, 9, 9), among = ids.toSet() - slow, within = 60.seconds).index
        try {
            sim.awaitCommit(last, within = 60.seconds)
        } catch (stuck: AssertionError) {
            throw AssertionError("seed $seed: ${stuck.message}")
        }
        delay(2.seconds)
        sim.network.recording = true
        delay(500)
        val again = sim.network.sent.count { (_, _, m) -> m is RaftMessage.InstallSnapshot || m is RaftMessage.AppendEntries && m.entries.isNotEmpty() }
        if (again > 0) problems += "the leader does not come to rest: $again messages with entries in 500 ms"
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }
}
