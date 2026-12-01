package us.tractat.kuilt.warp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
            assertNamesOnlyTheClock("WarpNode") {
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
            assertNamesOnlyTheClock("BobbinExchange") {
                BobbinExchange(seam, Creel(), backgroundScope)
            }
        }

    /**
     * Asserts [build] throws the real-time check of [entryPoint] itself: the message opens with
     * the entry point, tells the caller to pass `replicationClock`, and never mentions a random.
     */
    private inline fun assertNamesOnlyTheClock(entryPoint: String, build: () -> Unit) {
        val message = assertFailsWith<IllegalStateException> { build() }.message.orEmpty()
        assertAll(
            {
                assertTrue(
                    message.startsWith("$entryPoint constructed under a TestDispatcher"),
                    "names $entryPoint, the entry point the caller called: $message",
                )
            },
            {
                assertTrue(
                    "as `replicationClock`." in message,
                    "tells the caller to pass `replicationClock`: $message",
                )
            },
            { assertFalse("Random" in message, "the random is seeded inside, so never asked for: $message") },
        )
    }
}
