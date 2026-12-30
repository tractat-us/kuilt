package us.tractat.kuilt.conformance

import kotlinx.coroutines.currentCoroutineContext
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor

/**
 * The two-peer `peerMesh` satisfies the [SeamConformanceSuite].
 *
 * A peer-mesh over a single [connectionPair] is the degenerate `peers.size == 2` mesh. Beyond the
 * usual conformance obligations, this harness can **inject a mid-session transport death** — it
 * holds both ends of the underlying link, so [injectMidSessionDeath] drops the transport out from
 * under the live session, exercising [SeamConformanceSuite.incomingCompletesOnInjectedMidSessionDeath]
 * (the remote-disconnect half of the `incoming`-completes-on-Torn contract, which `peerMesh`'s
 * drain-latch honours).
 */
class PeerMeshConformanceTest : PeerMeshConformance(under = { it })

/** The same mesh on a transport that cannot tell what a close would throw away. So the far end's reports answer a flush. */
class PeerMeshFlushByReportConformanceTest : PeerMeshConformance(under = { CannotTell(it) }) {
    private class CannotTell(link: Connection) : Connection by link {
        override val traits: LinkTraits = link.traits.copy(flush = Flush.No("this rig's transport cannot tell"))
    }
}

/** @param under what the mesh gets for each end of the link. */
abstract class PeerMeshConformance(private val under: (Connection) -> Connection) : SeamConformanceSuite() {
    /** Every link of a mesh is paced, and a paced link names its limit. */
    override fun payloadBudgetGap(): String? = null


    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)


    // The two ends of the in-memory link under the current pair, captured so injectMidSessionDeath
    // can drop the transport. Tests run one pair at a time, sequentially.
    private var hostConn: HoldableConnection? = null
    private var joinerConn: HoldableConnection? = null

    override fun newLoomPair(): Pair<Loom, Loom> {
        val (h, j) = connectionPair().let { (h, j) -> HoldableConnection(under(h)) to HoldableConnection(under(j)) }
        hostConn = h
        joinerConn = j
        return PeerMeshLoom(PeerId("host"), h) to PeerMeshLoom(PeerId("joiner"), j)
    }

    override fun flushFixture(): FlushFixture = FlushFixture.Holdable(checkNotNull(hostConn), checkNotNull(joinerConn))

    /** #2591: the joiner starts at `{ selfId }` and grows only through the join path. */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "peerMesh's per-link handshake: the joiner mesh opens holding only its own id and learns the " +
            "host's PeerId from the link handshake it ran itself.",
        )

    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        // Drop BOTH ends so each side observes its peer's disconnect (a remote death, not a local
        // close()). Closing a peer's end completes the other's read loop → its last link drops →
        // peerMesh drains to empty → latches Torn + closes the inbound spool. Symmetric: both ends die.
        joinerConn?.close()
        hostConn?.close()
        return true
    }

    /** Proven: this harness overrides [injectMidSessionDeath] to drop the transport, so no gap. */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** Weaves a [peerMesh] over one [Connection] — a 2-peer peer-mesh (self + the remote it dials). */
    private class PeerMeshLoom(private val self: PeerId, private val conn: Connection) : Loom {
        /** A mesh link has every feature of kuilt's own, whatever it runs [under]. */
        override fun capability(): TransportCapability = testCapability(features = LinkFeatures.of { FeatureSupport.Shared })

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            peerMesh(
                selfId = rendezvous.selfId ?: self,
                connections = listOf(conn),
                dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) {
                    "weave/handshake: no dispatcher (ContinuationInterceptor) in coroutine context"
                },
            )
    }
}
