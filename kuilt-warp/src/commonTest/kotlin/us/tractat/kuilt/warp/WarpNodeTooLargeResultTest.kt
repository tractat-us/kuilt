@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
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

    /** Bob's connection carries less than Ann's, and the ids of her tasks fit hers only. */
    @Test
    fun aTaskWhoseIdIsTooLongForThisNodeDoesNotEndItsQueue() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job) + CoroutineExceptionHandler { _, e -> uncaught += e })
        val byBob = mutableListOf<Int>()
        val ann = node(Limited(loom.host(Pattern("work"))), scope)
        val narrow = Limited(loom.join(InMemoryTag("bob")), limit = 300)
        node(narrow, scope, onRun = { byBob += it })
        drain()
        repeat(6) { n -> ann.enqueue(TaskId("long$n".padEnd(280, 'x')), TaskDescriptor(grow, "1".encodeToByteArray())) }
        drain()
        val before = byBob.size
        repeat(8) { n -> ann.enqueue(TaskId("s$n"), TaskDescriptor(grow, "2".encodeToByteArray())) }
        drain()
        val longDone = ann.results.taskIds.count { it.value.startsWith("long") }
        narrow.maxPayloadBytes = LIMIT
        repeat(2) { n ->
            ann.enqueue(TaskId("later$n"), TaskDescriptor(grow, "3".encodeToByteArray()))
            drain()
        }

        assertAll(
            { assertEquals(emptyList(), uncaught) },
            { assertTrue(longDone < 6, "rig: Bob owns some of the long ones") },
            // Whether Ann reads the results depends on when his results learn the new limit, so this counts the runs.
            { assertEquals(6 - longDone, byBob.count { it == 1 }, "he runs them once his connection carries more") },
            { assertEquals(0, before, "and does not run what he cannot claim") },
            { assertEquals(8, ann.results.taskIds.count { it.value.startsWith("s") }) },
            { assertTrue(byBob.size > 0, "rig: Bob owns some of the short ones") },
        )
    }

    /** The id alone is so long that not even the note fits which says that the result is too large. */
    @Test
    fun aTaskWhoseEndNobodyCanBeToldRunsOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val runs = mutableListOf<Int>()
        val ann = node(Limited(InMemoryLoom().host(Pattern("work")), limit = 500), onRun = { runs += it })
        drain()
        val lengths = (200..420 step 20).filter { length ->
            runCatchingCancellable { ann.enqueue(TaskId("t".padEnd(length, 'x')), TaskDescriptor(grow, "600".encodeToByteArray())) }
                .onFailure { assertTrue(it is WriteTooLarge, "$it") }.isSuccess
        }
        drain()
        repeat(10) { n ->
            ann.enqueue(TaskId("s$n"), TaskDescriptor(grow, "1".encodeToByteArray()))
            drain(rounds = 2)
        }
        val told = ann.results.taskIds.count { it.value.startsWith("t") }
        assertAll(
            { assertTrue(told in 1 until lengths.size, "rig: $told of ${lengths.size} could be told") },
            { assertEquals(lengths.size, runs.count { it == 600 }, "each ran once") },
        )
    }

    private fun TestScope.drain(rounds: Int = 20) = drainAntiEntropy(config.antiEntropyInterval, rounds = rounds, settleWindow = ClaimStrategy.DEFAULT_SETTLE_WINDOW)

    private fun TestScope.node(seam: Seam, scope: CoroutineScope = backgroundScope, onRun: (Int) -> Unit = {}) = WarpNode(
        selfId = seam.selfId,
        seam = seam,
        rosterFlow = seam.peers,
        scope = scope,
        quilterConfig = config,
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        registry = OpRegistry().also { it.register(grow, Op { args -> args.decodeToString().toInt().let { onRun(it); ByteArray(it) } }) },
        epoch = 0L,
        replicationClock = MonotonicMillis { testScheduler.currentTime },
    )

    private class Limited(private val inner: Seam, limit: Int = LIMIT) : Seam by inner {
        override var maxPayloadBytes: Int = limit
    }

    private companion object {
        const val LIMIT = 2_000
    }
}
