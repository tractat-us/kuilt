package us.tractat.kuilt.game

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertRealTimeCheckNames
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import kotlin.random.Random
import kotlin.test.Test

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
            assertRealTimeCheckNames("GamePresence", "clock", "random") {
                GamePresence(seam, backgroundScope)
            }
        }

    @Test
    fun gameHostNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("host-real-time"))
            assertRealTimeCheckNames("gameHost", "presenceClock", "presenceRandom") {
                backgroundScope.gameHost(seam, peerCount = 1, clock = inertTestClock)
            }
        }

    @Test
    fun gameJoinNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("join-real-time"))
            assertRealTimeCheckNames("gameJoin", "presenceClock", "presenceRandom") {
                backgroundScope.gameJoin(seam)
            }
        }

    @Test
    fun gameSpectateNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("spectate-real-time"))
            assertRealTimeCheckNames("gameSpectate", "presenceClock", "presenceRandom") {
                backgroundScope.gameSpectate(seam)
            }
        }

    /** The time of day is checked by itself (#4828). `gameHost` and the room wrappers require one, with no default. */
    @Test
    fun aRealWallClockIsRefusedByName() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("wall-clock-real-time"))
            assertRealTimeCheckNames("GamePresence", "wallClock") {
                GamePresence(seam, backgroundScope, clock = monotonic(), random = Random(1))
            }
            assertRealTimeCheckNames("gameJoin", "presenceWallClock") {
                backgroundScope.gameJoin(seam, presenceClock = monotonic(), presenceRandom = Random(1))
            }
            assertRealTimeCheckNames("gameSpectate", "presenceWallClock") {
                backgroundScope.gameSpectate(seam, presenceClock = monotonic(), presenceRandom = Random(1))
            }
        }

    @Test
    fun gameHostedNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("gameHosted", "presenceClock", "presenceRandom") {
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
            assertRealTimeCheckNames("gameHostedRoom", "presenceClock", "presenceRandom") {
                backgroundScope.gameHostedRoom(InMemoryLoom(), "hosted-room-real-time", peerCount = 1, clock = inertTestClock)
            }
        }

    @Test
    fun gameJoinRoomNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("gameJoinRoom", "presenceClock", "presenceRandom") {
                backgroundScope.gameJoinRoom(InMemoryLoom(), "join-room-real-time", clock = inertTestClock)
            }
        }
}

