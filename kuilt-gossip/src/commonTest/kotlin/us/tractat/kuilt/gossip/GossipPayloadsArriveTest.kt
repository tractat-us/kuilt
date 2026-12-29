package us.tractat.kuilt.gossip

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Whatever the layer above sends over a [GossipSeam] arrives once, in order and unchanged, however much it looks like a frame of the
 * overlay's own (#4853). And a frame of exactly the published budget still fits with the mark on it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GossipPayloadsArriveTest {
    private val heads = listOf(
        HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray(),
        HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray(),
        GossipFrame.MAGIC,
        MarkedFrame.MARK,
    )

    @Test
    fun directThroughOneOverlay() = everythingArrives(overlays = 1) { to, payload -> to.forEach { sendTo(it, payload) } }

    @Test
    fun directThroughThreeOverlays() = everythingArrives(overlays = 3) { to, payload -> to.forEach { sendTo(it, payload) } }

    @Test
    fun broadcastThroughOneOverlay() = everythingArrives(overlays = 1) { _, payload -> broadcast(payload) }

    @Test
    fun broadcastThroughThreeOverlays() = everythingArrives(overlays = 3) { _, payload -> broadcast(payload) }

    private fun everythingArrives(overlays: Int, send: suspend Seam.(List<PeerId>, ByteArray) -> Unit) = runTest(StandardTestDispatcher()) {
        val loom = InMemoryLoom()
        val seams = List(3) { over(if (it == 0) loom.host(Pattern("table")) else loom.join(InMemoryTag("table")), it, overlays) }
        val near = seams.first()
        val far = seams.drop(1)
        val arrived = far.map { seam -> mutableListOf<Swatch>().also { backgroundScope.launch { seam.incoming.toList(it) } } }
        advanceTimeBy(1.seconds)
        val random = Random(4853)
        val short = (0..5).flatMap { size -> heads.map { (it + it).copyOf(size) } }
        val given = short + List(RANDOM_PAYLOADS) { lookAlike(random) }
        given.forEachIndexed { n, payload ->
            near.send(far.map { it.selfId }, payload)
            if (n % 50 == 0) runCurrent()
        }
        advanceTimeBy(30.seconds)
        val expected = given.map { it.toHexString() }
        assertTrue(given.count { MarkedFrame.toSend(it) !== it } > RANDOM_PAYLOADS / 4, "rig: many of them need the mark")
        assertAll(
            { assertEquals(far.map { expected }, arrived.map { got -> got.map { it.toByteArray().toHexString() } }) },
            { assertEquals(setOf<PeerId?>(near.selfId), arrived.flatten().map { it.sender }.toSet()) },
        )
    }

    /** A few random bytes with up to three starts of an overlay's own frames before them, each whole, cut short or with a byte changed. */
    private fun lookAlike(random: Random): ByteArray {
        val whole = GossipFrame.origin(PeerId("x"), random.nextLong(), random.nextInt(1, 200), random.nextBytes(random.nextInt(4))).encode()
        return (0 until random.nextInt(4)).fold(random.nextBytes(random.nextInt(12))) { rest, _ ->
            val head = (heads + whole).random(random).copyOf()
            when (random.nextInt(4)) {
                0 -> head.copyOf(random.nextInt(head.size + 1))
                1 -> head.also { it[random.nextInt(it.size)] = random.nextInt().toByte() }
                else -> head
            } + rest
        }
    }

    @Test
    fun aFrameOfExactlyTheBudgetFitsWithItsMark() = runTest(StandardTestDispatcher()) {
        val other = PeerId("other")
        val refused = mutableListOf<String>()
        var marked = 0
        for (limit in 0..80) for (overlays in 1..2) {
            val seam = over(LimitedSeam(FakeSeam(selfId = PeerId("a"), initialPeers = setOf(PeerId("a"), other)), limit), 1, overlays)
            runCurrent()
            val budget = assertNotNull(seam.maxPayloadBytes)
            for (head in heads.filter { it.size <= budget }) {
                val payload = head.copyOf(budget)
                if (MarkedFrame.toSend(payload) !== payload) marked++
                try {
                    seam.sendTo(other, payload)
                } catch (e: PayloadTooLarge) {
                    refused += "a base of $limit, $overlays overlays, $budget bytes: $e"
                }
            }
        }
        assertAll(
            { assertTrue(marked > 100, "rig: $marked needed the mark") },
            { assertEquals(emptyList(), refused) },
        )
    }

    private fun TestScope.over(link: Seam, seed: Int, overlays: Int): Seam = (1..overlays).fold(link) { below, _ ->
        GossipSeam(below, Random(seed), { Instant.fromEpochMilliseconds(testScheduler.currentTime) }, jitter = Duration.ZERO..Duration.ZERO)
            .also { it.start(backgroundScope) }
    }

    private class LimitedSeam(private val inner: Seam, private val limit: Int) : Seam by inner {
        override val maxPayloadBytes: Int get() = limit

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (payload.size > limit) throw PayloadTooLarge(payload.size, limit, reservedBytes = 0)
            inner.sendTo(peer, payload)
        }
    }

    private companion object {
        const val RANDOM_PAYLOADS = 1_000
    }
}
