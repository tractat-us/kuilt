@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Three healthy voters behind a network that drops everything for 12 s, again and again, with 25 s of a good one between (#4572). They are
 * wired by the real [assembleVoterMesh], with its supervisors and Raft, and the default times of `voterMeshOverWebSockets`.
 *
 * Nobody watches the path, so each outage looks like a far end that has stopped reading. It must not add up. `MeshAfterOutagesTest` in
 * `:kuilt-core` has more kinds of peer and more outages.
 */
class VoterMeshOutagesTest {
    @Test
    fun theVotersAreBackSoonAfterThreeOutages(): TestResult = votersAreBackSoonAfter(3)

    @Test
    fun theVotersAreBackSoonAfterSixOutages(): TestResult = votersAreBackSoonAfter(6)

    private fun votersAreBackSoonAfter(outages: Int): TestResult = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val runs = (1L..3L).map { seed -> run(outages, seed) }
        assertAll(
            // What is left of a dial's 10 s that began in the outage is 8 s.
            { assertEquals(emptyList(), runs.filter { it.allLinks > 10.seconds }, "every link is back") },
            { assertEquals(emptyList(), runs.filter { it.leader > 15.seconds }, "there is one leader again, and all follow it") },
        )
    }

    /** How long after the last outage all is well again. */
    private data class Back(val allLinks: Duration, val leader: Duration)

    private suspend fun TestScope.run(outages: Int, seed: Long): Back {
        val network = Lossy()
        val mesh = backgroundScope.assembleVoterMesh(
            voters = VOTERS,
            sourceOf = network::sourceOf,
            dial = network::dial,
            dispatcher = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource),
            raftConfig = RaftConfig(1.seconds, 2.seconds, 200.milliseconds, expectVirtualTime = true, random = Random(seed)),
            random = Random(seed + 100),
            handshakeTimeout = 10.seconds,
            dialTimeout = 10.seconds,
            formationTimeout = 30.seconds,
            backoffBase = 200.milliseconds,
            backoffCap = 30.seconds,
        )
        val seams = checkNotNull(mesh.voterSeams).values
        advanceTimeBy(5.seconds)
        repeat(outages) {
            if (it > 0) advanceTimeBy(25.seconds)
            network.isDown = true
            advanceTimeBy(12.seconds)
            assertTrue(seams.all { seam -> seam.peers.value.size == 1 }, "rig: outage ${it + 1} was noticed")
            network.isDown = false
        }
        val from = testScheduler.currentTime
        fun passed() = (testScheduler.currentTime - from).milliseconds
        while (seams.any { it.peers.value.size < VOTERS.size } && passed() < LIMIT) delay(100.milliseconds)
        val allLinks = passed()
        while (!mesh.agreesOnALeader() && passed() < LIMIT) delay(100.milliseconds)
        return Back(allLinks, passed()).also { mesh.close() }
    }

    private fun VoterMesh.agreesOnALeader(): Boolean {
        val leader = voterNodes.entries.singleOrNull { it.value.role.value is RaftRole.Leader }?.key ?: return false
        return voterNodes.values.all { it.leader.value == leader }
    }

    private class Lossy : InMemoryVoterFabric(VOTERS) {
        var isDown = false

        /** While the network is down a dial hangs until its caller gives up. */
        override suspend fun openLink(edge: VoterEdge): Pair<Connection, Connection> {
            if (isDown) awaitCancellation()
            val (one, other) = super.openLink(edge)
            return End(one) to End(other)
        }

        /** What is sent goes nowhere, and nobody is told. That holds for the end of a link too. */
        private inner class End(private val raw: Connection) : Connection by raw {
            private var broken = false

            override suspend fun send(frame: ByteArray) {
                if (isDown) broken = true
                if (!broken) raw.send(frame)
            }

            override suspend fun close() {
                if (!isDown) raw.close()
            }

            override suspend fun abort() = close()
        }
    }

    private companion object {
        val VOTERS = listOf("v1", "v2", "v3").map(::NodeId)
        val LIMIT = 200.seconds
    }
}
