package us.tractat.kuilt.session

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What a section leaves for later runs once, in order, and with the lock let go. */
class RoomLockTest {
    private val lock = RoomLock()

    @Test
    fun whatASectionQueuesRunsInOrderOnceTheOutermostHasLetGo() {
        val ran = mutableListOf<String>()
        fun queue(name: String) = lock.afterRelease { ran += "$name held=${lock.isHeldByThisThread()}" }
        lock.withLock {
            queue("outer")
            lock.withLock { queue("inner") }
            ran += "end of the section held=${lock.isHeldByThisThread()}"
        }
        lock.withLock { ran += "the next section" }
        assertEquals(listOf("end of the section held=true", "outer held=false", "inner held=false", "the next section"), ran)
    }

    @Test
    fun aFailureLosesNeitherWhatWasQueuedNorTheLock() {
        val ran = mutableListOf<String>()
        val thrown = assertFailsWith<IllegalStateException> {
            lock.withLock {
                lock.afterRelease { error("first effect") }
                lock.afterRelease { ran += "second effect" }
                error("the section")
            }
        }
        val alone = assertFailsWith<IllegalStateException> { lock.withLock { lock.afterRelease { error("an effect alone") } } }
        assertAll(
            { assertEquals("the section", thrown.message) },
            { assertEquals(listOf("first effect"), thrown.suppressedExceptions.map { it.message }) },
            { assertEquals(listOf("second effect"), ran) },
            { assertEquals("an effect alone", alone.message) },
            { assertTrue(!lock.isHeldByThisThread(), "the lock is let go") },
        )
    }

    @Test
    fun nothingCanBeQueuedOutsideASection() {
        assertFailsWith<IllegalStateException> { lock.afterRelease { } }
    }
}
