package us.tractat.kuilt.heddle

import kotlinx.coroutines.flow.MutableStateFlow
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * [Versioned] is the max-register [HeddleNode.unreachable] publishes through (#4165): two threads
 * that let go of the node's lock in one order may publish in the other, and the later snapshot has
 * to win whichever lands last.
 */
class VersionedTest {
    @Test
    fun anOlderSnapshotPublishedLastLeavesTheNewerOne() {
        val first = Versioned(0L, emptySet<String>()).moveTo(setOf("a"))
        val second = first.moveTo(setOf("a", "b"))
        val published = MutableStateFlow(Versioned(0L, emptySet<String>()))
        published.publishNewer(second)
        published.publishNewer(first)
        assertAll(
            { assertEquals(2L, second.version, "rig: each change took the next version") },
            { assertSame(second, published.value, "the newer snapshot stays published") },
        )
    }

    @Test
    fun aMoveToTheSameValueKeepsTheVersion() {
        val held = Versioned(3L, setOf("a"))
        assertSame(held, held.moveTo(setOf("a")), "no change, no new version, so nothing new to publish")
    }

    @Test
    fun theValueViewShowsWhatIsPublished() {
        val published = MutableStateFlow(Versioned(0L, setOf("a")))
        val view = VersionedValue(published)
        published.publishNewer(Versioned(1L, setOf("b")))
        assertEquals(setOf("b"), view.value)
    }
}
