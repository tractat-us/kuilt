@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.cluster.HopOutboxes.WhenFull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftEnvelope
import us.tractat.kuilt.raft.RaftTransport
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A hop that has stopped reading holds up no other hop, and not the relay (#4735). */
class HopOutboxesTest {

    // ── the outboxes alone ───────────────────────────────────────────────────

    @Test
    fun aStoppedHopHoldsUpOnlyItselfAndThenGetsItsFramesInOrder(): TestResult = test {
        val rig = Rig(WhenFull.LoseLargest)
        val go = rig.stop("alice")
        val relay = launch {
            (1..3).forEach { rig.outboxes.send("alice", frame(it)) }
            rig.outboxes.send("bob", frame(1))
            awaitCancellation()
        }
        runCurrent()
        val whileStopped = rig.sent.toList()
        go.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(listOf("bob" to 1), whileStopped) },
            { assertEquals(listOf("bob" to 1, "alice" to 1, "alice" to 2, "alice" to 3), rig.sent) },
        )
        relay.cancel()
    }

    @Test
    fun aFullOutboxLosesItsLargestFramesAndKeepsTheSmallOnes(): TestResult = test {
        val rig = Rig(WhenFull.LoseLargest)
        val go = rig.stop("alice")
        val relay = launch {
            rig.outboxes.send("alice", frame(1))
            rig.outboxes.send("alice", frame(2))
            for (n in 3..6) rig.outboxes.send("alice", ByteArray(5) { n.toByte() })
            rig.outboxes.send("alice", frame(7))
            awaitCancellation()
        }
        runCurrent()
        go.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2, 7), rig.sent.map { it.second }, "the first was on its way, and two fit behind it")
        relay.cancel()
    }

    @Test
    fun emptyFramesHaveALimitToo(): TestResult = test {
        val rig = Rig(WhenFull.Wait)
        rig.stop("alice")
        var given = 0
        val relay = launch {
            repeat(100) {
                rig.outboxes.send("alice", ByteArray(0))
                given++
            }
        }
        runCurrent()
        assertEquals(3, given, "one on its way, and two waiting")
        relay.cancel()
    }

    @Test
    fun aFullOutboxCanKeepTheRelayWaitingAndLoseNothing(): TestResult = test {
        val rig = Rig(WhenFull.Wait)
        val go = rig.stop("alice")
        var given = 0
        val relay = launch {
            for (n in 1..5) {
                rig.outboxes.send("alice", frame(n))
                given = n
            }
            awaitCancellation()
        }
        runCurrent()
        val whileFull = given
        go.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(3, whileFull, "one on its way, and two waiting") },
            { assertEquals(listOf(1, 2, 3, 4, 5), rig.sent.map { it.second }) },
        )
        relay.cancel()
    }

    /** Whatever the limit, or a hop would never get it. */
    @Test
    fun aFrameOverTheLimitWaitsAlone(): TestResult = test {
        for (whenFull in WhenFull.entries) {
            val rig = Rig(whenFull)
            val go = rig.stop("alice")
            val relay = launch {
                rig.outboxes.send("alice", frame(1))
                rig.outboxes.send("alice", ByteArray(LIMIT * 3) { 2 })
                awaitCancellation()
            }
            runCurrent()
            go.complete(Unit)
            runCurrent()
            assertEquals(listOf(1, 2), rig.sent.map { it.second }, "$whenFull")
            relay.cancel()
        }
    }

    /** A dead link can make up a cancellation. Neither it nor a failure may end the relay, or the hop's later frames. */
    @Test
    fun aFrameThatIsRefusedLosesOnlyItself(): TestResult = test {
        for (refusal in listOf(IllegalStateException("refused"), CancellationException("made up"))) {
            val sent = mutableListOf<Int>()
            val outboxes = HopOutboxes<String>(WhenFull.LoseLargest) { _, frame ->
                if (frame.first().toInt() == 1) throw refusal
                sent += frame.first().toInt()
            }
            val relay = launch {
                (1..2).forEach { outboxes.send("alice", frame(it)) }
                awaitCancellation()
            }
            runCurrent()
            assertAll(
                { assertEquals(listOf(2), sent, "$refusal") },
                { assertTrue(relay.isActive, "$refusal") },
            )
            relay.cancel()
        }
    }

    // ── the two relays that use them ─────────────────────────────────────────

    @Test
    fun aServerGoesOnRelayingRaftWhileOneClientHasStopped(): TestResult = test {
        val loom = InMemoryLoom()
        val server = loom.host(Pattern("relay"))
        val leader = loom.join(InMemoryTag("relay"))
        val stopped = loom.join(InMemoryTag("relay"))
        val reading = loom.join(InMemoryTag("relay"))
        val self = server.selfId.node()
        val transport = serverRelayTransport(
            inner = Local(self, setOf(self, stopped.selfId.node(), reading.selfId.node())),
            relayChannel = StopsFor(stopped.selfId, server),
            core = setOf(self, leader.selfId.node()),
            scope = backgroundScope,
            attachment = { null },
        )
        val atReading = mutableListOf<RaftRelay>()
        backgroundScope.launch { reading.incoming.collect { atReading += RaftRelay.decode(it.toByteArray()) } }
        val atServer = mutableListOf<RaftEnvelope>()
        backgroundScope.launch { transport.incoming.collect { atServer += it } }
        runCurrent()

        // More than may wait, since the relay must not wait for room either.
        repeat(FILLS_AN_OUTBOX) { leader.sendTo(server.selfId, relayed(leader, stopped, ByteArray(A_MEBIBYTE))) }
        for (to in listOf(reading, server)) leader.sendTo(server.selfId, relayed(leader, to, frame(1)))
        runCurrent()

        assertAll(
            { assertEquals(1, atReading.size, "the client that reads") },
            { assertEquals(1, atServer.size, "the server's own node") },
        )
    }

    @Test
    fun aServerGoesOnDeliveringUnicastsWhileOnePlayerHasStopped(): TestResult = test {
        val core = InMemoryLoom()
        val here = core.host(Pattern("core"))
        val there = core.join(InMemoryTag("core"))
        val router = routedUnicastRouter(here.selfId, here, lookup = { here.selfId }, scope = backgroundScope)
        val stoppedLink = InMemoryLoom().host(Pattern("stopped"))
        router.registerLocalSpoke(PeerId("stopped"), StopsFor(null, stoppedLink))
        val readingLoom = InMemoryLoom()
        router.registerLocalSpoke(PeerId("reading"), readingLoom.host(Pattern("reading")))
        val reading = readingLoom.join(InMemoryTag("reading"))
        val atReading = mutableListOf<Int>()
        backgroundScope.launch { reading.incoming.collect { atReading += it.toByteArray().first().toInt() } }
        runCurrent()

        for (to in listOf("stopped", "stopped", "reading")) {
            there.sendTo(here.selfId, RoutingEnvelope.encode(RoutingEnvelope(PeerId(to), frame(7))))
        }
        runCurrent()

        assertEquals(listOf(7), atReading)
    }

    /** Nobody sends these again. */
    @Test
    fun aPlayerWhoStopsForAWhileLosesNoUnicastHoweverMuchWaits(): TestResult = test {
        val core = InMemoryLoom()
        val here = core.host(Pattern("core"))
        val there = core.join(InMemoryTag("core"))
        val router = routedUnicastRouter(here.selfId, here, lookup = { here.selfId }, scope = backgroundScope)
        val goesOn = CompletableDeferred<Unit>()
        val arrived = mutableListOf<Int>()
        val wire = InMemoryLoom().host(Pattern("slow"))
        val link = object : Seam by wire {
            override suspend fun broadcast(payload: ByteArray) {
                goesOn.await()
                arrived += payload.first().toInt()
            }
        }
        router.registerLocalSpoke(PeerId("slow"), link)
        repeat(FILLS_AN_OUTBOX) { n ->
            there.sendTo(here.selfId, RoutingEnvelope.encode(RoutingEnvelope(PeerId("slow"), ByteArray(A_MEBIBYTE) { n.toByte() })))
        }
        runCurrent()
        goesOn.complete(Unit)
        runCurrent()

        assertEquals(List(FILLS_AN_OUTBOX) { it }, arrived)
    }

    // ── rig ──────────────────────────────────────────────────────────────────

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private class Rig(whenFull: WhenFull) {
        val sent = mutableListOf<Pair<String, Int>>()
        private val stopped = mutableMapOf<String, CompletableDeferred<Unit>>()
        val outboxes = HopOutboxes<String>(whenFull, maxWaitingBytes = LIMIT) { hop, frame ->
            stopped[hop]?.await()
            sent += hop to frame.first().toInt()
        }

        fun stop(hop: String) = CompletableDeferred<Unit>().also { stopped[hop] = it }
    }

    /** What is sent to [peer] waits for good, as on a link whose far end has stopped reading. With null, all does. */
    private class StopsFor(private val peer: PeerId?, private val link: Seam) : Seam by link {
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (this.peer == null || peer == this.peer) awaitCancellation()
            link.sendTo(peer, payload)
        }

        override suspend fun broadcast(payload: ByteArray) {
            if (peer == null) awaitCancellation()
            link.broadcast(payload)
        }
    }

    /** The server's direct links, which carry nothing here. */
    private class Local(override val selfId: NodeId, direct: Set<NodeId>) : RaftTransport {
        override val peers = MutableStateFlow(direct)
        override val incoming = emptyFlow<RaftEnvelope>()
        override suspend fun sendTo(peer: NodeId, message: ByteArray) = error("nothing goes this way")
    }

    private fun relayed(from: Seam, to: Seam, bytes: ByteArray): ByteArray =
        RaftRelay.encode(RaftRelay(from.selfId.node(), to.selfId.node(), bytes))

    private fun PeerId.node() = NodeId(value)

    private companion object {
        /** Two of [frame]. */
        const val LIMIT = 2 * (4 + WAITING_FRAME_COST)

        const val A_MEBIBYTE = 1024 * 1024
        const val FILLS_AN_OUTBOX = MAX_WAITING_BYTES / A_MEBIBYTE + 3

        fun frame(n: Int) = ByteArray(4) { n.toByte() }
    }
}
