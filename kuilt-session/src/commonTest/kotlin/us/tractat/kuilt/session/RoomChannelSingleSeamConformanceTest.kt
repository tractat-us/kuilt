@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SingleSeamConformanceSuite
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** A host's channel, to a joiner's. */
class RoomHostChannelSingleSeamConformanceTest : RoomChannelSingleSeamConformance() {
    override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope): Pair<Seam, Seam> = channels(host = near, joiner = far, scope)
}

/** A joiner's channel, to its host's. */
class RoomJoinerChannelSingleSeamConformanceTest : RoomChannelSingleSeamConformance() {
    override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope): Pair<Seam, Seam> =
        channels(host = far, joiner = near, scope).let { (host, joiner) -> joiner to host }
}

/** The view that [Room.channel] gives. A room on each end adopts the seam underneath, and lets the other end in. */
abstract class RoomChannelSingleSeamConformance : SingleSeamConformanceSuite() {
    override val framingBytes = RoomChannel.HEADER_BYTES + RELAY_ENVELOPE_BUDGET

    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = error("a room needs one at the other end; see wrapBoth")

    protected suspend fun channels(host: Seam, joiner: Seam, scope: TestScope): Pair<Seam, Seam> {
        val admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
        val hosting = device(1, scope).adopt(host, AdoptRole.Host(admission))
        val joining = device(2, scope).adopt(joiner, AdoptRole.Joiner)
        hosting.roster.first { it.isNotEmpty() }
        joining.roster.first { it.isNotEmpty() }
        return hosting.channel("data") to joining.channel("data")
    }

    private fun device(number: Int, scope: TestScope) = SeamRoomFactory(
        loom = InMemoryLoom(), // Never asked to weave: each room adopts a seam.
        scope = scope.backgroundScope,
        clock = { Instant.fromEpochMilliseconds(scope.testScheduler.currentTime) },
        deviceKeyStore = fakeKeyStore(number),
        actAs = { ActAs.Device },
        deviceId = { "device-$number" },
        heartbeatConfig = HeartbeatConfig(interval = 100.milliseconds, timeout = 300.milliseconds, reconnectWindow = 500.milliseconds),
    )

    override fun closeDeclaration() = THE_ROOM_ENDS_IT
    override fun incomingEndDeclaration() = THE_ROOM_ENDS_IT

    /** `SeamRoom.maxPayloadBytes` says why. `RelayPayloadBudgetTest` has the size at which it refuses. */
    override fun oversizeDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "the limit leaves room for a relay's envelope, and a payload that goes direct has none, so one byte more is still carried",
    )

    private companion object {
        val THE_ROOM_ENDS_IT = ObligationDeclaration.NotApplicable.ContractDiffers("the room owns the seam, so closing a channel ends nothing")
    }
}
