package us.tractat.kuilt.conformance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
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

    /** Every member hears everything, and only once the stopped one is gone: what a mesh did before it had a queue for each peer (#4572). */
    @Test
    fun aMeshWithNoQueueWorthTheNameIsRefused(): TestResult = refused(
        "the others waited for the member",
        object : MeshConformanceSuite() {
            override suspend fun newMeshOfSize(n: Int): List<Seam> = meshOfOneFrameQueues(n)
            override fun stalledMember(): StalledMember = StalledMember.IsLetGo(StallRig(PATIENCE))
            override fun deadLink(): DeadLink = DeadLink.NeverTwoLinks("not what this rig is about")
        },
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

    /** Each mesh holds one frame for a peer, the one that its link is taking. */
    private suspend fun meshOfOneFrameQueues(n: Int): List<Seam> = coroutineScope {
        val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) { "no dispatcher in context" }
        val ends = List(n) { mutableListOf<Connection>() }
        for (i in 0 until n) for (j in i + 1 until n) {
            val (mine, theirs) = connectionPair()
            ends[i] += mine
            ends[j] += theirs
        }
        ends.mapIndexed { i, links -> async { hubMesh(PeerId("peer-$i"), links, dispatcher, limits = MeshLimits(maxQueuedBytes = 1)) } }.awaitAll()
    }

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
     * Keeps up to [QUEUE] frames for each peer that does not take them. After that it gives the peer [BOUND] to take one, and lets it go when it
     * has not. Good enough for a control and no more: only the next broadcast sends what waits.
     */
    private class LettingGoSeam(
        private val base: Seam,
        private val delists: Boolean = true,
        private val goesOnSending: Boolean = true,
        private val delistsAtOnce: Boolean = false,
        private val saysSo: Boolean = true,
    ) : Seam by base {
        private val listed = MutableStateFlow(Roster(base.selfId, base.peers.value))
        private val gone = mutableSetOf<PeerId>()
        private val waiting = mutableMapOf<PeerId, ArrayDeque<ByteArray>>()
        override val peers: StateFlow<Roster> = listed

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (withTimeoutOrNull(BOUND) { base.sendTo(peer, payload) } != null) return
            listed.update { Roster(selfId, it.others - peer) }
            if (saysSo) throw PeerNotConnected(peer)
        }

        override suspend fun broadcast(payload: ByteArray) {
            if (gone.isNotEmpty() && !goesOnSending) return
            for (peer in base.peers.value - base.selfId - gone) {
                val stopped = !tookAll(peer, waiting.getOrPut(peer) { ArrayDeque() }.also { it += payload })
                if (stopped || delistsAtOnce) {
                    if (stopped) gone += peer
                    if (delists) listed.update { Roster(selfId, it.others - peer) }
                }
            }
        }

        /** Whether [peer] has taken what it had to, to stay. */
        private suspend fun tookAll(peer: PeerId, frames: ArrayDeque<ByteArray>): Boolean {
            while (frames.isNotEmpty()) {
                val isFull = frames.size > QUEUE
                withTimeoutOrNull(if (isFull) BOUND else MOMENT) { base.sendTo(peer, frames.first()) } ?: return !isFull
                frames.removeFirst()
            }
            return true
        }
    }

    private companion object {
        val BOUND = 10.seconds
        val MOMENT = 1.milliseconds
        const val QUEUE = 256
        val PATIENCE = 60.seconds
    }
}
