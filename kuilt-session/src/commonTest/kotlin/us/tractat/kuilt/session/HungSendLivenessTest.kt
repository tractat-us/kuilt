@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A member that has stopped reading, on a fabric whose sends wait for it (#4477). Every send from the
 * host to B hangs. The host must notice that B is gone, and go on hearing A.
 */
class HungSendLivenessTest {
    @Test
    fun aSilentMemberWhoseSendsHangIsPartitioned() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val star = relayStar(wedge = setOf("joiner-b"))
            star.host.wire.silence(star.joinerBId)
            run(relayHeartbeat.timeout + relayHeartbeat.interval * 2)
            assertAll(
                { assertTrue(star.host.sawPartitioned(star.joinerBId)) },
                { assertFalse(star.host.sawPartitioned(star.joinerAId), "control: A is still there") },
            )
        }

    /** B goes on pinging and sending. 256 frames is what the room's fan-out holds while one reader waits. */
    @Test
    fun aMemberWhosePongHangsDoesNotDeafenTheHost() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val star = relayStar(wedge = setOf("joiner-b"))
            run(relayHeartbeat.interval * 2)
            repeat(500) {
                star.joinerB.room.broadcast(appPayload("b$it"))
                runCurrent()
            }
            star.joinerA.room.broadcast(appPayload("from A"))
            run(1.seconds)
            assertAll(
                { assertEquals(listOf("from A"), star.host.appFramesFrom(star.joinerAId)) },
                { assertEquals("b499", star.host.appFramesFrom(star.joinerBId).lastOrNull()) },
            )
        }

    private fun TestScope.run(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }
}
