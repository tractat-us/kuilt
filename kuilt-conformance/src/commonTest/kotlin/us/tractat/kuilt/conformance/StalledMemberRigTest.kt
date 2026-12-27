package us.tractat.kuilt.conformance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The **positive control** for [MeshConformanceSuite.aMemberThatStopsReading]: proof that it goes red on
 * a fabric that breaks the rule, on one that breaks either half of it, and on a harness whose member
 * never stopped reading. [LettingGoSeam] is the fabric that meets the rule, so a red here is about the
 * fault and not about the rig.
 */
class StalledMemberRigTest {

    /** `InMemoryLoom`, which waits for each peer in turn and for ever, under the arm that says it meets the rule. */
    @Test
    fun aMeshThatWaitsForEverUnderIsLetGoIsRefused(): TestResult = refused(
        "another stopped hearing",
        harness({ it }) { StalledMember.IsLetGo(StallRig(PATIENCE)) },
    )

    /** Control for every row that wraps the sender. */
    @Test
    fun aFabricThatLetsTheMemberGoPasses(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val honest = harness({ LettingGoSeam(it) }) { StalledMember.IsLetGo(StallRig(PATIENCE)) }
        honest.runAMemberThatStopsReading()
        honest.runAMeshWhoseMembersAllReadLetsNobodyGo()
        honest.runASendToAMemberThatIsLetGoThrows()
    }

    /** The member is let go, and the `sendTo` that was waiting for it returns as if it had arrived (#4519). */
    @Test
    fun aFabricThatKeepsQuietAboutALostSendToIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val silent = harness({ LettingGoSeam(it, saysSo = false) }) { StalledMember.IsLetGo(StallRig(PATIENCE)) }
        assertRefused("a sendTo returned normally", silent::runASendToAMemberThatIsLetGoThrows)
    }

    /** With nobody stalled the property has proved nothing, and says so. */
    @Test
    fun aSendToTestWhoseMemberNeverStoppedReadingIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val reads = readsAnyway(backgroundScope)
        assertRefused("rig: no sendTo failed", harness({ LettingGoSeam(it) }) { StalledMember.IsLetGo(reads) }::runASendToAMemberThatIsLetGoThrows)
    }

    /** One half of the rule: nobody is held up, but the member is listed for ever. */
    @Test
    fun aFabricThatGoesOnListingTheMemberIsRefused(): TestResult = refused(
        "was never let go",
        harness({ LettingGoSeam(it, delists = false) }) { StalledMember.IsLetGo(StallRig(PATIENCE)) },
    )

    /** The other half: the member is let go, and the others lose what was sent. */
    @Test
    fun aFabricThatLetsGoAndGoesQuietIsRefused(): TestResult = refused(
        "another stopped hearing",
        harness({ LettingGoSeam(it, goesOnSending = false) }) { StalledMember.IsLetGo(StallRig(PATIENCE)) },
    )

    /** The day a fabric starts to meet the rule, its old declaration has to go. */
    @Test
    fun aFabricThatMeetsTheRuleUnderFallsShortIsRefused(): TestResult = refused(
        "is not what the harness declares",
        harness({ LettingGoSeam(it) }) { fallsShort() },
    )

    /** Both halves are checked, not only that something is wrong. */
    @Test
    fun aHarnessThatNamesTheWrongHalfIsRefused(): TestResult = refused(
        "is not what the harness declares",
        harness({ it }) { fallsShort(staysInPeers = false) },
        harness({ it }) { fallsShort(holdsUpTheOthers = false) },
    )

    /** A member that goes on reading proves nothing about one that stops, whichever arm is declared. */
    @Test
    fun aMemberThatNeverStoppedReadingIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val reads = readsAnyway(backgroundScope)
        assertRefused("rig: nothing shows", harness({ it }) { fallsShort(rig = reads) }.let { it::runAMemberThatStopsReading })
        assertRefused("was never let go", harness({ it }) { StalledMember.IsLetGo(reads) }.let { it::runAMemberThatStopsReading })
    }

    /** The suite's own control: a fabric that lets go of a member that reads. */
    @Test
    fun aFabricThatLetsAReadingMemberGoIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val hasty = harness({ LettingGoSeam(it, delistsAtOnce = true) }) { StalledMember.IsLetGo(StallRig(PATIENCE)) }
        assertRefused("a member that reads was let go", hasty::runAMeshWhoseMembersAllReadLetsNobodyGo)
    }

    @Test
    fun aDeclarationThatSaysNothingCannotBeMade() {
        assertFailsWith<IllegalArgumentException> { fallsShort(holdsUpTheOthers = false, staysInPeers = false) }
        assertFailsWith<IllegalArgumentException> { fallsShort(reason = " ") }
        assertFailsWith<IllegalArgumentException> { StalledMember.CannotStage("") }
    }

    private fun refused(expected: String, vararg harnesses: MeshConformanceSuite): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            harnesses.forEach { assertRefused(expected, it::runAMemberThatStopsReading) }
        }

    private suspend fun assertRefused(expected: String, body: suspend () -> Unit) {
        val failure = assertFailsWith<AssertionError> { body() }
        assertTrue(expected in failure.message.orEmpty(), "red on its own fault: ${failure.message}")
    }

    private fun fallsShort(
        holdsUpTheOthers: Boolean = true,
        staysInPeers: Boolean = true,
        reason: String = "a reason",
        rig: StallRig = StallRig(PATIENCE),
    ) = StalledMember.FallsShort(rig, holdsUpTheOthers, staysInPeers, reason)

    private fun readsAnyway(scope: CoroutineScope) =
        StallRig(PATIENCE, stop = { _, member -> scope.launch { member.incoming.collect { } } })

    private fun harness(sender: (Seam) -> Seam, declared: () -> StalledMember): MeshConformanceSuite =
        object : MeshConformanceSuite() {
            override suspend fun newMeshOfSize(n: Int): List<Seam> {
                val loom = InMemoryLoom()
                val host = loom.host(Pattern("mesh"))
                val joiners = (1 until n).map { i -> loom.join(InMemoryTag(sessionName = "mesh", peerKey = "peer-$i")) }
                return listOf(sender(host)) + joiners
            }

            override fun stalledMember(): StalledMember = declared()
            override fun deadLink(): DeadLink = DeadLink.NeverTwoLinks("not what this rig is about")
        }

    /**
     * Gives each peer [BOUND] to take a frame, and lets it go when it has not. Good enough for a control
     * and no more: each peer still waits for the one before it.
     */
    private class LettingGoSeam(
        private val base: Seam,
        private val delists: Boolean = true,
        private val goesOnSending: Boolean = true,
        private val delistsAtOnce: Boolean = false,
        private val saysSo: Boolean = true,
    ) : Seam by base {
        private val listed = MutableStateFlow(base.peers.value)
        private val gone = mutableSetOf<PeerId>()
        override val peers: StateFlow<Set<PeerId>> = listed

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (withTimeoutOrNull(BOUND) { base.sendTo(peer, payload) } != null) return
            listed.update { it - peer }
            if (saysSo) throw PeerNotConnected(peer)
        }

        override suspend fun broadcast(payload: ByteArray) {
            if (gone.isNotEmpty() && !goesOnSending) return
            for (peer in base.peers.value - base.selfId - gone) {
                val taken = withTimeoutOrNull(BOUND) { base.sendTo(peer, payload) }
                if (taken == null || delistsAtOnce) {
                    if (taken == null) gone += peer
                    if (delists) listed.update { it - peer }
                }
            }
        }
    }

    private companion object {
        val BOUND = 10.seconds
        val PATIENCE = 60.seconds
    }
}
