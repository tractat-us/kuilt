package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, which no test scheduler can drive
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.PacedRig
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import kotlin.test.AfterTest

/**
 * [SeamConformanceSuite] for an `NwLoom` over [SocketNwApi]: real TLS over real loopback sockets, with peers
 * found through an [InMemoryNetwork]. Both sides advertise, browse and dial. After every test, closing the
 * looms has to leave nothing behind.
 */
class SocketNwConformanceTest : SeamConformanceSuite() {
    private val looms = SocketLooms()

    @AfterTest
    fun nothingIsLeftBehind(): Unit = looms.close()

    override fun newLoomPair(): Pair<Loom, Loom> {
        val network = InMemoryNetwork()
        return looms.droppableLoom(network, seed = 0).weavingOnARealClock() to looms.droppableLoom(network, seed = 1).weavingOnARealClock()
    }

    override fun pacedRig(): PacedRig = PacedRig(SHORT_STALL_BOUND, Dispatchers.Default)

    override fun duplicatePeerIdDeclaration(): ObligationDeclaration = ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)
    override fun blankPeerIdDeclaration(): ObligationDeclaration = ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)

    override fun joinerRosterOrigin(): JoinerRosterOrigin = JoinerRosterOrigin.TheJoinPath(
        "NwSeam opens at { selfId } and grows only from a hello read off a real loopback socket.",
    )

    override fun payloadBudgetGap(): String? = null

    /** The transport cannot tell, so the far end's reports answer (#4908). */
    override fun flushFixture(): FlushFixture =
        FlushFixture.CannotHold("real TLS sockets leave no test-side hook between the mesh and the kernel. The burst runs here, over the real close")

    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        check(host.state.value is SeamState.Woven && joiner.state.value is SeamState.Woven) {
            "both must be woven before the connections go: host=${host.state.value} joiner=${joiner.state.value}"
        }
        return looms.dropEveryConnection() > 0
    }

    /** `NwConformanceTest` shows this on virtual time. Here it shows that the connections went and nothing tore. */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.NotApplicable.ContractDiffers(
        "NwSeam treats a lost peer as recoverable (#1513): losing the last one goes back to Weaving and keeps " +
            "incoming open, so that NwLoom can redial. Only close() or a weave timeout tears it.",
    )
}
