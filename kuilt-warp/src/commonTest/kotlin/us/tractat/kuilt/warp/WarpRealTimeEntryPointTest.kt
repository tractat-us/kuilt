package us.tractat.kuilt.warp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertRealTimeCheckNames
import kotlin.test.Test
import kotlin.time.Instant

/**
 * Under a `TestDispatcher`, a warp entry point left on its real-time clock throws naming itself
 * and `replicationClock`, not the `Quilter`s it builds (#3890). Each of those Quilters seeds its
 * own peer draw from the peer's id, so a consumer has no random to pass, and the message must
 * not ask for one.
 */
class WarpRealTimeEntryPointTest {

    @Test
    fun warpNodeNamesItselfAndItsClockOnly() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("warp-node-real-time"))
            assertRealTimeCheckNames("WarpNode", "replicationClock", neverMentions = listOf("Random")) {
                WarpNode(
                    selfId = seam.selfId,
                    seam = seam,
                    rosterFlow = MutableStateFlow<Set<PeerId>>(setOf(seam.selfId)),
                    scope = backgroundScope,
                    clock = { Instant.fromEpochMilliseconds(0L) },
                    registry = OpRegistry(),
                    epoch = 0L,
                )
            }
        }

    @Test
    fun bobbinExchangeNamesItselfAndItsClockOnly() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("bobbin-real-time"))
            assertRealTimeCheckNames("BobbinExchange", "replicationClock", neverMentions = listOf("Random")) {
                BobbinExchange(seam, Creel(), backgroundScope)
            }
        }

}
