package us.tractat.kuilt.liveness

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A peer whose sends hang, as they do on a fabric that waits for a peer that has stopped reading
 * (#4477). It is timed out like any other silent peer, and nothing piles up behind the hung send.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeartbeatPartitionDetectorHungSendTest {
    private val self = PeerId("self")
    private val target = PeerId("target")
    private val config = HeartbeatConfig(interval = 5.seconds, timeout = 15.seconds, reconnectWindow = 60.seconds)

    @Test
    fun aPeerWhosePingsHangIsTimedOutAndThenLost() =
        hungSendTest {
            val rig = rig { awaitCancellation() }
            run(16.seconds)
            val afterTimeout = rig.seen()
            run(61.seconds)
            assertAll(
                { assertEquals(listOf("Timeout"), afterTimeout) },
                { assertEquals(listOf("Timeout", "Lost"), rig.seen()) },
                { assertEquals(1, rig.started(PING), "one ping, however long it hangs") },
                { assertEquals(1, rig.running(), "only the reading loop is left once the peer is lost") },
            )
        }

    @Test
    fun aHungPingHidesNoClosedLink() =
        hungSendTest {
            val rig = rig { awaitCancellation() }
            run(6.seconds)
            rig.link.removePeer(target)
            run(1.seconds)
            assertEquals(listOf("TransportClosed"), rig.seen())
        }

    /** Every one of 1,000 frames is read while a pong hangs. Nine more pings do not start nine more pongs. */
    @Test
    fun aHungPongHoldsUpNoReading() =
        hungSendTest {
            val rig = rig { if (it == PONG) awaitCancellation() }
            repeat(10) { rig.link.deliver(target, PING.encodeToByteArray()) }
            repeat(1_000) { rig.link.deliver(target, byteArrayOf(1)) }
            run(1.seconds)
            val heardLate = 7.seconds
            run(heardLate - 1.seconds)
            rig.link.deliver(target, byteArrayOf(1))
            run(Duration.ZERO)
            assertAll(
                { assertEquals(Instant.fromEpochMilliseconds(heardLate.inWholeMilliseconds), rig.detector.lastHeard) },
                { assertEquals(1, rig.started(PONG)) },
            )
        }

    /** The peer reads again after 40 s, answering what it had not read, and every ping from then on. */
    @Test
    fun aPeerRecoversOnceItsHungPingGetsOut() =
        hungSendTest {
            val readsAgain = CompletableDeferred<Unit>()
            lateinit var rig: Rig
            rig = rig {
                readsAgain.await()
                if (it == PING) rig.link.deliver(target, PONG.encodeToByteArray())
            }
            rig.link.deliver(target, PING.encodeToByteArray())
            run(40.seconds)
            val whileHung = rig.seen()
            val sentWhileHung = rig.started(PING) to rig.started(PONG)
            readsAgain.complete(Unit)
            run(5.seconds)
            rig.link.deliver(target, PING.encodeToByteArray())
            run(5.minutes)
            assertAll(
                { assertEquals(listOf("Timeout"), whileHung) },
                { assertEquals(1 to 1, sentWhileHung) },
                { assertEquals(listOf("Timeout", "Recovered"), rig.seen(), "and it stays recovered") },
                { assertEquals(2, rig.started(PONG), "its next ping is answered too") },
                { assertTrue(rig.started(PING) > 50, "pings go out again every interval, was ${rig.started(PING)}") },
            )
        }

    @Test
    fun stoppingEndsASendThatHangs() =
        hungSendTest {
            val rig = rig { awaitCancellation() }
            rig.link.deliver(target, PING.encodeToByteArray())
            run(6.seconds)
            val before = rig.started(PING) to rig.started(PONG)
            val stopping = backgroundScope.launch { rig.detector.stop() }
            runCurrent()
            assertAll(
                { assertEquals(1 to 1, before, "rig: one of each is hanging") },
                { assertTrue(stopping.isCompleted, "stop returns") },
                { assertEquals(2, rig.cancelled, "both sends were cancelled") },
                { assertEquals(0, rig.running(), "and nothing is left behind") },
            )
        }

    @Test
    fun aHungSendDoesNotOutliveAClosedLink() =
        hungSendTest {
            val rig = rig { awaitCancellation() }
            rig.link.deliver(target, PING.encodeToByteArray())
            run(6.seconds)
            rig.link.tear()
            run(2.minutes)
            assertAll(
                { assertEquals("Lost", rig.seen().last()) },
                { assertEquals(2, rig.cancelled, "the ping and the pong") },
                { assertEquals(0, rig.running(), "both loops end") },
            )
        }

    /**
     * A ping can wait behind a large frame on its way out (#3620). Here each takes 9.9 s to get out and is
     * answered 0.5 s later, so the timeout falls between the two. The peer is healthy, and an answer that
     * is on its way must not be taken for silence.
     */
    @Test
    fun aPingThatGotOutLateIsGivenTimeToBeAnswered() =
        hungSendTest {
            lateinit var rig: Rig
            rig = rig {
                delay(9900.milliseconds)
                backgroundScope.launch {
                    delay(500.milliseconds)
                    rig.link.deliver(target, PONG.encodeToByteArray())
                }
            }
            run(5.minutes)
            assertEquals(emptyList(), rig.seen())
        }

    /** The benefit of the doubt lasts one interval: pings that all go out late and unanswered still time out. */
    @Test
    fun aSilentPeerWhosePingsAllGetOutLateIsStillTimedOut() =
        hungSendTest {
            val rig = rig { delay(9900.milliseconds) }
            run(21.seconds)
            assertEquals(listOf("Timeout"), rig.seen())
        }

    /** A fabric's own cancellation is a failed send. Nobody cancelled the detector. */
    @Test
    fun aSendThatThrowsACancellationOfItsOwnEndsNothing() =
        hungSendTest {
            val rig = rig { throw CancellationException("the fabric's own") }
            repeat(2) { rig.link.deliver(target, PING.encodeToByteArray()) }
            run(16.seconds)
            assertAll(
                { assertEquals(listOf("Timeout"), rig.seen()) },
                { assertEquals(2, rig.started(PONG)) },
                { assertEquals(3, rig.started(PING)) },
            )
        }

    // ── Rig ───────────────────────────────────────────────────────────────────

    private class Rig(
        val link: FakeSeam,
        val detector: HeartbeatPartitionDetector,
        private val sends: HookedSends,
        private val scope: CoroutineScope,
        private val events: List<PartitionEvent>,
    ) {
        val cancelled: Int get() = sends.cancelled

        fun started(kind: String): Int = sends.started.count { it == kind }

        /** Which of the detector's two loops still run. One does while it has a send in flight. */
        fun running(): Int = scope.coroutineContext.job.children.count()

        fun seen(): List<String> =
            events.map { event ->
                when (event) {
                    is PartitionEvent.PeerUnresponsive -> event.reason.toString()
                    is PartitionEvent.PeerRecovered -> "Recovered"
                    is PartitionEvent.PeerLost -> "Lost"
                }
            }
    }

    /** Runs [onSend] inside each send, and records what was started and what was cancelled. */
    private class HookedSends(
        private val link: FakeSeam,
        private val onSend: suspend (String) -> Unit,
    ) : Seam by link {
        val started = mutableListOf<String>()
        var cancelled = 0

        override suspend fun sendTo(
            peer: PeerId,
            payload: ByteArray,
        ) {
            started += payload.decodeToString()
            var finished = false
            try {
                onSend(payload.decodeToString())
                finished = true
            } finally {
                if (!finished) cancelled++
            }
        }
    }

    private fun TestScope.rig(onSend: suspend (String) -> Unit): Rig {
        val link = FakeSeam(self, setOf(self, target), policy = DeliveryPolicy(capacity = 2_048))
        val sends = HookedSends(link, onSend)
        val detector =
            HeartbeatPartitionDetector(sends, target, config) { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val events = mutableListOf<PartitionEvent>()
        backgroundScope.launch { detector.events.toList(events) }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        detector.start(scope)
        return Rig(link, detector, sends, scope, events)
    }

    private fun TestScope.run(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    private fun hungSendTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        const val PING = HeartbeatPartitionDetector.PING_PREFIX
        const val PONG = HeartbeatPartitionDetector.PONG_PREFIX
    }
}
