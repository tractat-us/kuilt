@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * A room over a [GossipSeam] still says goodbye when its link is slow (#4368).
 *
 * The overlay queues a broadcast for each neighbour and drops the queue on `close` (#4482), so a leave that
 * broadcast its goodbye and closed at once would lose it.
 */
class RoomLeaveOverGossipTest {

    @Test
    fun `a goodbye crosses a slow gossip link before the room closes it`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val budget = relayHeartbeat.interval
            val fabric = InMemoryLoom()
            val slow = SlowLoom(fabric)
            val host = rooms(0, fabric).host(
                Pattern("table"),
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
            )
            val joiner = rooms(1, slow).join(InMemoryTag("table"))
            host.roster.first { it.size == 1 }
            joiner.roster.first { it.size == 1 }
            val left = async { host.events.filterIsInstance<MembershipEvent.Left>().first() }
            testScheduler.runCurrent()

            // The first frame is with the link when the room leaves, so the goodbye is in the overlay's own queue.
            slow.sendTakes = budget / 3
            joiner.broadcast(appPayload("last move"))
            val began = testScheduler.currentTime
            joiner.leave()
            val took = testScheduler.currentTime - began

            // A link that only dropped would hold the seat for the whole reconnect window, far longer than this.
            val heard = withTimeoutOrNull(relayHeartbeat.interval) { left.await() }
            left.cancel()
            host.leave()
            assertAll(
                { assertEquals(LeaveReason.Normal, heard?.reason, "the host never heard the room leave") },
                { assertTrue(took >= (slow.sendTakes * 2).inWholeMilliseconds, "the leave took $took ms, too short for both frames") },
                { assertTrue(took < budget.inWholeMilliseconds, "the leave took $took ms, its whole budget is $budget") },
            )
        }

    private fun TestScope.rooms(i: Int, link: Loom): SeamRoomFactory {
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        return SeamRoomFactory(
            GossipLoom(link, backgroundScope, Random(i.toLong()), clock),
            backgroundScope,
            clock,
            fakeKeyStore(i),
            actAs = { ActAs.Device },
            deviceId = { "device-$i" },
            relayHeartbeat,
        )
    }

    private class GossipLoom(
        private val link: Loom,
        private val scope: CoroutineScope,
        private val random: Random,
        private val clock: () -> Instant,
    ) : Loom by link {
        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val overlay = GossipSeam(link.weave(rendezvous), random, clock, jitter = Duration.ZERO..Duration.ZERO)
            overlay.start(scope)
            // An overlay floods to nobody until it has seen its first neighbour, and a room says Hello at once.
            if (rendezvous is Rendezvous.Existing) overlay.activePeers.first { it.isNotEmpty() }
            return overlay
        }
    }

    /** Seams that are moving, but take [sendTakes] over each frame. */
    private class SlowLoom(private val delegate: Loom) : Loom by delegate {
        var sendTakes: Duration = Duration.ZERO

        override suspend fun weave(rendezvous: Rendezvous): Seam = SlowSeam(delegate.weave(rendezvous))

        private inner class SlowSeam(private val seam: Seam) : Seam by seam {
            override suspend fun broadcast(payload: ByteArray) {
                delay(sendTakes)
                seam.broadcast(payload)
            }

            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                delay(sendTakes)
                seam.sendTo(peer, payload)
            }
        }
    }
}
