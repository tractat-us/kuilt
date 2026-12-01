package us.tractat.kuilt.demo

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
            val message = assertFailsWith<IllegalStateException> {
                session.host(Pattern("patchwork-real-time"))
            }.message.orEmpty()
            assertAll(
                {
                    assertTrue(
                        message.startsWith("PatchworkSession constructed under a TestDispatcher"),
                        "names PatchworkSession, whose parameters carry the sources: $message",
                    )
                },
                { assertTrue("as `replicationClock`." in message, "tells the caller to pass `replicationClock`: $message") },
                { assertTrue("as `replicationRandom`." in message, "tells the caller to pass `replicationRandom`: $message") },
            )
        }
}
