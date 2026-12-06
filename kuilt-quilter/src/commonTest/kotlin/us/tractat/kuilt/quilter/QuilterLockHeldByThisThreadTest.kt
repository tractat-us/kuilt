/**
 * [Quilter.isLockHeldByThisThread] answers `true` only on the stack of one of the replicator's
 * locked sections (#3820): inside a transform. A collector of [Quilter.state] that a write resumes
 * inline on `UnconfinedTestDispatcher` runs after the section has let go (#4128), so it reads
 * `false` there, as it does before and after. That it answers `false` to another thread while a
 * section runs is a real-thread property, which no test pins since #4128 retired the heddle test
 * that did along with the write-stack refusal it served.
 */
@file:OptIn(QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlin.random.Random
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class QuilterLockHeldByThisThreadTest {

    @Test
    fun itIsHeldOnlyInsideALockedSectionAndNeverAtACollector() = runTest(UnconfinedTestDispatcher()) {
        val seam = InMemoryLoom().host(Pattern("lock-held-by-this-thread"))
        val quilter = Quilter(
            replica = ReplicaId(seam.selfId.value),
            seam = seam,
            initial = GCounter.ZERO,
            messageSerializer = QuiltMessage.serializer(GCounter.serializer()),
            scope = backgroundScope,
            config = QuilterConfig(expectVirtualTime = true),
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(1),
        )
        testScheduler.runCurrent()
        // Resumed inline by each write, on the write's own stack: the values it saw, and the answer there.
        val collected = mutableListOf<Pair<Long, Boolean>>()
        backgroundScope.launch { quilter.state.collect { collected += it.value to quilter.isLockHeldByThisThread() } }
        val before = quilter.isLockHeldByThisThread()
        var inTransform = false
        quilter.mutate {
            inTransform = quilter.isLockHeldByThisThread()
            it.inc(quilter.replica, 1L)
        }
        val after = quilter.isLockHeldByThisThread()
        assertAll(
            { assertFalse(before, "not held before any section") },
            { assertEquals(true, inTransform, "held inside the transform") },
            { assertEquals(listOf(0L to false, 1L to false), collected, "the collector's first look is its own, and the write's resume is outside the lock") },
            { assertFalse(after, "not held once the write has returned") },
        )
    }
}
