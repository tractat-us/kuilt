package us.tractat.kuilt.conformance

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_DRAIN_BOUND
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The **positive control** for [MeshConformanceSuite.aLinkThatOneEndKnowsIsDead]: it goes red on a fabric that keeps
 * the peer out, on one that lets it back and then breaks a promise, and on a harness that staged nothing.
 *
 * The fabric that meets the rule is a mesh. The one that breaks it is a mesh whose dialling end does not say that it has lost the other.
 */
class DeadLinkRigTest {

    @Test
    fun aMeshPasses(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(rig())).runALinkThatOneEndKnowsIsDead()
    }

    /**
     * The new link ties with the dead one, as in #4543, and the draw decides.
     */
    @Test
    fun aLossThatIsNotSaidIsRefused(): TestResult =
        refused("never both back", DeadLink.LetsThePeerBack(quiet(MeshReturn.ON_A_NEW_SEAM)))

    /** What such a fabric has to declare: the draw decides, and nothing else does. */
    @Test
    fun aLossThatIsNotSaidKeepsThePeerOutWhenTheDrawIsAgainstIt(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.KeepsThePeerOut(quiet(MeshReturn.ON_A_NEW_SEAM), "it does not say so")).runALinkThatOneEndKnowsIsDead()
    }

    /** The day a fabric starts to meet the rule, its old declaration has to go. */
    @Test
    fun aFabricThatMeetsTheRuleUnderKeepsThePeerOutIsRefused(): TestResult =
        refused("not what the harness declares", DeadLink.KeepsThePeerOut(rig(), "a reason"))

    /** A fabric that keeps the peer out whatever the draw has another fault than the one it declares. */
    @Test
    fun aFabricThatNeverLetsThePeerBackIsRefused(): TestResult =
        refused("not what the harness declares", DeadLink.KeepsThePeerOut(quiet(MeshReturn.ON_A_NEW_SEAM) { Favours.THE_OLDER_LINK }, "a reason"))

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

    // ── neither end knows ──

    @Test
    fun aMeshThatIsToldOfTheDoubtMovesToTheNewLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(rig())).runALinkThatNeitherEndKnowsIsDead()
    }

    @Test
    fun aRedialThatDoesNotSayThatItDoubtsTheOldLinkIsCaught(): TestResult =
        refusedInDoubt("the draw favours THE_OLDER_LINK", silent(RedialInDoubt.Wins))

    @Test
    fun aFabricThatLeavesItToTheDrawMaySayWhy(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val declared = silent(RedialInDoubt.LeftToTheDraw("it does not say"))
        harness(DeadLink.LetsThePeerBack(declared)).runALinkThatNeitherEndKnowsIsDead()
    }

    @Test
    fun aFabricThatDoesBetterThanItsHarnessSaysIsToldSo(): TestResult =
        refusedInDoubt("not what the harness declares", spoiled(RedialInDoubt.LeftToTheDraw("a reason")) { it })

    /** The draw decides there, and nothing else may be wrong. */
    @Test
    fun aFabricThatLeavesItToTheDrawAndMissesThePeerIsCaught(): TestResult =
        refusedInDoubt("an end missed the other", spoiled(RedialInDoubt.LeftToTheDraw("a reason")) { LetsGoFirst(it) })

    // ── the old link is healthy ──

    @Test
    fun aMeshThatIsToldToDoubtAHealthyLinkLosesNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(rig())).runAHealthyLinkThatIsDialledAgain()
    }

    @Test
    fun aFabricThatRepeatsAFrameOfAHealthyLinkIsRefused(): TestResult =
        refused("heard", DeadLink.LetsThePeerBack(rig { SaysItTwice(it) })) { runAHealthyLinkThatIsDialledAgain() }

    @Test
    fun aFabricThatMissesThePeerWhileItRedialsIsRefused(): TestResult =
        refused("an end missed the other", DeadLink.LetsThePeerBack(spoiled { LetsGoFirst(it) })) { runAHealthyLinkThatIsDialledAgain() }

    // ── two first links ──

    @Test
    fun aMeshLosesNothingWhileItsFirstLinksCross(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(rig())).runTwoFirstLinksThatCross()
    }

    @Test
    fun aFabricThatRepeatsAFrameWhileItsFirstLinksCrossIsRefused(): TestResult =
        refused("heard", DeadLink.LetsThePeerBack(rig { SaysItTwice(it) })) { runTwoFirstLinksThatCross() }

    /** The far end wrote 0 and 1 on the link that lost, and that link opened here after the winner had brought 2. */
    @Test
    fun aMeshThatGivesTheWinnersFramesFirstIsRefused(): TestResult =
        refused("not the frames that were sent, in that order", DeadLink.LetsThePeerBack(spoiled { HearsInOrder(it, atAsleep = listOf(2, 0, 1)) })) {
            runTwoFirstLinksThatCross()
        }

    // ── the loser opens last ──

    @Test
    fun aMeshKeepsTheOrderWhenTheLoserOpensLast(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(rig())).runAFirstLinkThatLosesAndOpensLast()
    }

    @Test
    fun aFabricWhoseLateLoserComesLateIsRefused(): TestResult =
        refused("not in the order they were sent", DeadLink.LetsThePeerBack(spoiled { HearsInOrder(it, atAsleep = listOf(2, 0, 1)) })) {
            runAFirstLinkThatLosesAndOpensLast()
        }

    @Test
    fun aFabricThatRepeatsAFrameOfALateLoserIsRefused(): TestResult =
        refused("not the frames that were sent", DeadLink.LetsThePeerBack(rig { SaysItTwice(it) })) { runAFirstLinkThatLosesAndOpensLast() }

    /** Frames that come late have to come all the same. */
    @Test
    fun aFabricWhoseLateLoserMayComeLateHasToBringEveryFrame(): TestResult =
        refused("not the frames that were sent", DeadLink.LetsThePeerBack(late(rig { SaysItTwice(it) }))) { runAFirstLinkThatLosesAndOpensLast() }

    @Test
    fun aMeshThatKeepsTheOrderHasToSaySo(): TestResult =
        refused("every frame came in order", DeadLink.LetsThePeerBack(late(rig()))) { runAFirstLinkThatLosesAndOpensLast() }

    @Test
    fun aMeshMaySayThatItsLateLoserComesLate(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        harness(DeadLink.LetsThePeerBack(late(spoiled { HearsInOrder(it, atAsleep = listOf(2, 0, 1)) }))).runAFirstLinkThatLosesAndOpensLast()
    }

    /** A rig in which the link that opens last wins each time has shown nothing. */
    @Test
    fun aRigThatNeverSeesTheLoserIsRefused(): TestResult =
        refused("nothing was seen", DeadLink.LetsThePeerBack(spoiled { SawNothing(it) })) { runAFirstLinkThatLosesAndOpensLast() }

    /** Chance decides that on real threads, and a mesh is not to blame. */
    @Test
    fun aRoundThatSawNothingIsDoneAgain(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        var blind = 4
        val rig = spoiled { if (blind-- > 0) SawNothing(it) else it }
        harness(DeadLink.LetsThePeerBack(rig)).runAFirstLinkThatLosesAndOpensLast()
        assertTrue(blind < 0, "nothing was done again")
    }

    /** The first run of each pair is too slow, and out of order. A mesh is not to blame for that. */
    @Test
    fun aRunThatWasTooSlowIsDoneAgain(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        var slow = 4
        val rig = spoiled { if (slow-- > 0) TooSlow(HearsInOrder(it, atAsleep = listOf(2, 0, 1))) else it }
        harness(DeadLink.LetsThePeerBack(rig)).runAFirstLinkThatLosesAndOpensLast()
        assertTrue(slow < 0, "nothing was done again")
    }

    @Test
    fun aRigThatIsAlwaysTooSlowIsRefused(): TestResult =
        refused("too slow in", DeadLink.LetsThePeerBack(spoiled { TooSlow(it) })) { runAFirstLinkThatLosesAndOpensLast() }

    @Test
    fun aLateLoserNeedsAReason(): Unit = assertAll(
        { assertFailsWith<IllegalArgumentException> { LateLoser.ComesLate(" ") } },
        { assertFailsWith<IllegalArgumentException> { LateLoser.CannotStage(" ") } },
    )

    @Test
    fun aFabricWhoseRedialPutsFramesOutOfOrderIsRefused(): TestResult = refused(
        "one end dials: asleep heard",
        DeadLink.LetsThePeerBack(spoiled { HearsInOrder(it, atAsleep = listOf(2, 0, 1)) }),
    ) { runAHealthyLinkThatIsDialledAgain() }

    @Test
    fun aFabricWhoseTwoRedialsPutFramesOutOfOrderIsRefused(): TestResult = refused(
        "both ends dial: asleep heard",
        DeadLink.LetsThePeerBack(spoiled { HearsInOrder(it, atAsleep = listOf(2, 0, 1)) }),
    ) { runAHealthyLinkThatIsDialledAgain() }

    @Test
    fun aPairThatHasMetBeforeIsNoPairOfStrangers(): TestResult =
        refused("rig: they have met", DeadLink.LetsThePeerBack(met())) { runTwoFirstLinksThatCross() }

    @Test
    fun aHarnessThatLetsAnEndFindOutIsCaught(): TestResult = refusedInDoubt("rig: an end found out", spoiled { Tells(it) })

    @Test
    fun aDrawThatDecidesNeedsAReason() {
        assertFailsWith<IllegalArgumentException> { RedialInDoubt.LeftToTheDraw(" ") }
    }

    private fun refusedInDoubt(expected: String, rig: DeadLinkRig): TestResult =
        refused(expected, DeadLink.LetsThePeerBack(rig)) { runALinkThatNeitherEndKnowsIsDead() }

    private fun refused(expected: String, vararg declared: DeadLink): TestResult = refused(expected, *declared) { runALinkThatOneEndKnowsIsDead() }

    private fun refused(expected: String, vararg declared: DeadLink, run: suspend MeshConformanceSuite.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        declared.forEach {
            val failure = assertFailsWith<AssertionError> { harness(it).run() }
            assertTrue(expected in failure.message.orEmpty(), "red on its own fault: ${failure.message}")
        }
    }

    private fun rig(over: suspend (Seam) -> Seam = { it }) = DeadLinkRig(
        MeshReturn.entries.toSet(), STEP, PATIENCE, RedialInDoubt.Wins, KEEPS,
        strangers = { favours -> meshStrangers(favours, DEFAULT_MESH_DRAIN_BOUND, over) { connectionPair() } },
    ) { favours, returns ->
        meshDeadLinkPair(favours, returns, DEFAULT_MESH_DRAIN_BOUND, over) { connectionPair() }
    }

    /** The end that dials never says on a link that it has lost the other. */
    private fun quiet(returns: MeshReturn, favours: (Favours) -> Favours = { it }) =
        DeadLinkRig(setOf(returns), STEP, PATIENCE, RedialInDoubt.Wins, KEEPS, strangers = rig().strangers) { asked, comesBack ->
            meshDeadLinkPair(favours(asked), comesBack, DEFAULT_MESH_DRAIN_BOUND) { connectionPair().let { (near, far) -> SaysNoLoss(near) to far } }
        }

    /** The second frame of a link is its `Open`. The last byte of that says whether this end has a link to the other that it trusts. */
    private class SaysNoLoss(private val base: Connection) : Connection by base {
        private var frames = 0
        override suspend fun send(frame: ByteArray) =
            base.send(if (++frames == 2) frame.copyOf().also { it[it.lastIndex] = 0 } else frame)
    }

    /** The end that dials says nothing of its doubt. It dials on the seam it has, since a new one would not miss the other. */
    private fun silent(declared: RedialInDoubt) = DeadLinkRig(setOf(MeshReturn.ON_THE_SAME_SEAM), STEP, PATIENCE, declared, KEEPS, strangers = rig().strangers) { favours, returns ->
        KeepsItToItself(rig().pair(favours, returns))
    }

    private fun spoiled(inDoubt: RedialInDoubt = RedialInDoubt.Wins, how: (DeadLinkPair) -> DeadLinkPair): DeadLinkRig {
        val honest = rig()
        return DeadLinkRig(honest.returns, STEP, PATIENCE, inDoubt, KEEPS, strangers = { how(honest.strangers(it)) }) { favours, returns -> how(honest.pair(favours, returns)) }
    }

    /** [honest], and it says that the frames of a late loser come late. */
    private fun late(honest: DeadLinkRig) =
        DeadLinkRig(honest.returns, STEP, PATIENCE, honest.inDoubt, LateLoser.ComesLate("a reason"), strangers = honest.strangers, pair = honest.pair)

    private fun met(): DeadLinkRig {
        val honest = rig()
        val pair: suspend (Favours) -> DeadLinkPair = { honest.pair(it, MeshReturn.ON_THE_SAME_SEAM) }
        return DeadLinkRig(honest.returns, STEP, PATIENCE, RedialInDoubt.Wins, KEEPS, strangers = pair, pair = honest.pair)
    }

    private fun harness(declared: DeadLink): MeshConformanceSuite = object : MeshConformanceSuite() {
        override suspend fun newMeshOfSize(n: Int): List<Seam> = error("not what this rig is about")
        override fun stalledMember(): StalledMember = StalledMember.CannotStage("not what this rig is about")
        override fun deadLink(): DeadLink = declared
    }

    private class SaysItTwice(private val base: Seam) : Seam by base {
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) = repeat(2) { base.sendTo(peer, payload) }
    }

    /** Each end's app gets the first frames in another order than they came. */
    private class HearsInOrder(base: DeadLinkPair, atAsleep: List<Int>) : DeadLinkPair by base {
        override val asleep: Seam = Shuffled(base.asleep, atAsleep)

        private class Shuffled(base: Seam, order: List<Int>) : Seam by base {
            override val incoming: Flow<Swatch> = flow {
                val first = mutableListOf<Swatch>()
                base.incoming.collect { frame ->
                    if (first.size == order.size) return@collect emit(frame)
                    first += frame
                    if (first.size == order.size) order.forEach { emit(first[it]) }
                }
            }
        }
    }

    private class KeepsItToItself(private val base: DeadLinkPair) : DeadLinkPair by base {
        override suspend fun redialInDoubt() = base.dialAgain()
    }

    private class SawNothing(private val base: DeadLinkPair) : DeadLinkPair by base {
        override suspend fun crossWithALateLoser(reader: PeerId): LateLoserSeen = base.crossWithALateLoser(reader).let { LateLoserSeen.NO }
    }

    private class TooSlow(private val base: DeadLinkPair) : DeadLinkPair by base {
        override suspend fun crossWithALateLoser(reader: PeerId): LateLoserSeen = base.crossWithALateLoser(reader).let { LateLoserSeen.TOO_SLOW }
    }

    private class Tells(private val base: DeadLinkPair) : DeadLinkPair by base {
        override suspend fun dieUnnoticed() = base.die()
    }

    /** A redial that has the seams miss each other for a moment. */
    private class LetsGoFirst(private val base: DeadLinkPair) : DeadLinkPair by base {
        private val roster = MutableStateFlow(Roster(base.awake.selfId, base.awake.peers.value))
        override val awake: Seam = object : Seam by base.awake {
            override val peers: StateFlow<Roster> = roster
        }

        override suspend fun redialInDoubt() {
            roster.value = Roster(base.awake.selfId)
            yield()
            base.redialInDoubt()
            roster.value = Roster(base.awake.selfId, base.awake.peers.value)
        }
    }

    private class NeverDies(private val base: DeadLinkPair) : DeadLinkPair by base {
        override suspend fun die() = Unit
    }

    private class AsleepFindsOut(private val base: DeadLinkPair) : DeadLinkPair by base {
        private val roster = MutableStateFlow(Roster(base.asleep.selfId, base.asleep.peers.value))
        override val asleep: Seam = object : Seam by base.asleep {
            override val peers: StateFlow<Roster> = roster
        }

        override suspend fun die() {
            base.die()
            roster.value = Roster(base.asleep.selfId)
        }
    }

    private companion object {
        val STEP = DEFAULT_MESH_DRAIN_BOUND * 2
        val PATIENCE = 60.seconds
        val KEEPS = LateLoser.KeepsTheOrder
    }
}
