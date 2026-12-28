package us.tractat.kuilt.conformance

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_DRAIN_BOUND
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The **positive control** for [MeshConformanceSuite.aLinkThatOneEndKnowsIsDead]: it goes red on a fabric that keeps
 * the peer out, on one that lets it back and then breaks a promise, and on a harness that staged nothing.
 *
 * The fabric that meets the rule is a mesh that keeps its [LinkMemory]. The one that breaks it makes a new one for each
 * seam.
 */
class DeadLinkRigTest {

    @Test
    fun aMeshThatRemembersPasses(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(rig())).runALinkThatOneEndKnowsIsDead()
    }

    /**
     * A loom whose memory lives in the seam. The peer that starts a new seam starts at nothing, as #4543 was. Its count
     * ties with the dead link's, and the draw decides.
     */
    @Test
    fun aMemoryThatEndsWithTheSeamIsRefused(): TestResult =
        refused("never both back", DeadLink.LetsThePeerBack(forgetful(MeshReturn.ON_A_NEW_SEAM)))

    /** What such a loom has to declare: the draw decides, and nothing else does. */
    @Test
    fun aMemoryThatEndsWithTheSeamKeepsThePeerOutWhenTheDrawIsAgainstIt(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.KeepsThePeerOut(forgetful(MeshReturn.ON_A_NEW_SEAM), "it forgets")).runALinkThatOneEndKnowsIsDead()
    }

    /** The day a fabric starts to meet the rule, its old declaration has to go. */
    @Test
    fun aFabricThatMeetsTheRuleUnderKeepsThePeerOutIsRefused(): TestResult =
        refused("not what the harness declares", DeadLink.KeepsThePeerOut(rig(), "a reason"))

    /** A fabric that keeps the peer out whatever the draw has another fault than the one it declares. */
    @Test
    fun aFabricThatNeverLetsThePeerBackIsRefused(): TestResult =
        refused("not what the harness declares", DeadLink.KeepsThePeerOut(forgetful(MeshReturn.ON_A_NEW_SEAM) { Favours.THE_OLDER_LINK }, "a reason"))

    @Test
    fun aFabricThatRepeatsAFrameIsRefused(): TestResult = refused(
        "the end that was asleep heard",
        DeadLink.LetsThePeerBack(rig { SaysItTwice(it) }),
    )

    @Test
    fun aHarnessWhoseEndsBothFindOutIsRefused(): TestResult =
        refused("rig: the end that is asleep found out too", DeadLink.LetsThePeerBack(spoiled { AsleepFindsOut(it) }))

    @Test
    fun aHarnessWhoseLinkNeverDiesIsRefused(): TestResult =
        refused("rig: the end that is awake never lost the other", DeadLink.LetsThePeerBack(spoiled { NeverDies(it) }))

    @Test
    fun aDeclarationNeedsAReason() {
        assertFailsWith<IllegalArgumentException> { DeadLink.KeepsThePeerOut(rig(), " ") }
        assertFailsWith<IllegalArgumentException> { DeadLink.NeverTwoLinks("") }
        assertFailsWith<IllegalArgumentException> { DeadLink.CannotStage("") }
    }

    private fun refused(expected: String, vararg declared: DeadLink): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        declared.forEach {
            val failure = assertFailsWith<AssertionError> { harness(it).runALinkThatOneEndKnowsIsDead() }
            assertTrue(expected in failure.message.orEmpty(), "red on its own fault: ${failure.message}")
        }
    }

    private fun rig(over: suspend (Seam) -> Seam = { it }) = DeadLinkRig(MeshReturn.entries.toSet(), STEP, PATIENCE) { favours, returns ->
        meshDeadLinkPair(favours, returns, DEFAULT_MESH_DRAIN_BOUND, over) { connectionPair() }
    }

    /** Each seam of the end that dials starts with a memory of its own. */
    private fun forgetful(returns: MeshReturn, favours: (Favours) -> Favours = { it }) =
        DeadLinkRig(setOf(returns), STEP, PATIENCE) { asked, comesBack ->
            meshDeadLinkPair(favours(asked), comesBack, DEFAULT_MESH_DRAIN_BOUND, { it }, { connectionPair() }) { LinkMemory(it) }
        }

    private fun spoiled(how: (DeadLinkPair) -> DeadLinkPair): DeadLinkRig {
        val honest = rig()
        return DeadLinkRig(honest.returns, STEP, PATIENCE) { favours, returns -> how(honest.pair(favours, returns)) }
    }

    private fun harness(declared: DeadLink): MeshConformanceSuite = object : MeshConformanceSuite() {
        override suspend fun newMeshOfSize(n: Int): List<Seam> = error("not what this rig is about")
        override fun stalledMember(): StalledMember = StalledMember.CannotStage("not what this rig is about")
        override fun deadLink(): DeadLink = declared
    }

    private class SaysItTwice(private val base: Seam) : Seam by base {
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) = repeat(2) { base.sendTo(peer, payload) }
    }

    private class NeverDies(private val base: DeadLinkPair) : DeadLinkPair by base {
        override suspend fun die() = Unit
    }

    private class AsleepFindsOut(private val base: DeadLinkPair) : DeadLinkPair by base {
        private val roster = MutableStateFlow(base.asleep.peers.value)
        override val asleep: Seam = object : Seam by base.asleep {
            override val peers: StateFlow<Set<PeerId>> = roster
        }

        override suspend fun die() {
            base.die()
            roster.value = setOf(base.asleep.selfId)
        }
    }

    private companion object {
        val STEP = DEFAULT_MESH_DRAIN_BOUND * 2
        val PATIENCE = 60.seconds
    }
}
