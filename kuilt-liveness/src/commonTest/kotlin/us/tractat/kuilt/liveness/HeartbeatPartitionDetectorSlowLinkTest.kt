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
import us.tractat.kuilt.core.flushFromThisDevice
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.core.fabric.greeted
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val KIB = 1024
private const val MIB = 1024 * KIB

private fun TestScope.time() = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)

/**
 * While one large frame is on its way, no ping and no pong gets through. The detector tells such a peer from one that has gone, by the
 * bytes that arrive and by what this end still has to send (#3620). All times are for the default settings.
 */
class HeartbeatPartitionDetectorSlowLinkTest {
    private val self = PeerId("self")
    private val target = PeerId("target")
    private val third = PeerId("third")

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

    /**
     * A ping of 5 s gets out at 32 s, and no answer comes. The look at 35 s says nothing, since the ping has only just gone, and the
     * silence starts again from there.
     */
    @Test
    fun theSilenceStartsAgainWhenAPingHasGotOut() = slowTest {
        val link = HoldsPings(FakeSeam(self, setOf(self, target, third)))
        link.under.setArrived(target, 1)
        val seen = watch(link)
        run(32.seconds)
        link.open.value = true
        run(3.minutes)
        assertEquals(listOf("50s Timeout", "110s Lost"), seen)
    }

    /** Its queue is full, so the ping waits for room, and a flush does not wait for a ping that has none yet. */
    @Test
    fun aPingThatWaitsForRoomExcusesThePeerOnASeamOfTwo() = slowTest {
        val link = HoldsPings(FakeSeam(self, setOf(self, target)))
        link.under.setArrived(target, 1)
        val seen = watch(link)
        run(5.minutes)
        val flushed = link.flush(1.seconds)
        assertAll(
            { assertEquals(emptyList(), seen) },
            { assertEquals(FlushOutcome.Drained, flushed, "rig: the flush is no excuse") },
        )
    }

    /** The heartbeats of another room on the same link, say. */
    @Test
    fun aTrickleOnAnotherChannelKeepsNobody() = slowTest {
        val link = FakeSeam(self, setOf(self, target))
        val seen = watch(link)
        backgroundScope.launch {
            while (true) {
                link.setArrived(target, (link.arrivedFrom(target) ?: 0) + 20)
                delay(5.seconds)
            }
        }
        run(1.hours)
        assertEquals(listOf("135s Timeout", "195s Lost"), seen)
    }

    // ── over real links ───────────────────────────────────────────────────────

    /** [target]'s app has hung, on a quick and empty link. [third] is well, and a large frame for it takes 400 s. */
    @Test
    fun aLargeFrameForAnotherPeerExcusesNobody() = slowTest {
        val (near, nearTarget) = Net(bytesPerSecond = 10 * MIB).link(this)
        val (slow, nearThird) = Net(bytesPerSecond = 40 * KIB).link(this)
        val opening = async { hubMesh(self, listOf(near, slow), time(), Random(1)) }
        for ((id, conn) in listOf(target to nearTarget, third to nearThird)) {
            val far = async { hubMesh(id, listOf(conn), time(), Random(2)) }
            backgroundScope.launch { far.await().incoming.collect { } }
        }
        val hub = opening.await()
        hub.peers.first { it.size == 3 }
        val began = currentTime
        val seen = watch(hub)
        delay(1.seconds)
        val large = async { hub.sendTo(third, ByteArray(checkNotNull(hub.maxPayloadBytes))) }
        delay(3.minutes)
        assertAll(
            { assertTrue(large.isActive, "rig: the frame for the third is still on its way") },
            { assertEquals(listOf("15s Timeout", "75s Lost"), seen.since(began.milliseconds)) },
        )
    }

