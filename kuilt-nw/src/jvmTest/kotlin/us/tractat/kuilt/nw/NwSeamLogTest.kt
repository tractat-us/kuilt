package us.tractat.kuilt.nw

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a phone's log has to say about a peer that was let go, or a link that was replaced. An iPhone keeps `INFO` and up, so a line below that is as
 * good as none. A JVM test because it reads the real log, through Logback.
 */
class NwSeamLogTest {

    /** Both ends of a link that another replaces name their peer, and how it ended. */
    @Test
    fun aReplacedLinkIsNamedAsItEnds() = logged { lines ->
        val radio = FakeNwRadio()
        val apis = List(2) { FakeNwApi(radio, deviceId = "dev-$it", serviceName = "svc-$it") }
        val seams = apis.mapIndexed { n, api -> NwSeam(PeerId("replaced-$n"), api, seamScope(), Random(n)) }
        for (seam in seams) backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect {} }
        testScheduler.runCurrent()
        repeat(2) { apis[0].connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1")) }
        pumpUntil { false }

        val ended = lines.filter { "nw.seam.drain-end" in it.formattedMessage }
        assertAll(
            { assertEquals(setOf(Level.INFO), ended.map { it.level }.toSet()) },
            { assertTrue(seams.indices.all { n -> ended.any { "self=replaced-$n" in it.formattedMessage && "replaced-${1 - n}" in it.formattedMessage } }, "$ended") },
        )
    }

    /** A peer that stops reading is let go. The log says so, and what it lost. */
    @Test
    fun aStalledPeerAndWhatItLostAreWarnedOf() = logged { lines ->
        val radio = FakeNwRadio()
        val apis = List(2) { FakeNwApi(radio, deviceId = "dev-$it", serviceName = "svc-$it") }
        val (sender, stopped) = apis.mapIndexed { n, api -> NwSeam(PeerId("stalled-$n"), api, seamScope(), Random(n)) }
        testScheduler.runCurrent()
        apis[0].connect(NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        check(pumpUntil { sender.peers.value.size == 2 && stopped.peers.value.size == 2 })
        // Nobody reads at the far end, and this is more than its window.
        backgroundScope.launch { repeat(1_000) { sender.broadcast(ByteArray(1_000)) } }
        check(pumpUntil(steps = 3 * NwSeam.DEFAULT_STALL_BOUND.inWholeMilliseconds.toInt()) { sender.peers.value.size == 1 }) { "never let go" }
        pumpUntil { false }

        fun warned(event: String) = lines.filter { it.level == Level.WARN && "$event self=stalled-0" in it.formattedMessage && "stalled-1" in it.formattedMessage }
        assertAll(
            { assertEquals(1, warned("nw.seam.stalled").size, "$lines") },
            { assertEquals(1, warned("nw.seam.frames-lost").size, "$lines") },
        )
    }

    /** With [Overflow.FAIL] the app asked to hear of a frame that did not fit. The session goes on, so the log is where it does. */
    @Test
    fun aFrameThatDidNotFitIsWarnedOf() = logged { lines ->
        val radio = FakeNwRadio()
        val strict = NwSeam(PeerId("strict"), FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0"), seamScope(), Random(0), DeliveryPolicy(4, Overflow.FAIL))
        val far = NwSeam(PeerId("talker"), FakeNwApi(radio, deviceId = "dev-1", serviceName = "svc-1"), seamScope(), Random(1))
        radio.connect("dev-0", NwEndpoint(id = "ep-dev-1", serviceName = "svc-1"))
        check(pumpUntil { strict.peers.value.size == 2 && far.peers.value.size == 2 })

        backgroundScope.launch { repeat(20) { far.broadcast(byteArrayOf(it.toByte())) } }
        check(pumpUntil { strict.peers.value.size == 1 }) { "nothing was refused" }

        val line = lines.single { "nw.seam.link-lost self=strict" in it.formattedMessage }
        assertAll(
            { assertEquals(Level.WARN, line.level) },
            { assertTrue("talker" in line.formattedMessage && "FrameOverflow" in line.formattedMessage, line.formattedMessage) },
        )
    }

    /** An old phone and a new one never meet. This line is the only thing that says why. */
    @Test
    fun aFarEndThatThisBuildCannotReadIsWarnedOf() = logged { lines ->
        val radio = FakeNwRadio()
        NwSeam(PeerId("new"), FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0"), seamScope(), Random(0))
        val old = BareDevice(radio, "dev-9")
        val mute = BareDevice(radio, "dev-8")

        mute.dial("dev-0")
        old.send(old.dial("dev-0"), encodeFrame("another greeting".encodeToByteArray()))
        testScheduler.advanceTimeBy(11.seconds)

        val notOpened = lines.filter { "nw.seam.link-not-opened" in it.formattedMessage }
        assertEquals(listOf(Level.WARN, Level.INFO), notOpened.map { it.level }, "the old one, and then the one that said nothing: $notOpened")
    }

    private fun logged(body: suspend TestScope.(List<ILoggingEvent>) -> Unit) {
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.nw.NwSeam") as Logger
        val before = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            nwTest { body(appender.list) }
        } finally {
            logger.detachAppender(appender)
            logger.level = before
        }
    }
}
