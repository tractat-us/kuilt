package us.tractat.kuilt.nearby

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.TestScope
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a phone's log has to warn of, since nothing else tells the app. A JVM test because it reads the real log, through Logback. */
class NearbySeamLogTest {

    /** With [Overflow.FAIL] the app asked to hear of a frame that did not fit. The session's end does not name it, so the log does. */
    @Test
    fun aFrameThatDidNotFitIsWarnedOf() = logged { lines ->
        val rig = SeamRig(this, PeerId("strict"), DeliveryPolicy(4, Overflow.FAIL))
        rig.meet(ENDPOINT, PeerId("talker"))

        rig.phone.say(*Array(20) { "$it" })
        testScheduler.runCurrent()

        val line = lines.single { "nearby.seam.link-lost self=strict" in it.formattedMessage }
        assertAll(
            { assertEquals(Level.WARN, line.level) },
            { assertTrue("talker" in line.formattedMessage && "FrameOverflow" in line.formattedMessage, line.formattedMessage) },
        )
    }

    /** An old phone and a new one never meet, and a host is told by nothing else. One that says nothing may only have walked off. */
    @Test
    fun aFarEndThatThisBuildCannotReadIsWarnedOf() = logged { lines ->
        val rig = SeamRig(this, PeerId("new"))
        val mute = rig.seam.connecting("ep-mute")
        assertFailsWith<ConnectionFailedException> { rig.seam.open(mute) }
        testScheduler.advanceTimeBy(1.seconds)
        val afterTheMute = lines.filter { it.level == Level.WARN }

        val old = rig.seam.connecting(ENDPOINT)
        rig.api.payloads.tell(PayloadReceived(ENDPOINT, "6f1c2a7e-phone".encodeToByteArray()))
        assertFailsWith<ConnectionFailedException> { rig.seam.open(old) }

        assertAll(
            { assertEquals(emptyList(), afterTheMute) },
            { assertEquals(1, lines.count { it.level == Level.WARN && "nearby.seam.link-cut endpoint=$ENDPOINT self=new" in it.formattedMessage && "its kuilt is an older one" in it.formattedMessage }, "$lines") },
        )
        rig.seam.close()
    }

    /** The phone was put away with a message on its way. Nobody needs to look into that. */
    @Test
    fun aPayloadThatIsLostAsTheFarEndHangsUpIsNoWarning() = logged { lines ->
        val rig = SeamRig(this, PeerId("new"))
        rig.meet(ENDPOINT, PeerId("remote"))

        rig.api.losses.tell(PayloadLost(ENDPOINT, "canceled"))
        rig.api.disconnects.tell(EndpointDisconnected(ENDPOINT))
        testScheduler.advanceTimeBy(1.seconds)

        assertAll(
            { assertIs<SeamState.Torn>(rig.seam.state.value, "rig") },
            { assertEquals(emptyList(), lines.filter { it.level == Level.WARN }) },
        )
    }

    private fun logged(body: suspend TestScope.(List<ILoggingEvent>) -> Unit) {
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.nearby.NearbySeam") as Logger
        val before = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            nearbyTest { body(appender.list) }
        } finally {
            logger.detachAppender(appender)
            logger.level = before
        }
    }

    private companion object {
        const val ENDPOINT = "ep-remote"
    }
}