    /**
     * One end only watches and the other only answers, while a frame goes out, at several rates and sizes, begun at several times between
     * two looks. Nobody is lost. A frame of about 20 s can end between two looks, which is seen too late, and gives a `Timeout` that is
     * taken back 5 to 10 s later. These 36 have at most 3 of them, all on a single link. With slower links and other sizes there are
     * more, also on a mesh: about 30 of 50 at 12 KiB/s and less, and 5 of 50 on a mesh of 20 KiB/s.
     */
    @Test
    fun aPeerThatOnlyAnswersIsKeptWhateverTheRateAndTheMoment() = slowTest {
        val seen = mapOf("link" to mutableListOf<String>(), "mesh" to mutableListOf())
        for ((kind, said) in seen) for (kibPerSecond in listOf(20, 60, 200)) for (mib in listOf(1, 4, 16)) for (begun in listOf(5_200, 6_700, 8_100, 9_600)) {
            val net = Net(kibPerSecond * KIB)
            val (near, far) = if (kind == "mesh") net.mesh(this) else net.seams(this)
            val answers = answerPings(far)
            val events = watch(near)
            delay(begun.milliseconds)
            near.sendTo(target, ByteArray(minOf(mib * MIB, checkNotNull(near.maxPayloadBytes))))
            delay((mib * 1024 / kibPerSecond).seconds + 60.seconds)
            if (events.isNotEmpty()) said += "$kibPerSecond KiB/s, $mib MiB, begun at $begun ms: $events"
            answers.cancel()
            near.close()
            far.close()
            delay(1.seconds)
        }
        assertAll(
            { assertEquals(emptyList<String>(), seen.getValue("mesh")) },
            { assertTrue(seen.getValue("link").size <= 3, "${seen["link"]}") },
            { assertEquals(emptyList(), seen.values.flatten().filter { "Lost" in it }) },
        )
    }

    /**
     * The peer only answers, and this end sends one frame after another, or three at once, for 10 minutes. Its answers come late on the
     * slowest links, so there it is called unresponsive now and then. Nobody is lost, and from 20 KiB/s on nothing is said at all.
     */
    @Test
    fun aHealthyPeerWhileThisEndSendsAllTheTime() = slowTest {
        val lost = mutableListOf<String>()
        val said = mutableMapOf<Int, Int>()
        for (mesh in listOf(false, true)) for (kibPerSecond in listOf(8, 20, 100)) for (seconds in listOf(6, 30)) for (atOnce in listOf(1, 3)) {
            val net = Net(kibPerSecond * KIB)
            val (near, far) = if (mesh) net.mesh(this) else net.seams(this)
            val answers = answerPings(far)
            val events = watch(near)
            delay(6.seconds)
            val senders = List(atOnce) { sendsAllTheTime(near, bytes = seconds * kibPerSecond * KIB) }
            delay(10.minutes)
            if (events.any { "Lost" in it }) lost += "mesh=$mesh, $kibPerSecond KiB/s, $seconds s, $atOnce at once: $events"
            said[kibPerSecond] = (said[kibPerSecond] ?: 0) + events.size
            senders.forEach { it.cancel() }
            answers.cancel()
            near.close()
            far.close()
            delay(1.seconds)
        }
        assertAll(
            { assertEquals(emptyList(), lost) },
            { assertEquals(mapOf(20 to 0, 100 to 0), said.filterKeys { it >= 20 }) },
            { assertTrue(said.getValue(8) > 0, "rig: at 8 KiB/s its answers are late, $said") },
        )
    }

    /** Each ping waits behind the next frame. Only the first of them is an excuse, so the 75 s grow by one frame and two looks at most. */
    @Test
    fun aSilentPeerIsLostOneFrameLaterWhileThisEndSendsAllTheTime() = slowTest {
        for (mesh in listOf(false, true)) for (kib in listOf(80, 200, 400)) {
            val net = Net(bytesPerSecond = 20 * KIB)
            val (near, far) = if (mesh) net.mesh(this) else net.seams(this)
            val reads = backgroundScope.launch { far.incoming.collect { } }
            val began = currentTime.milliseconds
            val events = watch(near)
            val sender = sendsAllTheTime(near, kib * KIB)
            delay(10.minutes)
            val what = "mesh=$mesh, $kib KiB: ${events.since(began)}"
            assertEquals(listOf("Timeout", "Lost"), events.map { it.substringAfter(' ') }, what)
            assertTrue(events.since(began).last().second() <= 75 + kib / 20 + 10, what)
            sender.cancel()
            reads.cancel()
            near.close()
            far.close()
            delay(1.seconds)
        }
    }

