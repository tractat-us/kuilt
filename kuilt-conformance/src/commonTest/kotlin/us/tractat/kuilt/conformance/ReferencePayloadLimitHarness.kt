@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.conformance

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.AdoptRole
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.time.Instant

/** The reference's frame limit: room for the admission exchange, and clear of the sizes [LimitedRoute] warns of. */
internal const val REFERENCE_FRAME_LIMIT: Int = 4096

/**
 * The reference payload-limit rig (#4630): [us.tractat.kuilt.session.Room]s over a [FrameLimitedSeam],
 * on the test's clock. The direct route is a host and a joiner on one [InMemoryLoom]. The relayed one is
 * two spokes of an [InMemoryRoomFabric], whose clients each reach only the server.
 *
 * The parameters exist for `PayloadLimitControlTest`, which plants one fault in each.
 */
internal class ReferencePayloadLimitRig(
    private val scope: TestScope,
    /** What the fabric publishes. It enforces [REFERENCE_FRAME_LIMIT] whatever this says. */
    private val published: Int = REFERENCE_FRAME_LIMIT,
    /** Stands between the row and the sending room. */
    private val sendingAs: (Room) -> Room = { it },
) {
    private val clock: () -> Instant = { Instant.fromEpochMilliseconds(scope.testScheduler.currentTime) }

    val harness: PayloadLimitHarness = PayloadLimitHarness(::direct, RelayedRoute.Supported(::relayed))

    suspend fun direct(): LimitedRoute {
        val loom = InMemoryLoom()
        val hostSeam = limited(loom.host(Pattern(SESSION)))
        val host = adopt(loom, device = 0, hostSeam, hosting())
        val joiner = adopt(loom, device = 1, limited(loom.join(InMemoryTag(SESSION))), AdoptRole.Joiner)
        return route(host, joiner, hostSeam)
    }

    suspend fun relayed(): LimitedRoute {
        val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test's context" }
        val fabric = InMemoryRoomFabric(scope.backgroundScope, dispatcher, random = Random(0))
        val host = adopt(fabric.serverLoom, device = 0, limited(fabric.serverLoom.host(Pattern(SESSION))), hosting())
        val spokes = (1..2).map { index ->
            val loom = fabric.clientLoom(PeerId("spoke-$index"), Random(index))
            val seam = limited(loom.join(InMemoryTag(SESSION)))
            val room = adopt(loom, index, seam, AdoptRole.Joiner)
            // One at a time, so the host admits them in this order on every run.
            host.roster.first { it.size == index }
            room to seam
        }
        val (sender, senderSeam) = spokes.first()
        return route(sender, receiver = spokes.last().first, senderSeam)
    }

    private fun route(sender: Room, receiver: Room, senderSeam: Seam) =
        LimitedRoute(sendingAs(sender), receiver, REFERENCE_FRAME_LIMIT, senderReaches = { senderSeam.peers.value })

    private fun limited(seam: Seam): Seam = FrameLimitedSeam(seam, published)

    private fun hosting() = AdoptRole.Host(HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

    private suspend fun adopt(loom: Loom, device: Int, seam: Seam, role: AdoptRole): Room =
        SeamRoomFactory(loom, scope.backgroundScope, clock, fakeKeyStore(device), actAs = { ActAs.Device }, deviceId = { "device-$device" })
            .adopt(seam, role)

    private companion object {
        const val SESSION = "payload-limit"
    }
}

/** A seam that publishes [published] and refuses a frame of more than [REFERENCE_FRAME_LIMIT] bytes, as a length-prefixed link does. */
private class FrameLimitedSeam(private val inner: Seam, private val published: Int) : Seam by inner {
    override val maxPayloadBytes: Int get() = published

    override suspend fun broadcast(payload: ByteArray) {
        refuseOversize(payload)
        inner.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        refuseOversize(payload)
        inner.sendTo(peer, payload)
    }

    /** Not `PayloadTooLarge`: this is the link's own error, which a room must never let a sender meet. */
    private fun refuseOversize(frame: ByteArray) {
        if (frame.size > REFERENCE_FRAME_LIMIT) error("the link refused a frame of ${frame.size} B, over its $REFERENCE_FRAME_LIMIT B")
    }
}
