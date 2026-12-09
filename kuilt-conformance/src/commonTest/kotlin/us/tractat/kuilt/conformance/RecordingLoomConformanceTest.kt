package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Seam

/**
 * [RecordingLoom] over the reference [InMemoryLoom] satisfies the shared [SeamConformanceSuite]: the
 * recording wrapper changes nothing a room relies on. Its declarations are
 * [InMemoryLoomConformanceTest]'s, for that file's reasons, since every obligation reaches the same
 * in-memory mesh through the wrapper.
 */
class RecordingLoomConformanceTest : SeamConformanceSuite() {

    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.NotApplicable.NotConstructible(
            "InMemoryLoom takes an id only through Rendezvous.selfId, and a Rendezvous refuses a blank " +
                "one at construction, so no blank announcement can reach this mesh",
        )

    private val loom = RecordingLoom(InMemoryLoom())
    override fun newLoomPair(): Pair<Loom, Loom> = loom to loom

    override fun flushFixture(): FlushFixture = FlushFixture.CannotHold(
        "the reference under the wrapper has no queue: InMemoryLoom puts a frame in the recipient's spool " +
            "before sendTo returns, so there is no accepted-but-not-left state to hold",
    )

    override fun capabilities() =
        SeamCapabilities.FULL.copy(
            securesTransport = false,
            reportsLiveCapability = false,
        )

    override fun capabilityGaps() = mapOf(
        "securesTransport" to CapabilityGaps.SECURES_TRANSPORT,
        "reportsLiveCapability" to CapabilityGaps.LIVE_CAPABILITY,
    )

    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.FilledByConstruction(
            "a shared roster: one InMemoryLoom under the wrapper, whose registry every seam observes, so " +
                "weaving the joiner fills both ends",
        )

    override suspend fun injectMembershipDrain(host: Seam, joiner: Seam): Boolean {
        joiner.close()
        return true
    }

    override fun membershipDrainDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    override fun midSessionDeathDeclaration(): ObligationDeclaration =
        ObligationDeclaration.NotApplicable.NotConstructible(
            "one shared InMemoryLoom under the wrapper plays both roles, so no 2-peer transport exists " +
                "under the pair to drop; a peer leaving is the membership drain this harness proves instead",
        )
}
