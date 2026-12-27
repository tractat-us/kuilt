@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.conformance.SingleRoomHostConformanceSuite
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import kotlin.time.Instant

/** [LoomRoomHost] over an [InMemoryLoom] satisfies [SingleRoomHostConformanceSuite]. */
class LoomRoomHostConformanceTest : SingleRoomHostConformanceSuite() {
    override fun newHarness(scope: CoroutineScope): HostHarness {
        val loom = InMemoryLoom()
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }
        val admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
        val clients = SeamRoomFactory(loom, scope, clock, fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "client" })
        return HostHarness(
            host = LoomRoomHost(loom, Pattern("room-host"), fakeKeyStore(0), actAs = { ActAs.Device }, admission, clock),
            connect = { clients.adopt(loom.join(InMemoryTag("room-host")), AdoptRole.Joiner) },
        )
    }
}
