package us.tractat.kuilt.demo

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertRealTimeCheckNames
import kotlin.test.Test

/**
 * Under a `TestDispatcher`, a [PatchworkSession] left on its real-time defaults throws when it
 * goes online, naming `PatchworkSession` and the constructor parameters that carry the clock and
 * random, not the `Quilter` it builds then (#3890). Building the session stays legal: it builds no
 * `Quilter` until it connects, so it reads no time until then either.
 */
class PatchworkRealTimeEntryPointTest {

    @Test
    fun patchworkSessionNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val session = PatchworkSession(
                loom = InMemoryLoom(),
                stitcher = ReplicaId("alice"),
                scope = backgroundScope,
                clock = { 0L },
            )
            assertRealTimeCheckNames("PatchworkSession", "replicationClock", "replicationRandom") {
                session.host(Pattern("patchwork-real-time"))
            }
        }
}
