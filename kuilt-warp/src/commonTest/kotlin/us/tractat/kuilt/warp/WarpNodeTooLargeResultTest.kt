@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.WriteTooLarge
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.drainAntiEntropy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** What a task makes can be more than the connection carries (#3144). Then everybody learns that, and the node goes on. */
class WarpNodeTooLargeResultTest {
    private val config = QuilterConfig(antiEntropyInterval = 100.milliseconds, fullStateRetryInterval = 150.milliseconds, expectVirtualTime = true)
    private val grow = OpId("grow")

    @Test
    fun aResultThatIsTooLargeIsAFailureThatEverybodyReads() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val ann = node(Limited(loom.host(Pattern("work"))))
        val bob = node(Limited(loom.join(InMemoryTag("bob"))))
        val tasks = mapOf(TaskId("large") to LIMIT, TaskId("small") to 1)
        tasks.forEach { (id, size) -> ann.enqueue(id, TaskDescriptor(grow, size.toString().encodeToByteArray())) }
        assertFailsWith<WriteTooLarge> { ann.enqueue(TaskId("no room"), TaskDescriptor(grow, ByteArray(LIMIT))) }
        drainAntiEntropy(config.antiEntropyInterval, rounds = 20, settleWindow = ClaimStrategy.DEFAULT_SETTLE_WINDOW)

        assertAll(
            *listOf(ann, bob).flatMap { node ->
                val results = node.results
                listOf(
                    { assertEquals(tasks.keys, results.taskIds) },
                    { assertTrue("too large to share" in results[TaskId("large")]?.error.orEmpty(), "${results[TaskId("large")]}") },
                    { assertEquals(1, results[TaskId("small")]?.bytes?.size) },
                )
            }.toTypedArray(),
        )
    }

    private fun TestScope.node(seam: Seam) = WarpNode(
        selfId = seam.selfId,
        seam = seam,
        rosterFlow = seam.peers,
        scope = backgroundScope,
        quilterConfig = config,
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        registry = OpRegistry().also { it.register(grow, Op { args -> ByteArray(args.decodeToString().toInt()) }) },
        epoch = 0L,
        replicationClock = MonotonicMillis { testScheduler.currentTime },
    )

    private class Limited(private val inner: Seam) : Seam by inner {
        override val maxPayloadBytes: Int get() = LIMIT
    }

    private companion object {
        const val LIMIT = 2_000
    }
}
