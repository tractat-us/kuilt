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
        { assertFailsWith<IllegalArgumentException> { MeshLimits(drainLimit = Duration.ZERO) } },
        { assertFailsWith<IllegalArgumentException> { MeshLimits(pathBound = Duration.ZERO) } },
        { assertFailsWith<IllegalArgumentException> { MeshLimits(maxUnreadBytes = 0) } },
    )

    /** A link's clock could not run on some of them. A `drainBound` with no end is stopped by the `drainLimit`. */
    @Test
    fun aPeerMayNotHaveForeverNorLessThanAMillisecond() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { MeshLimits(stallBound = Duration.INFINITE) } },
            { assertFailsWith<IllegalArgumentException> { MeshLimits(stallBound = 999.microseconds) } },
            { assertFailsWith<IllegalArgumentException> { MeshLimits(drainLimit = Duration.INFINITE) } },
            { assertFailsWith<IllegalArgumentException> { MeshLimits(pathBound = Duration.INFINITE) } },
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
        { assertNotEquals(MeshLimits(), MeshLimits(drainLimit = 1.seconds)) },
        { assertNotEquals(MeshLimits(), MeshLimits(pathBound = 1.seconds)) },
        { assertNotEquals(MeshLimits(), MeshLimits(maxUnreadBytes = 1)) },
    )
}
