@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.liveness

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val KIB = 1024
private const val MIB = 1024 * KIB

/**
 * While one large frame is on its way, no ping and no pong gets through. The detector tells such a peer from one that has gone, by the
 * bytes that arrive and by what this end still has to send (#3620). All times are for the default settings.
 */
class HeartbeatPartitionDetectorSlowLinkTest {
    private val self = PeerId("self")
    private val target = PeerId("target")

    // ── over a seam that a test drives ────────────────────────────────────────

    @Test
    fun aPeerWhoseFrameIsStillArrivingIsKept() = slowTest {
        val link = FakeSeam(self, setOf(self, target))
        val seen = watch(link)
        repeat(60) {
            link.setArrived(target, (it + 1) * 64L * KIB)
            run(5.seconds)
        }
        val whileItArrives = seen.toList()
        run(80.seconds)
        assertAll(
            { assertEquals(emptyList(), whileItArrives) },
            { assertEquals(listOf("15s Timeout", "75s Lost"), seen.since(300.seconds), "nothing comes any more") },
        )
    }

    /** What came before the detector started is no sign that the peer is there now. */
    @Test
    fun bytesFromBeforeTheStartDoNotCount() = slowTest {
        val link = FakeSeam(self, setOf(self, target))
        link.setArrived(target, 1_000)
        val seen = watch(link)
        run(16.seconds)
        assertEquals(listOf("15s Timeout"), seen)
    }

    /** The peer came back on another link, which counts from zero. */
    @Test
    fun aCountThatStartsAgainIsNoSilence() = slowTest {
        val link = FakeSeam(self, setOf(self, target))
        val seen = watch(link)
        repeat(24) {
            link.setArrived(target, (24 - it) * 1_000L)
            run(5.seconds)
        }
        assertEquals(emptyList(), seen)
    }

    /** Bytes after the timeout are a recovery, as a frame is. */
    @Test
    fun aPeerThatTimedOutIsBackWhenBytesCome() = slowTest {
        val link = FakeSeam(self, setOf(self, target))
        val seen = watch(link)
        run(31.seconds)
        link.setArrived(target, 1_000)
        run(5.seconds)
        assertEquals(listOf("15s Timeout", "35s Recovered"), seen)
    }

    /** Its app has hung, and what it had queued, or another channel of the same link, goes on arriving. */
    @Test
    fun bytesAloneKeepAPeerForThirtyTwoMebibytes() = slowTest {
        val link = FakeSeam(self, setOf(self, target))
        val seen = watch(link)
        repeat(60) {
            link.setArrived(target, (it + 1L) * MIB)
            run(5.seconds)
        }
        assertEquals(listOf("175s Timeout", "235s Lost"), seen, "32 looks, one each 5 s, then 15 s and 60 s")
    }

    /** A peer that takes what is sent to it and says nothing. */
    @Test
    fun aQueueThatNeverEmptiesExcusesAPeerForAnHour() = slowTest {
        val link = NeverFlushes(FakeSeam(self, setOf(self, target)))
        link.under.setArrived(target, 1)
        val seen = watch(link)
        run(2.hours)
        assertAll(
            { assertEquals(listOf("3615s Timeout", "3675s Lost"), seen) },
            { assertEquals(1, link.asked, "one flush, however long it takes") },
        )
    }

