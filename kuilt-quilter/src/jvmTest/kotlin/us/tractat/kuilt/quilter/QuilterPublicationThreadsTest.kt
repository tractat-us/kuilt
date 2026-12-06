/**
 * The two-thread arms of #4128's publication tests: what needs a real second thread or a real
 * immediate dispatcher, which a single-threaded `runTest` cannot give.
 *
 * No test dispatcher here, so no replicator checks its publications by itself: each arm turns the
 * oracle on with [Quilter.checkEveryPublication] and asserts it ran and never found a view that is
 * not the join of the one it replaced.
 */
@file:OptIn(QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuilterPublicationThreadsTest {

    /**
     * Thread a leaves its section first and is parked before it publishes; thread b then writes
     * and publishes. When a lands, its older view must not replace b's: the max-register keeps the
     * higher version. With a plain set the flow goes back to a's view, without b's write.
     */
    @Test
    fun aLaterPublicationOfAnEarlierViewDoesNotGoBack() {
        val pool = Executors.newFixedThreadPool(2) { r -> Thread(r).apply { isDaemon = true } }
        val escapes = Escapes()
        val scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher() + escapes.handler)
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("never-backwards")) }
            val q = Quilter(seam, GCounter.ZERO, GCounter.serializer(), scope)
            val oracle = Oracle().also { it.watch(q) }
            val parked = CountDownLatch(1)
            val resume = CountDownLatch(1)
            // Built before the hook goes in: the hook runs on every publication from any thread, so
            // it must never read a thread that does not exist yet.
            val threadA = Thread { q.mutate { it.inc(q.replica, 1L) } }.apply { isDaemon = true; name = "writer-a" }
            q.beforePublishForTest {
                if (Thread.currentThread() === threadA) {
                    parked.countDown()
                    resume.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                }
            }
            // A section of the replicator's own lands here, on a pool thread, as its peers collector's
            // first one did on main's red (#4161): the hook runs on every publication, not just the test's.
            runBlocking { scope.launch { q.publish() }.join() }
            threadA.start()
            assertTrue(parked.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS), "a parked between release and publish")
            q.mutate { it.inc(q.replica, 1L) }
            val afterB = q.state.value.value
            resume.countDown()
            threadA.join(TEST_WEDGE_BACKSTOP.inWholeMilliseconds)
            assertAll(
                { assertEquals(2L, afterB, "b's publication carries both writes") },
                { assertEquals(2L, q.state.value.value, "a's later publication of its earlier view did not take the flow back") },
                { assertEquals(q.truthForTest().version, q.publishedForTest.version, "published equals the truth at rest") },
                { oracle.assertRanAndHeld() },
                { escapes.assertNone() },
            )
        } finally {
            scope.cancel()
            pool.shutdownNow()
        }
    }

    /**
     * A write made with [Quilter.writeWithoutPublishing] is snapshotted by thread b's section, which
     * is parked before it publishes; the writer's own [Quilter.publish] must still publish the write
     * before it returns. Before every outermost section published the latest snapshot, the writer's
     * section found nothing changed and returned with the flow still behind (`AwaitReserveStress`'s
     * "the leaf was not funded" on `macosArm64`).
     */
    @Test
    fun aPublishWhoseSnapshotAnotherThreadTookStillPublishesBeforeItReturns() {
        // The replicator's own coroutines queue behind `hold` on this one thread, so no section of
        // theirs can take the snapshot first: only the two the test makes run.
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
        val hold = CountDownLatch(1)
        pool.execute { hold.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        val escapes = Escapes()
        val scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher() + escapes.handler)
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("snapshot-taken-elsewhere")) }
            val q = Quilter(seam, GCounter.ZERO, GCounter.serializer(), scope)
            val oracle = Oracle().also { it.watch(q) }
            val parked = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val threadB = Thread { q.publish() }.apply { isDaemon = true; name = "section-b" }
            var publishedWhenBParked = -1L
            q.beforePublishForTest {
                if (Thread.currentThread() === threadB) {
                    publishedWhenBParked = q.state.value.value
                    parked.countDown()
                    resume.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                }
            }
            q.writeWithoutPublishing { q.mutate { it.inc(q.replica, 1L) } }
            threadB.start()
            assertTrue(parked.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS), "b took the snapshot and parked before publishing it")
            q.publish()
            val afterOwnPublish = q.state.value.value
            resume.countDown()
            threadB.join(TEST_WEDGE_BACKSTOP.inWholeMilliseconds)
            assertAll(
                { assertEquals(0L, publishedWhenBParked, "the rig: b parked holding the write's only snapshot, unpublished") },
                { assertEquals(1L, afterOwnPublish, "the writer's publish() returned with its write published") },
                { assertEquals(1L, q.state.value.value, "and b's later landing changed nothing") },
                { oracle.assertRanAndHeld() },
                { escapes.assertNone() },
            )
        } finally {
            hold.countDown()
            scope.cancel()
            pool.shutdownNow()
        }
    }

    /**
     * [QuilterPublishesUnlockedTest]'s matrix on an immediate dispatcher, `Main.immediate`'s shape:
     * every replica on one thread, which resumes inline from that thread and dispatches from any other.
     * The witness is the JVM lock's own `isHeldByCurrentThread`, so a publication or a send made after
     * the last hold is counted down and before the lock is let go reads as held.
     */
    @Test
    fun onAnImmediateDispatcherEveryPublicationAndSendIsMadeWithNoLockHeld() {
        val main = Immediate("publication-immediate")
        val escapes = Escapes()
        val scope = CoroutineScope(SupervisorJob() + main + escapes.handler)
        try {
            val rig = PublicationRig { it.rawLockForTest.isHeldByCurrentThread }
            val oracle = Oracle()
            val loom = InMemoryLoom()
            fun replicator(name: String, seam: us.tractat.kuilt.core.Seam) =
                Quilter(rig.seam(name, seam), Rga.empty(), Rga.wireSerializer(kotlinx.serialization.serializer<String>()), scope)
                    .also(oracle::watch)
            val a = main.onMain { replicator("a", runBlocking { loom.host(Pattern("publication-immediate")) }).also { rig.watch("a", it, scope) } }
            val b = main.onMain { replicator("b", runBlocking { loom.join(InMemoryTag("b")) }).also { rig.watch("b", it, scope) } }
            main.settle()
            main.onMain {
                rig.phase = "apply"
                a.apply(PublicationRig.insert(a, a.state.value, "x"))
            }
            main.settle()
            main.onMain {
                rig.phase = "mutate"
                a.mutate { PublicationRig.insert(a, it, "y") }
            }
            main.settle()
            main.onMain {
                rig.phase = "mutateOrSkip"
                a.mutateOrSkip { PublicationRig.insert(a, it, "z") }
            }
            main.settle()
            val inboundOpen = CompletableDeferred<Unit>()
            main.onMain {
                rig.phase = "join"
                replicator("c", rig.seam("c", runBlocking { loom.join(InMemoryTag("c")) }, inboundOpen)).also { rig.watch("c", it, scope) }
                inboundOpen.complete(Unit)
            }
            main.settle()
            val sightings = main.onMain { rig.sightings.toList() }
            val sends = main.onMain { rig.sends.toList() }
            assertAll(
                { assertEquals(emptyList(), sightings.filter { it.held }, "collectors resumed with a lock held") },
                { assertEquals(emptyList(), sends.filter { it.held }, "frames sent with a lock held") },
                {
                    assertEquals(
                        setOf("a", "b", "c"),
                        sightings.filter { it.view == PublicationRig.Published.STATE }.map { it.replica }.toSet(),
                        "the writer, the delta merge and the whole-state merge each published (the rig fired)",
                    )
                },
                { assertTrue(sends.any { it.kind == "broadcast" } && sends.any { it.kind == "sendTo" }, "both kinds of send happened") },
                { oracle.assertRanAndHeld() },
                { escapes.assertNone() },
            )
        } finally {
            scope.cancel()
            main.executor.shutdownNow()
        }
    }

    /**
     * Keeps what a coroutine on this test's own threads throws. Without a handler on the scope it
     * goes to kotlinx-coroutines-test's global collector, which fails the next `runTest` in the JVM
     * instead, in whichever class that is: main's red after #4161 was this file's throw, charged to
     * `QuilterPublishesUnlockedTest`.
     */
    private class Escapes {
        private val caught = ConcurrentLinkedQueue<Throwable>()
        val handler = CoroutineExceptionHandler { _, failure -> caught += failure }

        fun assertNone() = assertEquals(emptyList(), caught.toList(), "a coroutine on the test's threads threw and nothing saw it")
    }

    /** Counts the checks [Quilter.checkEveryPublication] makes, from whichever thread publishes. */
    private class Oracle {
        private val checked = AtomicLong()
        private val broken = AtomicLong()

        fun watch(quilter: Quilter<*>) = quilter.checkEveryPublication { isTheJoin ->
            checked.incrementAndGet()
            if (!isTheJoin) broken.incrementAndGet()
        }

        fun assertRanAndHeld() = assertAll(
            { assertTrue(checked.get() > 0, "the oracle checked a publication (it was on)") },
            { assertEquals(0L, broken.get(), "every publication was the join of the view it replaced") },
        )
    }

    /** `Main.immediate`'s shape: dispatches only from another thread. */
    private class Immediate(name: String) : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, name).apply { isDaemon = true } }
        private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== thread

        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

        fun <T> onMain(block: () -> T): T =
            executor.submit(Callable(block)).get(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)

        /** Lets whatever the last step queued on the thread run out. */
        fun settle() = repeat(50) { onMain {} }
    }
}
