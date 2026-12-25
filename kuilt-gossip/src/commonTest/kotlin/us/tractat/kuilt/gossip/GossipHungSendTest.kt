package us.tractat.kuilt.gossip

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A neighbour that has stopped reading, on a fabric whose sends wait for it (#4477). Sends to B hang
 * throughout. This device must let B go, and go on answering A and C.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GossipHungSendTest {
    private val self = PeerId("self")
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val c = PeerId("c")

    @Test
    fun aSilentNeighbourWhoseSendsHangIsLetGo() =
        hungSendTest {
            val rig = rig()
            repeat(4) {
                for (alive in listOf(a, c)) rig.base.deliver(alive, PONG)
                run(5.seconds)
            }
            assertEquals(setOf(a, c), rig.seam.activePeers.value)
        }

    /** B pings and then floods. 256 frames is what the inbound fan-out holds while one reader waits. */
    @Test
    fun aNeighbourWhosePongHangsDoesNotDeafenUs() =
        hungSendTest {
            val rig = rig()
            assertOthersAreAnsweredWhileBFloods(rig)
        }

    /** The same from a neighbour we do not watch, whose pings the inbound loop answers itself. */
    @Test
    fun aHungAnswerToANeighbourWeDoNotWatchHoldsUpNothing() =
        hungSendTest {
            val rig = rig(topology = WatchesAllBut(b))
            assertOthersAreAnsweredWhileBFloods(rig)
            repeat(20) {
                rig.base.deliver(b, PING)
                run(1.seconds)
            }
            assertAll(
                { assertEquals(1, rig.sends.toHungPeer, "a pong still in flight is not sent again") },
                { assertEquals(0, rig.sends.cancelled) },
            )
            rig.base.removePeer(b)
            rig.base.deliver(a, PING)
            run(1.seconds)
            assertEquals(1, rig.sends.cancelled, "and it is given up once B has left")
        }

    @Test
    fun closingEndsAHungAnswer() =
        hungSendTest {
            val rig = rig(topology = WatchesAllBut(b))
            rig.base.deliver(b, PING)
            run(1.seconds)
            rig.seam.close()
            run(Duration.ZERO)
            assertEquals(1, rig.sends.cancelled)
        }

    /** A fabric's own cancellation is a failed send. It used to end the inbound loop without a word. */
    @Test
    fun anAnswerThatThrowsACancellationOfItsOwnEndsNothing() =
        hungSendTest {
            val rig = rig(topology = WatchesAllBut(b)) { throw CancellationException("the fabric's own") }
            repeat(2) { rig.base.deliver(b, PING) }
            rig.base.deliver(c, PING)
            run(1.seconds)
            assertAll(
                { assertEquals(2, rig.sends.toHungPeer) },
                { assertEquals(1, rig.pongsTo(c)) },
            )
        }

    private suspend fun TestScope.assertOthersAreAnsweredWhileBFloods(rig: Rig) {
        rig.base.deliver(b, PING)
        run(Duration.ZERO)
        repeat(1_000) { rig.base.deliver(b, byteArrayOf(1)) }
        run(1.seconds)
        rig.base.deliver(c, PING)
        run(1.seconds)
        assertAll(
            { assertEquals(1, rig.sends.toHungPeer, "rig: the answer to B is hanging") },
            { assertEquals(1, rig.pongsTo(c), "C is answered all the same") },
        )
    }

    // ── Rig ───────────────────────────────────────────────────────────────────

    private class Rig(
        val base: FakeSeam,
        val sends: HungSends,
        val seam: GossipSeam,
    ) {
        fun pongsTo(peer: PeerId): Int = base.directed.count { (to, bytes) -> to == peer && bytes.contentEquals(PONG) }
    }

    /** Runs [onSend] in place of each send to [hung]. */
    private class HungSends(
        private val base: FakeSeam,
        private val hung: PeerId,
        private val onSend: suspend () -> Unit,
    ) : Seam by base {
        var toHungPeer = 0
        var cancelled = 0

        override suspend fun sendTo(
            peer: PeerId,
            payload: ByteArray,
        ) {
            if (peer != hung) return base.sendTo(peer, payload)
            toHungPeer++
            try {
                onSend()
            } finally {
                cancelled++
            }
        }
    }

    private class WatchesAllBut(private val unwatched: PeerId) : TopologyPolicy {
        override fun activeView(
            self: PeerId,
            roster: Set<PeerId>,
        ): Set<PeerId> = roster - self - unwatched

        override fun antiEntropyPool(
            self: PeerId,
            roster: Set<PeerId>,
        ): Set<PeerId> = roster - self
    }

    private fun TestScope.rig(
        topology: TopologyPolicy = FullFanout,
        onSend: suspend () -> Unit = { awaitCancellation() },
    ): Rig {
        val base = FakeSeam(self, setOf(self, a, b, c), policy = DeliveryPolicy(capacity = 2_048))
        val sends = HungSends(base, b, onSend)
        val seam =
            GossipSeam(
                base = sends,
                random = Random(0),
                clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
                jitter = Duration.ZERO..Duration.ZERO,
                // Nobody collects `incoming` here, and a full buffer would hold up the loop by itself.
                policy = DeliveryPolicy(capacity = 2_048),
                topology = topology,
            )
        seam.start(backgroundScope)
        runCurrent()
        return Rig(base, sends, seam)
    }

    private fun TestScope.run(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    private fun hungSendTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val PING = HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray()
        val PONG = HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray()
    }
}
