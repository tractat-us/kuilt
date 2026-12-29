package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class MeshLimitsTest {
    /** Each would switch something off, and not tune it. */
    @Test
    fun noLimitMayBeZero() = assertAll(
        { assertFailsWith<IllegalArgumentException> { MeshLimits(stallBound = Duration.ZERO) } },
        { assertFailsWith<IllegalArgumentException> { MeshLimits(maxQueuedBytes = 0) } },
        { assertFailsWith<IllegalArgumentException> { MeshLimits(drainBound = Duration.ZERO) } },
        { assertFailsWith<IllegalArgumentException> { MeshLimits(orderingHoldCapacity = 0) } },
    )

    /** A link's clock could not run on either. A drain with no end is stopped by the 30 s for all of it. */
    @Test
    fun aPeerMayNotHaveForeverNorLessThanAMillisecond() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { MeshLimits(stallBound = Duration.INFINITE) } },
            { assertFailsWith<IllegalArgumentException> { MeshLimits(stallBound = 999.microseconds) } },
        )
        MeshLimits(stallBound = 1.milliseconds, drainBound = Duration.INFINITE)
    }

    @Test
    fun limitsThatSayTheSameAreEqual() = assertAll(
        { assertEquals(MeshLimits(), MeshLimits()) },
        { assertEquals(MeshLimits().hashCode(), MeshLimits().hashCode()) },
        // Not in a set: there a different hash hides an `equals` that leaves one out.
        { assertNotEquals(MeshLimits(), MeshLimits(stallBound = 1.seconds)) },
        { assertNotEquals(MeshLimits(), MeshLimits(maxQueuedBytes = 1)) },
        { assertNotEquals(MeshLimits(), MeshLimits(drainBound = 1.seconds)) },
        { assertNotEquals(MeshLimits(), MeshLimits(orderingHoldCapacity = 1)) },
    )
}
