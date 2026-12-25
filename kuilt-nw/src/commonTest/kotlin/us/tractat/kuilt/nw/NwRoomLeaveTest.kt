@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A room tells its host that it is leaving and then closes the seam. The seam's sends are queued (#4368), so the
 * room has to flush in between, or the close loses the goodbye and the host sees a link that dropped.
 */
class NwRoomLeaveTest {

    @Test
    fun aRoomThatLeavesIsSeenToLeaveRatherThanToDrop() = leaves { _, nw -> nw }

    /** The seam a phone really holds: this fabric as one ply of several. The composite has to pass the flush on. */
    @OptIn(ExperimentalCoroutinesApi::class) // testScheduler
    @Test
    fun aRoomOverACompositeIsSeenToLeaveToo() = leaves { scope, nw ->
        CompositeLoom(listOf(PlyId("nw") to nw), StandardTestDispatcher(scope.testScheduler))
    }

    private fun leaves(over: (TestScope, Loom) -> Loom) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val hosting = async {
                rooms(radio, 0, over).host(
                    Pattern("table"),
                    admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
                )
            }
            val joining = async { rooms(radio, 1, over).join(InMemoryTag(sessionName = "table", peerKey = "dev-1")) }
            val host = hosting.await()
            val joiner = joining.await()
            host.roster.first { it.size == 1 }
            val left = async { host.events.filterIsInstance<MembershipEvent.Left>().first() }
            testScheduler.runCurrent()

            joiner.leave()

            // On the virtual clock. A host that is not told holds the seat, and says nothing for longer than this.
            val heard = withTimeoutOrNull(5.seconds) { left.await() }
            left.cancel()
            host.leave() // before the assertion: runTest runs on until every timer has stopped, the host's heartbeats too
            assertEquals(LeaveReason.Normal, heard?.reason, "the host never heard the room leave")
        }

    @OptIn(ExperimentalCoroutinesApi::class) // testScheduler.currentTime
    private fun TestScope.rooms(radio: FakeNwRadio, i: Int, over: (TestScope, Loom) -> Loom): SeamRoomFactory {
        // A send that takes a while, as a real one does, so that a close straight after it has something to lose.
        val api = FakeNwApi(radio, deviceId = "dev-$i", serviceName = "dev-$i").apply { beforeSend = { _, _ -> delay(10.milliseconds) } }
        return SeamRoomFactory(
            over(this, NwLoom(api, serviceType = "_kuilt._tcp", random = Random(i.toLong()))),
            backgroundScope,
            { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            fakeKeyStore(i),
            actAs = { ActAs.Device },
            deviceId = { "device-$i" },
        )
    }
}