    /** The link that counts has let the peer go. Another one is stuck, lists it still, and holds up the flush. */
    @Test
    fun aQueueExcusesNobodyOnceTheLinkThatCountsIsGone() = slowTest {
        val link = NeverFlushes(FakeSeam(self, setOf(self, target)))
        link.under.setArrived(target, 1)
        val seen = watch(link)
        run(61.seconds)
        val before = seen.toList()
        link.under.setArrived(target, null)
        run(2.minutes)
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals(listOf("65s Timeout", "125s Lost"), seen, "10 s had counted before the flush was asked for") },
        )
    }

    /** A full queue may be all there is to see of a peer that has gone, where the link lets nobody go. */
    @Test
    fun aQueueExcusesNobodyWhereTheSeamCannotTellWhatArrives() = slowTest {
        val link = NeverFlushes(FakeSeam(self, setOf(self, target)))
        val seen = watch(link)
        run(2.minutes)
        assertAll(
            { assertEquals(listOf("15s Timeout", "75s Lost"), seen) },
            { assertEquals(0, link.asked) },
        )
    }

    // ── over a mesh of two on a slow link ─────────────────────────────────────

    /** The far end answers pings and sends nothing of its own accord, so no bytes come from it while this end's frame goes out. */
    @Test
    fun aPeerThatOnlyAnswersIsKeptWhileThisEndSendsALargeFrame() = slowTest {
        val net = Net(bytesPerSecond = 40 * KIB)
        val (near, far) = net.mesh(this)
        answerPings(far)
        val seen = watch(near)
        delay(6.seconds)
        near.sendTo(target, ByteArray(checkNotNull(near.maxPayloadBytes)))
        val took = currentTime / 1_000
        delay(3.minutes)
        assertAll(
            { assertTrue(took > 400, "rig: the frame took $took s") },
            { assertEquals(emptyList(), seen) },
        )
    }

    /** The case that the excuse could get wrong. Its ping waits behind a large frame, and the peer goes without a word. */
    @Test
    fun aPeerThatIsGoneWhileAPingWaitsHereIsLostWithin70Seconds() = slowTest {
        val net = Net(bytesPerSecond = 40 * KIB)
        val (near, far) = net.mesh(this)
        answerPings(far)
        val seen = watch(near)
        delay(6.seconds)
        val large = async { runCatchingCancellable { near.sendTo(target, ByteArray(checkNotNull(near.maxPayloadBytes))) } }
        delay(54.seconds)
        val whileThere = seen.toList()
        val waits = large.isActive
        net.carries.value = false
        val gone = currentTime
        delay(3.minutes)
        val lost = seen.last()
        assertAll(
            { assertEquals(emptyList(), whileThere) },
            { assertTrue(waits, "rig: the frame is still on its way, and a ping waits behind it") },
            { assertTrue(lost.endsWith("Lost"), "it is lost, saw $seen") },
            { assertTrue(lost.second() * 1_000 - gone in 60_000..71_000, "lost ${lost.second()} s, gone ${gone / 1_000} s, saw $seen") },
        )
    }

    /** The device's own network is out too, and the link does not blame the far end for that before 30 s have gone. */
    @Test
    fun aPeerThatIsGoneWhileTheNetworkIsOutIsLostWithin90Seconds() = slowTest {
        val net = Net(bytesPerSecond = 40 * KIB)
        val (near, far) = net.mesh(this)
        answerPings(far)
        val seen = watch(near)
        delay(6.seconds)
        val large = async { runCatchingCancellable { near.sendTo(target, ByteArray(checkNotNull(near.maxPayloadBytes))) } }
        delay(54.seconds)
        net.path.value = FabricAvailability.Unavailable("no network")
        val waits = large.isActive
        net.carries.value = false
        val gone = currentTime
        delay(3.minutes)
        val lost = seen.last()
        assertAll(
            { assertTrue(waits, "rig: the frame is still on its way, and a ping waits behind it") },
            { assertTrue(lost.endsWith("Lost"), "it is lost, saw $seen") },
            { assertTrue(lost.second() * 1_000 - gone in 80_000..91_000, "lost ${lost.second()} s, gone ${gone / 1_000} s, saw $seen") },
        )
    }

    // ── how it is done ────────────────────────────────────────────────────────

    /** Says that nothing it was given has left yet. */
    private class NeverFlushes(val under: FakeSeam) : Seam by under {
        var asked = 0

        override suspend fun flush(timeout: Duration): FlushOutcome {
            asked++
            awaitCancellation()
        }
    }

    private class Net(private val bytesPerSecond: Int) {
        /** Off: nothing gets through either way, and neither end is told. */
        val carries = MutableStateFlow(true)
        val path = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)

        suspend fun mesh(test: TestScope): Pair<Seam, Seam> {
            val (left, nearLeft) = steppedConnectionPair(256 * KIB)
            val (nearRight, right) = steppedConnectionPair(256 * KIB)
            test.carry(nearLeft, nearRight)
            test.carry(nearRight, nearLeft)
            val dispatcher = StandardTestDispatcher(test.testScheduler) + LinkTime(test.testScheduler.timeSource)
            val near = test.async { hubMesh(LinkMemory(PeerId("self")), listOf(OnPath(left, path)), dispatcher, Random(1)) }
            val far = test.async { hubMesh(LinkMemory(PeerId("target")), listOf(right), dispatcher, Random(2)) }
            return near.await() to far.await()
        }

        private fun TestScope.carry(from: Connection, to: Connection) = backgroundScope.launch {
            from.incoming.collect {
                delay(1.seconds * (it.size.toDouble() / bytesPerSecond))
                carries.first { on -> on }
                if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
            }
        }
    }

    private class OnPath(private val under: Connection, path: MutableStateFlow<FabricAvailability>) : Connection by under {
        override val traits: LinkTraits = under.traits.copy(path = Path.Watched(path))
    }

    /** An app that answers a ping at once, and never sends one. */
    private fun TestScope.answerPings(seam: Seam) = backgroundScope.launch {
        seam.incoming.collect {
            if (HeartbeatPartitionDetector.isPingFrame(it)) seam.sendTo(self, HeartbeatPartitionDetector.pongPayload())
        }
    }

    /** What the detector on [link] says, each with the second at which it said so. */
    private fun TestScope.watch(link: Seam): List<String> {
        val seen = mutableListOf<String>()
        val detector = HeartbeatPartitionDetector(link, target) { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        backgroundScope.launch {
            detector.events.collect { event ->
                val said = when (event) {
                    is PartitionEvent.PeerUnresponsive -> event.reason.toString()
                    is PartitionEvent.PeerRecovered -> "Recovered"
                    is PartitionEvent.PeerLost -> "Lost"
                }
                seen += "${currentTime / 1_000}s $said"
            }
        }
        detector.start(backgroundScope)
        return seen
    }

    private fun String.second(): Long = substringBefore('s').toLong()

    private fun List<String>.since(start: Duration): List<String> = map { "${it.second() - start.inWholeSeconds}s ${it.substringAfter(' ')}" }

    private fun TestScope.run(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    private fun slowTest(body: suspend TestScope.() -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }
}