    /**
     * The queue of a seam over one link holds 4 MiB. The first of two frames of 2.5 MiB fills it for 125 s. Then the second has room, and the
     * ping behind it too, so the send of that ping returns 125 s before the ping leaves. A peer that dies at 6 s is lost 75 s after that.
     */
    @Test
    fun aPingThatHasFoundRoomInAFullQueueHasNotGoneYet() = slowTest {
        for (lives in listOf(true, false)) {
            val (near, far) = Net(bytesPerSecond = 20 * KIB).seams(this)
            val answers = answerPings(far) { lives || it < 6 }
            val began = currentTime.milliseconds
            val events = watch(near)
            delay(6.seconds)
            repeat(2) { backgroundScope.launch { near.sendTo(target, ByteArray(2_500 * KIB)) } }
            val behind = async {
                near.sendTo(target, byteArrayOf(1))
                val hadRoom = currentTime
                near.flush(Duration.INFINITE)
                (currentTime - hadRoom).milliseconds
            }
            delay(8.minutes)
            val said = events.since(began)
            assertTrue(behind.await() > 100.seconds, "rig: a send returned long before its frame left")
            if (lives) {
                assertEquals(emptyList(), said, "it answers each ping")
            } else {
                assertEquals(listOf("Timeout", "Lost"), said.map { it.substringAfter(' ') }, "$said")
                assertTrue(said.last().second() in 256L + 60..256L + 75 + 10, "the ping was out at 256 s: $said")
            }
            answers.cancel()
            near.close()
            far.close()
            delay(1.seconds)
        }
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

    /** Its kuilt has the ping, behind frames that the app has still to read. So the ping is not on this device any more, and the time runs. */
    @Test
    fun anAppThatIsSlowToReadIsNotExcused() = slowTest {
        val (near, far) = Net(bytesPerSecond = 1024 * KIB).mesh(this)
        backgroundScope.launch { far.incoming.collect { delay(5.seconds) } }
        repeat(400) { near.sendTo(target, ByteArray(1)) }
        val began = currentTime / 1_000
        val seen = watch(near)
        delay(40.seconds)
        val flushed = near.flush(1.seconds)
        assertAll(
            { assertEquals(FlushOutcome.TimedOut, flushed, "rig: some of it is unread") },
            { assertEquals(listOf("${began + 15}s Timeout"), seen) },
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

    /** Takes no frame until it is [open], and says that nothing else waits. */
    private class HoldsPings(val under: FakeSeam) : Seam by under {
        val open = MutableStateFlow(false)

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            open.first { it }
            under.sendTo(peer, payload)
        }

        override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Drained
    }

    private class Net(private val bytesPerSecond: Int) {
        /** Off: nothing gets through either way, and neither end is told. */
        val carries = MutableStateFlow(true)
        val path = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)

        suspend fun mesh(test: TestScope): Pair<Seam, Seam> {
            val (left, right) = link(test)
            val dispatcher = test.time()
            val near = test.async { hubMesh(PeerId("self"), listOf(OnPath(left, path)), dispatcher, Random(1)) }
            val far = test.async { hubMesh(PeerId("target"), listOf(right), dispatcher, Random(2)) }
            return near.await() to far.await()
        }

        /** Two seams of one link each, which queue what they are given. */
        suspend fun seams(test: TestScope): Pair<Seam, Seam> {
            val (left, right) = link(test)
            val near = test.async { greeted(left, PeerId("self"), test.time(), emptySet()) }
            val far = test.async { greeted(right, PeerId("target"), test.time(), emptySet()) }
            return near.await() to far.await()
        }

        suspend fun link(test: TestScope): Pair<Connection, Connection> {
            val (left, nearLeft) = steppedConnectionPair(256 * KIB)
            val (nearRight, right) = steppedConnectionPair(256 * KIB)
            test.carry(nearLeft, nearRight)
            test.carry(nearRight, nearLeft)
            return left to right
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

    /** An app that answers a ping at once, and never sends one. It reads all the time, and answers while it [lives], given the second. */
    private fun TestScope.answerPings(seam: Seam, lives: (Long) -> Boolean = { true }) = backgroundScope.launch {
        val began = currentTime
        seam.incoming.collect {
            if (HeartbeatPartitionDetector.isPingFrame(it) && lives((currentTime - began) / 1_000)) seam.sendTo(self, HeartbeatPartitionDetector.pongPayload())
        }
    }

    /** Begins a frame of [bytes] whenever the last one has left this device. */
    private fun TestScope.sendsAllTheTime(seam: Seam, bytes: Int) = backgroundScope.launch {
        while (true) {
            if (runCatchingCancellable { seam.sendTo(target, ByteArray(bytes)) }.isFailure) awaitCancellation()
            seam.flushFromThisDevice(Duration.INFINITE)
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
