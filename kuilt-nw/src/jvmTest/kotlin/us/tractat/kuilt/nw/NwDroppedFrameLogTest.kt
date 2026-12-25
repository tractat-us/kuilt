@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler drives the stall bound by hand

package us.tractat.kuilt.nw

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A frame that goes down with a replaced link is reported (#4368). Its peer stays in `peers` and later frames arrive,
 * so the log line is all that says one is missing. A JVM test because it reads the real log, through Logback.
 */
class NwDroppedFrameLogTest {

    private companion object {
        val STALL_BOUND = 10.seconds
        const val EVENT = "nw.seam.frame-dropped"

        /** What a payload grows by on its way to the queue: the framer's length and the wire's type byte. */
        const val OVERHEAD = 5
    }

    private class Device(val name: String, val api: FakeNwApi, val seam: NwSeam) {
        val heard = mutableListOf<String>()
    }

    /** Every link has a smaller nonce than the one before, so each replaces it. */
    private class Descending : Random() {
        private var next = 100
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { it.fill((next--).toByte(), fromIndex, toIndex) }
    }

    private fun TestScope.device(radio: FakeNwRadio, name: String): Device {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val seam = NwSeam(
            PeerId("peer-$name"), api, scope, Descending(),
            inboundSilenceProbe = Duration.ZERO, stallBound = STALL_BOUND, nowMillis = { testScheduler.currentTime },
        )
        return Device(name, api, seam).also { device ->
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { device.heard += it.toByteArray().decodeToString() } }
        }
    }

    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    private suspend fun TestScope.link(radio: FakeNwRadio, from: Device, to: Device): Link =
        radio.connect(from.name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}")).also { pump() }

    /** All of the frame may be with the far end, so it is not sent again. Here none of it is. */
    @Test
    fun aFrameThatMayHaveArrivedIsReportedWhenItsReplacedLinkIsLetGo() = withCapture { warnings ->
        val radio = FakeNwRadio()
        val (a, c) = device(radio, "may-a") to device(radio, "may-c")
        val first = link(radio, a, c)
        a.api.beforeSend = { on, _ -> if (on == first.dialerConnectionId) awaitCancellation() }
        a.seam.sendTo(c.seam.selfId, "stuck".encodeToByteArray())
        pump()
        link(radio, a, c)
        testScheduler.advanceTimeBy(STALL_BOUND)
        pump()
        a.seam.sendTo(c.seam.selfId, "later".encodeToByteArray())
        pump()

        val line = warnings("may-a").single()
        assertAll(
            { assertEquals(listOf("later"), c.heard, "rig: one is missing and the peer is still there") },
            { assertContains(line, "connId=${first.dialerConnectionId.value} ") },
            { assertContains(line, "peer=peer-may-c ") },
            { assertContains(line, "frames=1 bytes=${"stuck".length + OVERHEAD} ") },
            { assertTrue("stuck" !in line, "no content") },
            { assertEquals(emptyList(), warnings("may-c")) },
        )
    }

    /** The frame would go out again on the link that replaced this one, but that has gone too. */
    @Test
    fun aFrameWithNoLinkToGoOutOnAgainIsReported() = withCapture { warnings ->
        val radio = FakeNwRadio()
        val (a, c) = device(radio, "gone-a") to device(radio, "gone-c")
        val first = link(radio, a, c)
        var pieces = 0
        a.api.beforeSend = { on, _ -> if (on == first.dialerConnectionId && ++pieces == 2) awaitCancellation() }
        val size = NwSeam.MAX_WRITE_BYTES * 3
        a.seam.sendTo(c.seam.selfId, ByteArray(size))
        pump()
        val second = link(radio, a, c)
        radio.disconnect(a.name, second.dialerConnectionId)
        pump()
        val early = warnings("gone-a")
        testScheduler.advanceTimeBy(STALL_BOUND)
        pump()

        assertAll(
            { assertEquals(emptyList(), early, "rig: the first link still has it") },
            { assertContains(warnings("gone-a").single(), "frames=1 bytes=${size + OVERHEAD} ") },
        )
    }

    /** CONTROL: a frame that goes out again on the new link is not missing. */
    @Test
    fun aFrameThatIsSentAgainIsNotReported() = withCapture { warnings ->
        val radio = FakeNwRadio()
        val (a, c) = device(radio, "again-a") to device(radio, "again-c")
        val first = link(radio, a, c)
        var pieces = 0
        a.api.beforeSend = { on, _ -> if (on == first.dialerConnectionId && ++pieces == 2) awaitCancellation() }
        a.seam.sendTo(c.seam.selfId, ByteArray(NwSeam.MAX_WRITE_BYTES * 3))
        pump()
        link(radio, a, c)
        testScheduler.advanceTimeBy(STALL_BOUND)
        pump()

        assertAll(
            { assertEquals(1, c.heard.size, "rig: it came on the new link") },
            { assertEquals(emptyList(), warnings("again-a")) },
        )
    }

    /** Runs [body] with a reader of the reports a seam has made so far, named by its device. */
    private fun withCapture(body: suspend TestScope.(warnings: (device: String) -> List<String>) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val logger = LoggerFactory.getLogger("us.tractat.kuilt.nw") as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                body { device ->
                    appender.list.toList().filter { it.level == Level.WARN }.map { it.formattedMessage }
                        .filter { it.startsWith(EVENT) && "self=peer-$device " in it }
                }
            } finally {
                logger.detachAppender(appender)
                appender.stop()
            }
        }
}
