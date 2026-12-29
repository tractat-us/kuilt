@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Two nodes over a [GossipSeam], with no work to do (#4853). The overlay runs heartbeats of the same kind as theirs, and used to keep
 * theirs to itself too, so each took the other for gone after 15 s.
 */
class WarpNodeOverGossipTest {
    @Test
    fun nodesWithNothingToDoKeepEachOther() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val nodes = listOf(loom.host(Pattern("table")), loom.join(InMemoryTag("table"))).mapIndexed { n, link ->
            val overlay = GossipSeam(link, Random(n), clock, jitter = Duration.ZERO..Duration.ZERO).also { it.start(backgroundScope) }
            WarpNode(
                selfId = overlay.selfId,
                seam = overlay,
                rosterFlow = overlay.peers,
                scope = backgroundScope,
                quilterConfig = QuilterConfig(expectVirtualTime = true),
                clock = clock,
                registry = OpRegistry(),
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )
        }
        val missed = mutableListOf<String>()
        repeat(5.minutes.inWholeSeconds.toInt()) { second ->
            delay(1.seconds)
            nodes.forEachIndexed { n, node -> if (node.partitionedPeersForTest().isNotEmpty()) missed += "$second s at $n" }
        }
        assertEquals(emptyList(), missed)
        nodes.forEach { it.close() }
    }
}
