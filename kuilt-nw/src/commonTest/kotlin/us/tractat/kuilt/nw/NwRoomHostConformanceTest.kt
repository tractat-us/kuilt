@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.conformance.SingleRoomHostConformanceSuite
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.AdoptRole
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import kotlin.time.Instant

/**
 * [NwRoomHost] satisfies [SingleRoomHostConformanceSuite].
 *
 * Over an [InMemoryLoom] rather than Network.framework: the host delegates its room's lifecycle
 * whole to `LoomRoomHost`, so what this pins is that the delegation keeps every obligation.
 */
class NwRoomHostConformanceTest : SingleRoomHostConformanceSuite() {
    override fun newHarness(scope: CoroutineScope): HostHarness {
        val loom = InMemoryLoom()
        val admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
        val clients = SeamRoomFactory(
            loom = loom,
            scope = scope,
            clock = { Instant.fromEpochMilliseconds(0) },
            deviceKeyStore = fakeKeyStore(1),
            actAs = { ActAs.Device },
            deviceId = { "client" },
        )
        return HostHarness(
            host = NwRoomHost(loom, Pattern("room-host", roomKey = CODE), fakeKeyStore(0), actAs = { ActAs.Device }, admission),
            connect = { clients.adopt(loom.join(InMemoryTag("room-host")), AdoptRole.Joiner, roomKey = CODE) },
        )
    }

    private companion object {
        /** The session's code: the host refuses a [Pattern] without one, and the joiner asks for that room (#4086). */
        const val CODE = "room-host-code"
    }
}
