@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.util.ExponentialBackoff
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Healthy peers behind a network that drops everything for 12 s, again and again, with 25 s of a good one between (#4572). TCP and
 * WebSocket do not watch the path, so each outage looks like a far end that has stopped reading. It must not add up: once the network
 * is good for ever, everybody is back as soon as the next dial comes.
 */
class MeshAfterOutagesTest {
    @Test
    fun votersFindEachOtherSoonAfterTwoOutages(): TestResult = votersAfter(2)

    @Test
    fun votersFindEachOtherSoonAfterThreeOutages(): TestResult = votersAfter(3)

    @Test
    fun votersFindEachOtherSoonAfterFourOutages(): TestResult = votersAfter(4)

    @Test
    fun votersFindEachOtherSoonAfterSixOutages(): TestResult = votersAfter(6)

    @Test
    fun aClientIsBackAtItsHostSoonAfterTwoOutages(): TestResult = aClientAfter(2)

    @Test
    fun aClientIsBackAtItsHostSoonAfterThreeOutages(): TestResult = aClientAfter(3)

    @Test
    fun aClientIsBackAtItsHostSoonAfterFourOutages(): TestResult = aClientAfter(4)

    @Test
    fun aClientIsBackAtItsHostSoonAfterSixOutages(): TestResult = aClientAfter(6)

    private var down = false

    /**
     * Three voters as a server cluster wires them: a mesh each for life, the lower id dials the higher, 200 ms to 30 s between dials.
     *
     * The first is the leader. **The other two say nothing to each other while they hear from it,** as in Raft. So nobody sees either of
     * them read on.
     */
    private fun votersAfter(outages: Int): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val waits = SEEDS.map { seed ->
            val meshes = List(3) { i -> testMesh("v$i", Random(seed * 10 + i)) }
            val jobs = meshes.flatMapIndexed { i, mesh ->
                listOf(if (i == 0) talk(mesh) else follow(mesh, meshes[0].selfId)) + meshes.drop(i + 1).mapIndexed { j, target ->
                    backgroundScope.launch { keepDialling(mesh, target, backOff(seed * 100 + i * 10 + j)) }
                }
            }
            backAfter(outages) { meshes.all { it.peers.value.size == 3 } }.also {
                jobs.forEach { it.cancelAndJoin() }
                meshes.forEach { it.close() }
            }
        }
        assertSoon(waits, "$outages outages")
    }

    /** A phone on a train. Its mesh ends with its one link, so only the host can keep a record of it. */
    private fun aClientAfter(outages: Int): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        assertSoon(SEEDS.map { seed -> clientAfter(outages, seed) }, "$outages outages")
    }

    private suspend fun TestScope.clientAfter(outages: Int, seed: Int): Duration {
        val host = testMesh("host", Random(seed))
        val talking = talk(host)
        val client = backgroundScope.launch {
            val backOff = backOff(seed)
            var attempt = 0
            while (true) {
                dial(host) { testMesh("client", Random(seed + 100 + attempt), endsWithItsLastPeer = true).also { it.addLink(this) } }?.let { mesh ->
                    if (host.selfId in mesh.peers.value) attempt = 0
                    val talks = talk(mesh)
                    mesh.peers.first { host.selfId !in it }
                    talks.cancelAndJoin()
                    mesh.close()
                }
                delay(backOff.delay(attempt++))
            }
        }
        return backAfter(outages) { PeerId("client") in host.peers.value }.also {
            client.cancelAndJoin()
            talking.cancelAndJoin()
            host.close()
        }
    }

    /** How long after the last outage all is well again. */
    private suspend fun TestScope.backAfter(outages: Int, isWell: () -> Boolean): Duration {
        advanceTimeBy(5.seconds)
        check(isWell()) { "it has to be well before the first outage" }
        repeat(outages) {
            if (it > 0) advanceTimeBy(25.seconds)
            down = true
            advanceTimeBy(12.seconds)
            assertTrue(!isWell(), "outage ${it + 1} was noticed")
            down = false
        }
        var waited = Duration.ZERO
        while (!isWell() && waited < 200.seconds) {
            delay(100.milliseconds)
            waited += 100.milliseconds
        }
        return waited
    }

    /**
     * Without any refusal it is 8 s to 9.7 s: what is left of the 10 s of a dial that began in the outage. The followers notice it only
     * after 2 s, and so they dial just before its end.
     */
    private fun assertSoon(waits: List<Duration>, after: String) {
        assertEquals(emptyList(), waits.filter { it > 11.seconds }, "back after $waits, with $after")
    }

    /** An app that reads all and says something twice a second. */
    private fun TestScope.talk(mesh: Mesh): Job = backgroundScope.launch {
        launch { mesh.incoming.collect {} }
        while (true) {
            runCatchingCancellable { mesh.broadcast(ByteArray(50)) }
            delay(SAYS_EVERY)
        }
    }

    /** An app that answers its leader twice a second, and turns to everybody once it has heard nothing for 2 s. */
    private fun TestScope.follow(mesh: Mesh, leader: PeerId): Job = backgroundScope.launch {
        var heardAt = testScheduler.currentTime
        launch { mesh.incoming.collect { heardAt = testScheduler.currentTime } }
        while (true) {
            runCatchingCancellable {
                if (testScheduler.currentTime - heardAt < 2_000) mesh.sendTo(leader, ByteArray(50)) else mesh.broadcast(ByteArray(50))
            }
            delay(SAYS_EVERY)
        }
    }

    private suspend fun TestScope.keepDialling(mesh: Mesh, target: Mesh, backOff: ExponentialBackoff) {
        mesh.peers.map { target.selfId in it }.distinctUntilChanged().collectLatest { present ->
            var attempt = 0
            while (!present && target.selfId !in mesh.peers.value) {
                dial(target) { mesh.addLink(this) }
                delay(backOff.delay(attempt++))
            }
        }
    }

    /** One dial of [target], with 10 s to get through. */
    private suspend fun <T : Any> TestScope.dial(target: Mesh, take: suspend Connection.() -> T): T? {
        val (near, far) = withTimeoutOrNull(10.seconds) { if (down) awaitCancellation() else connectionPair() } ?: return null
        backgroundScope.launch { runCatchingCancellable { withTimeoutOrNull(10.seconds) { target.addLink(Lossy(far)) } } }
        return runCatchingCancellable { Lossy(near).take() }.getOrNull()
    }

    private fun backOff(seed: Int) = ExponentialBackoff(200.milliseconds, 30.seconds, random = Random(seed))

    /** While the network is down, what is sent goes nowhere, and nobody is told. That holds for the end of a link too. */
    private inner class Lossy(private val raw: Connection) : Connection by raw {
        private var broken = false

        override suspend fun send(frame: ByteArray) {
            if (down) broken = true
            if (!broken) raw.send(frame)
        }

        override suspend fun close() {
            if (!down) raw.close()
        }

        override suspend fun abort() = close()
    }

    private companion object {
        val SEEDS = 1..5

        /**
         * Nearly all the work of a test here is frames while the network is good. Ten a second cost more than twice as much, and find
         * the same faults with the same seeds. It has to stay well under the 2 s after which a follower thinks that its leader is gone.
         */
        val SAYS_EVERY = 500.milliseconds
    }
}
