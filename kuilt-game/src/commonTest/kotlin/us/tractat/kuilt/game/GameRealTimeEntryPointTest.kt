package us.tractat.kuilt.game

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Under a `TestDispatcher`, every game entry point left on its real-time defaults throws naming
 * itself and its own parameters, `presenceClock` and `presenceRandom`, not the presence `Quilter`
 * it builds (#3890). The consumer called `gameHost`; `clock` and `random` would point it at a
 * `clock` parameter that is wall time.
 *
 * Each test calls one entry point with every default and pins the message's opening and each
 * parameter it must name, so renaming a parameter without its hint reds here.
 */
class GameRealTimeEntryPointTest {

    @Test
    fun gamePresenceNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("presence-real-time"))
            assertNamesItsParameters("GamePresence", "clock", "random") {
                GamePresence(seam, backgroundScope)
            }
        }

    @Test
    fun gameHostNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("host-real-time"))
            assertNamesItsParameters("gameHost", "presenceClock", "presenceRandom") {
                backgroundScope.gameHost(seam, peerCount = 1, clock = inertTestClock)
            }
        }

    @Test
    fun gameJoinNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("join-real-time"))
            assertNamesItsParameters("gameJoin", "presenceClock", "presenceRandom") {
                backgroundScope.gameJoin(seam)
            }
        }

    @Test
    fun gameSpectateNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("spectate-real-time"))
            assertNamesItsParameters("gameSpectate", "presenceClock", "presenceRandom") {
                backgroundScope.gameSpectate(seam)
            }
        }

    @Test
    fun gameHostedNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertNamesItsParameters("gameHosted", "presenceClock", "presenceRandom") {
                backgroundScope.gameHosted(
                    selfId = PeerId("hub"),
                    source = InMemoryConnectionSource(),
                    peerCount = 1,
                    clock = inertTestClock,
                )
            }
        }

    @Test
    fun gameHostedRoomNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertNamesItsParameters("gameHostedRoom", "presenceClock", "presenceRandom") {
                backgroundScope.gameHostedRoom(InMemoryLoom(), "hosted-room-real-time", peerCount = 1, clock = inertTestClock)
            }
        }

    @Test
    fun gameJoinRoomNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertNamesItsParameters("gameJoinRoom", "presenceClock", "presenceRandom") {
                backgroundScope.gameJoinRoom(InMemoryLoom(), "join-room-real-time", clock = inertTestClock)
            }
        }
}

/**
 * Asserts [build] throws the real-time check of [entryPoint] itself: the message opens with the
 * entry point, and tells the caller to pass each of [parameters].
 */
internal inline fun assertNamesItsParameters(entryPoint: String, vararg parameters: String, build: () -> Unit) {
    val message = assertFailsWith<IllegalStateException> { build() }.message.orEmpty()
    assertAll(
        {
            assertTrue(
                message.startsWith("$entryPoint constructed under a TestDispatcher"),
                "names $entryPoint, the entry point the caller called: $message",
            )
        },
        *parameters.map { parameter ->
            { assertTrue("as `$parameter`." in message, "tells the caller to pass `$parameter`: $message") }
        }.toTypedArray(),
    )
}
