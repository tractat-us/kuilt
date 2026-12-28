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
import us.tractat.kuilt.crdt.BloomFilter
import us.tractat.kuilt.crdt.BoundedCounter
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
                stateSerializer = GCounter.serializer(),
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

    /**
     * A state that cannot be read is a warning, since what its author writes is lost from there on:
     * once for each peer and cause, and at debug level after that (#4572).
     */
    @Test
    fun quilterWarnsOnceForEachPeerWhoseStateItCannotRead() = runTest {
        val other = PeerId("hostile-frame-other")
        val seam = FakeSeam(self, setOf(self, peer, other))
        val codec = QuiltCodec(GCounter.serializer())
        val lines = linesOf("us.tractat.kuilt.crdt.Quilter") {
            Quilter(
                replica = ReplicaId(self.value),
                seam = seam,
                initial = GCounter.ZERO,
                stateSerializer = GCounter.serializer(),
                scope = backgroundScope,
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(7),
            )
            runCurrent()
            suspend fun send(from: PeerId, state: ByteArray, needs: Int = 0) = repeat(3) {
                seam.deliver(from, codec.encode(QuiltMessage.FullState(ReplicaId(from.value), state, needs = needs)))
                runCurrent()
            }
            send(peer, stateWithUnknownField(codec.encodeState(GCounter.ZERO)))
            send(other, hostileTypeNameFrame())
            send(other, codec.encodeState(GCounter.ZERO), needs = KNOWN_NEEDS + 1)
        }
        val warnings = lines.filter { it.level == Level.WARN }.map { it.formattedMessage }

        assertAll(
            { assertEquals(3, warnings.size, "$warnings") },
            { assertEquals(1, warnings.count { "unreadable" in it && peer.value in it }) },
            { assertEquals(1, warnings.count { "unreadable" in it && other.value in it }) },
            { assertEquals(1, warnings.count { "newer kuilt" in it && other.value in it }) },
            { assertTrue(warnings.all { line -> line.length < 1_000 && line.none { it.isISOControl() } }, "each is one short line") },
            { assertEquals(4, lines.count { it.level == Level.DEBUG && "unreadable" in it.formattedMessage }, "the repeats") },
        )
    }

    /** The same for a state that can be read but not merged. Its warning carries what the merge threw. */
    @Test
    fun quilterWarnsOnceForEachPeerWhoseStateItCannotMerge() = runTest {
        val seam = FakeSeam(self, setOf(self, peer))
        val codec = QuiltCodec(BloomFilter.serializer())
        val lines = linesOf("us.tractat.kuilt.crdt.Quilter") {
            Quilter(
                replica = ReplicaId(self.value),
                seam = seam,
                initial = BloomFilter.create(100),
                stateSerializer = BloomFilter.serializer(),
                scope = backgroundScope,
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(7),
            )
            runCurrent()
            repeat(3) {
                seam.deliver(peer, codec.encode(codec.fullState(ReplicaId(peer.value), BloomFilter.create(1_000))))
                runCurrent()
            }
        }.filter { "cannot be merged" in it.formattedMessage }

        assertAll(
            { assertEquals(listOf(Level.WARN, Level.DEBUG, Level.DEBUG), lines.map { it.level }) },
            { assertEquals("java.lang.IllegalArgumentException", lines.first().throwableProxy?.className) },
            { assertTrue(lines.drop(1).all { it.throwableProxy == null }, "the repeats are one line") },
        )
    }

    /** The one line about an undecodable frame that [name] logs while [block] runs. */
    private inline fun droppedFrameLine(name: String, block: () -> Unit): String =
        linesOf(name, block).map { it.formattedMessage }.single { "undecodable" in it && peer.value in it }

    /** What [name] logs while [block] runs, debug lines included. */
    private inline fun linesOf(name: String, block: () -> Unit): List<ILoggingEvent> {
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
        return appender.list.toList()
    }
}
