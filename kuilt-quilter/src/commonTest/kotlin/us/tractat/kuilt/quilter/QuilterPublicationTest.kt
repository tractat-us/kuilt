/**
 * How a [Quilter] publishes once publication moved after its lock is let go (#4128): a write is
 * published before it returns, nested writes included; at rest the published view is the truth;
 * and the opt-in [Quilter.writeWithoutPublishing] publishes nothing, and sends nothing, until
 * [Quilter.publish] or the next section anywhere.
 */
@file:OptIn(QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QuilterPublicationTest {

    private fun counter(seam: Seam, scope: CoroutineScope, seed: Int): Quilter<GCounter> = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = GCounter.ZERO,
        messageSerializer = QuiltMessage.serializer(GCounter.serializer()),
        scope = scope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = virtualClock(scope),
        random = Random(seed),
    )

    private fun Quilter<GCounter>.inc() = mutate { it.inc(replica, 1L) }

    @Test
    fun eachWriterPublishesItsWriteBeforeItReturns() = runTest(UnconfinedTestDispatcher()) {
        val q = counter(InMemoryLoom().host(Pattern("own-write")), backgroundScope, 1)
        q.apply(GCounter.ZERO.inc(q.replica, 1L))
        val afterApply = q.state.value.value
        q.inc()
        val afterMutate = q.state.value.value
        q.mutateOrSkip { it.inc(q.replica, 1L) }
        val afterMutateOrSkip = q.state.value.value
        assertEquals(listOf(1L, 2L, 3L), listOf(afterApply, afterMutate, afterMutateOrSkip))
    }

    @Test
    fun aWriteFromAnInlineCollectorIsPublishedBeforeItReturns() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val a = counter(loom.host(Pattern("nested-write")), backgroundScope, 1)
        val b = counter(loom.join(InMemoryTag("b")), backgroundScope, 2)
        testScheduler.runCurrent()
        // Resumed inline by a's own write, and by the merge of a's delta into b: each writes once and
        // reads the flow straight after, which must already show the write.
        val nested = mutableMapOf<String, Pair<Long, Long>>()
        fun Quilter<GCounter>.writeOnceFromACollector(name: String) = backgroundScope.launch {
            state.collect { s ->
                if (s.value >= 1L && name !in nested) {
                    nested[name] = s.value to 0L
                    inc()
                    nested[name] = s.value to state.value.value
                }
            }
        }
        a.writeOnceFromACollector("a")
        b.writeOnceFromACollector("b")
        a.inc()
        val aAfterOuter = a.state.value.value
        testScheduler.runCurrent()
        assertAll(
            { assertEquals(setOf("a", "b"), nested.keys, "both collectors wrote (the rig fired)") },
            {
                assertEquals(
                    nested.mapValues { (_, seen) -> seen.first + 1 },
                    nested.mapValues { (_, seen) -> seen.second },
                    "each nested write is published when it returns",
                )
            },
            // b's nested write can reach a inline, during a's outer write, so a can end past its own two.
            {
                val nestedSaw = nested["a"]?.second ?: 0L
                assertTrue(aAfterOuter >= maxOf(2L, nestedSaw), "the outer write returns with its nested write published: $aAfterOuter, nested saw $nestedSaw")
            },
        )
    }

    @Test
    fun atRestEveryReplicaPublishesItsTruth() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val a = counter(loom.host(Pattern("at-rest")), backgroundScope, 1)
        val b = counter(loom.join(InMemoryTag("b")), backgroundScope, 2)
        val replicas = mutableListOf(a, b)
        val mismatches = mutableListOf<String>()
        fun look(step: String) {
            testScheduler.runCurrent()
            replicas.forEachIndexed { i, q ->
                val truth = q.truthForTest()
                val published = q.publishedForTest
                if (truth.version != published.version || truth.state !== published.state) {
                    mismatches += "$step: replica $i published v${published.version}, truth v${truth.version}"
                }
            }
        }
        look("linked")
        a.inc()
        look("a wrote")
        b.inc()
        look("b wrote")
        replicas += counter(loom.join(InMemoryTag("c")), backgroundScope, 3)
        look("c joined")
        a.mutateOrSkip { null }
        look("a declined")
        assertAll(
            { assertEquals(emptyList(), mismatches) },
            { assertTrue(replicas.all { it.publishedForTest.version > 0L }, "every replica published at least once") },
            { assertEquals(listOf(2L, 2L, 2L), replicas.map { it.state.value.value }, "all three converged") },
        )
    }

    @Test
    fun aWriteWithoutPublishingWaitsForPublish() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val a = counter(loom.host(Pattern("without-publishing")), backgroundScope, 1)
        val b = counter(loom.join(InMemoryTag("b")), backgroundScope, 2)
        testScheduler.runCurrent()
        a.writeWithoutPublishing { a.inc() }
        testScheduler.runCurrent()
        val held = listOf(a.state.value.value, a.current.value, b.state.value.value)
        a.publish()
        testScheduler.runCurrent()
        val published = listOf(a.state.value.value, a.current.value, b.state.value.value)
        assertAll(
            { assertEquals(listOf(0L, 1L, 0L), held, "unpublished: a's flow, a's current, b, which no frame reached") },
            { assertEquals(listOf(1L, 1L, 1L), published, "after publish(): the flow, current, and b") },
        )
    }

    @Test
    fun aWriteWithoutPublishingIsPublishedByTheNextSection() = runTest(UnconfinedTestDispatcher()) {
        val q = counter(InMemoryLoom().host(Pattern("next-section")), backgroundScope, 1)
        q.writeWithoutPublishing { q.inc() }
        val before = q.state.value.value
        q.inc()
        assertAll(
            { assertEquals(0L, before, "unpublished") },
            { assertEquals(2L, q.state.value.value, "the next write publishes both") },
            { assertSame(q.truthForTest().state, q.publishedForTest.state, "published equals the truth") },
        )
    }

}
