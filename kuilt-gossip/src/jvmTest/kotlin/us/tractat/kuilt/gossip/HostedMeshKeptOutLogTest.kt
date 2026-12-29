@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.gossip

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.LinkNotOpenedException
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Whoever runs the hub can read in its log that a user is kept out, and until when (#4572). JVM only, since it reads what Logback got. */
class HostedMeshKeptOutLogTest {
    private val logger = LoggerFactory.getLogger("us.tractat.kuilt.gossip.HostedOverlay") as Logger
    private val levelBefore: Level? = logger.level
    private val appender = ListAppender<ILoggingEvent>().also {
        it.start()
        logger.level = Level.DEBUG
        logger.addAppender(it)
    }

    @AfterTest
    fun detach() {
        logger.detachAppender(appender)
        logger.level = levelBefore
    }

    @Test
    fun oneStallIsNoReasonToKeepASpokeOut(): TestResult = test {
        stall()
        assertEquals(emptyList(), infoLines())
    }

    @Test
    fun aSpokeThatNeverDialsAgainIsToldOfAsWell(): TestResult = test {
        repeat(2) { stall() }
        val atOnce = infoLines()
        testScope.advanceTimeBy(11.seconds)
        assertEquals(listOf(KEPT_OUT), atOnce)
        assertEquals(listOf(KEPT_OUT, MAY_COME_BACK), infoLines())
    }

    @Test
    fun eachRefusedDialIsNoMoreThanADebugLine(): TestResult = test {
        repeat(2) { stall() }
        repeat(3) { dial() }
        assertEquals(listOf(KEPT_OUT), infoLines())
        assertEquals(3, lines(Level.DEBUG).count { "Refused(" in it }, "${lines(Level.DEBUG)}")
    }

    /** It is kept out for longer the next time, and each time has its own two lines. */
    @Test
    fun theNextTimeIsToldAgain(): TestResult = test {
        repeat(2) { stall() }
        testScope.advanceTimeBy(11.seconds)
        stall()
        testScope.advanceTimeBy(21.seconds)
        assertEquals(listOf(KEPT_OUT, MAY_COME_BACK, KEPT_OUT, MAY_COME_BACK), infoLines())
    }

    @Test
    fun aHubThatClosesLetsNobodyBackIn(): TestResult = test {
        repeat(2) { stall() }
        hub.close()
        testScope.advanceTimeBy(60.seconds)
        assertEquals(listOf(KEPT_OUT), infoLines())
    }

    /** Whatever the mesh tells of a spoke is in the log, for whoever looks closer. */
    @Test
    fun whatTheMeshTellsIsADebugLine(): TestResult = test {
        stall()
        assertEquals(
            listOf("hostedMesh: Stalled(spoke, refusedFor=0s)", "hostedMesh: FramesLost(spoke, frames=1, bytes=1)"),
            lines(Level.DEBUG),
        )
    }

    @Test
    fun aSpokeIsLetGoAfterTheHostsOwnBound(): TestResult = test(MeshLimits(stallBound = 3.seconds)) { stall(after = 3.seconds) }

    private fun lines(level: Level) = appender.list.filter { it.level == level }.map { it.formattedMessage }
    private fun infoLines() = lines(Level.INFO)

    private class Rig(val testScope: TestScope, val hub: Seam, private val source: InMemoryConnectionSource) {
        /** The spoke dials, whether or not it is let in. */
        suspend fun dial(): HoldableConnection {
            val (hubEnd, spokeEnd) = connectionPair()
            testScope.backgroundScope.launch {
                try {
                    peerMesh(SPOKE, listOf(spokeEnd), StandardTestDispatcher(testScope.testScheduler))
                } catch (_: LinkNotOpenedException) {
                    // It was not let in.
                }
            }
            val link = HoldableConnection(hubEnd)
            source.offer(link)
            testScope.runCurrent()
            return link
        }

        /** The spoke dials, takes nothing of the next frame, and is let go. */
        suspend fun stall(after: Duration = 10.seconds) {
            val link = dial()
            assertEquals(setOf(HUB, SPOKE), hub.peers.value, "rig: it has to be in to stall")
            link.hold()
            hub.broadcast(byteArrayOf(1))
            testScope.advanceTimeBy(after - 1.seconds)
            assertEquals(setOf(HUB, SPOKE), hub.peers.value, "it has a second left")
            testScope.advanceTimeBy(1.seconds)
            testScope.runCurrent()
            assertEquals(setOf(HUB), hub.peers.value, "rig: it was let go")
        }
    }

    private fun test(limits: MeshLimits = MeshLimits(), body: suspend Rig.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val source = InMemoryConnectionSource()
        val context = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)
        val hub = backgroundScope.hostedMesh(HUB, source, context, limits = limits)
        runCurrent()
        Rig(this, hub, source).body()
        hub.close()
    }

    private companion object {
        val HUB = PeerId("hub")
        val SPOKE = PeerId("spoke")
        const val KEPT_OUT = "hostedMesh: spoke stopped reading more than once, and is kept out for now"
        const val MAY_COME_BACK = "hostedMesh: spoke may come back now"
    }
}
