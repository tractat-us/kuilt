@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.BoundedCounter
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import kotlin.random.Random
import kotlin.test.Test

/** A frame that does not decode leaves one short DEBUG line, whatever text the peer put in it (#4628). */
class UndecodableFrameLogTest {
    private val self = PeerId("hostile-frame-self")
    private val peer = PeerId("hostile-frame-peer")

    @Test
    fun quilterLogsAShortLine() = runTest {
        val seam = FakeSeam(self, setOf(self, peer))
        val line = droppedFrameLine("us.tractat.kuilt.crdt.Quilter") {
            Quilter(
                replica = ReplicaId(self.value),
                seam = seam,
                initial = GCounter.ZERO,
                messageSerializer = QuiltMessage.serializer(GCounter.serializer()),
                scope = backgroundScope,
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(7),
            )
            runCurrent()
            seam.deliver(peer, hostileTypeNameFrame())
            runCurrent()
        }
        assertShortAndOnOneLine(line)
    }

    @Test
    fun transferCoordinatorLogsAShortLine() = runTest {
        val seam = FakeSeam(self, setOf(self, peer))
        val line = droppedFrameLine("us.tractat.kuilt.quilter.BoundedCounterTransferCoordinator") {
            BoundedCounterTransferCoordinator(
                coordSeam = seam,
                state = MutableStateFlow(BoundedCounter.init(mapOf(ReplicaId(self.value) to 100L))),
                self = ReplicaId(self.value),
                applyTransfer = {},
                scope = backgroundScope,
            )
            runCurrent()
            seam.deliver(peer, hostileTypeNameFrame())
            runCurrent()
        }
        assertShortAndOnOneLine(line)
    }

    /** The one line about an undecodable frame that [name] logs while [block] runs. */
    private inline fun droppedFrameLine(name: String, block: () -> Unit): String {
        val logger = LoggerFactory.getLogger(name) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        return appender.list.map { it.formattedMessage }.single { "undecodable" in it && peer.value in it }
    }
}
