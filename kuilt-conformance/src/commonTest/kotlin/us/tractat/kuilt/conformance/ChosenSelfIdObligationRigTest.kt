package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The **positive control** for both arms of [SeamConformanceSuite.chosenSelfIdIsHonouredAtBothEnds]
 * (#4194): proof that each arm can go red, and that it goes red on the assertion it names.
 *
 * Every in-tree harness honours a chosen id except Multipeer's, and Multipeer's ignore it at both
 * ends. So on the real fabrics neither arm can fail: an early `return` before the forward arm's
 * checks, or a reverse arm with its `assertFalse` dropped, would leave the whole suite green. The
 * rows below are what reds instead.
 *
 *  - [aLoomThatIgnoresTheChosenIdsFailsTheForwardArm] — the forward arm against a loom that drops
 *    the chosen ids, with no gap declared.
 *  - [aGapOnALoomThatHonoursTheChosenIdsFailsTheReverseArm] — the reverse arm against the reference
 *    loom, which honours the ids, carrying a gap it has outgrown.
 *  - [aLoomThatHonoursTheChosenIdsPasses] and [aGapOnALoomThatIgnoresTheChosenIdsPasses] — the
 *    controls: the same two looms, each with the declaration that is true of it. Without them a rig
 *    that failed to weave at all would look like a successful demonstration.
 *
 * Driving the `internal` body ([SeamConformanceSuite.runChosenSelfIdIsHonoured]) rather than the
 * inherited `@Test` wrapper follows [JoinerRosterObligationRigTest]: it composes inside one
 * `runTest`, which is what wasmJs needs. The harnesses are **anonymous** objects because a named
 * concrete subclass would be collected by the JUnit4 (Android) runner as its own test class.
 */
class ChosenSelfIdObligationRigTest {

    // ── the forward arm: a loom that keeps its own ids must fail ──────────────

    @Test
    fun aLoomThatIgnoresTheChosenIdsFailsTheForwardArm(): TestResult = runTest {
        val failure = assertFailsWith<AssertionError>(
            "a loom that weaves both ends under its own ids, with no gap declared, must FAIL the " +
                "chosen-peer-id obligation",
        ) {
            harness(IdStrippingLoom(InMemoryLoom()), gap = null).runChosenSelfIdIsHonoured(this)
        }

        // The SHAPE of the red: both selfId arms, and nothing else. The far-end awaits are unbounded
        // and come after these, so a red that names them proves the forward arm ran to its checks
        // rather than wedging or failing in setup.
        assertAll(
            { assertRedNames("the host must present the id its rendezvous chose", failure) },
            { assertRedNames("the joiner must present the id its rendezvous chose", failure) },
            { assertArmCount(2, failure) },
        )
    }

    @Test
    fun aLoomThatHonoursTheChosenIdsPasses(): TestResult = runTest {
        // Control for both reds: the reference loom, no gap. It reaches the far-end checks — the
        // rosters and the attributed broadcasts — and passes them.
        harness(InMemoryLoom(), gap = null).runChosenSelfIdIsHonoured(this)
    }

    // ── the reverse arm: a gap the fabric has outgrown must fail ──────────────

    @Test
    fun aGapOnALoomThatHonoursTheChosenIdsFailsTheReverseArm(): TestResult = runTest {
        val failure = assertFailsWith<AssertionError>(
            "a harness whose ends already present their chosen ids must FAIL while it still declares " +
                "CapabilityGaps.CHOSEN_SELF_ID",
        ) {
            harness(InMemoryLoom(), gap = CapabilityGaps.CHOSEN_SELF_ID).runChosenSelfIdIsHonoured(this)
        }

        // The red must be the outgrown-gap arm, not the blank-URL arm beside it.
        assertAll(
            { assertRedNames("this harness has outgrown its gap", failure) },
            { assertArmCount(1, failure) },
        )
    }

    @Test
    fun aGapOnALoomThatIgnoresTheChosenIdsPasses(): TestResult = runTest {
        // Control for the reverse arm, and the shape Multipeer's harnesses declare: a loom that drops
        // the ids, carrying the gap. The reverse arm must not red a gap that is still true.
        harness(IdStrippingLoom(InMemoryLoom()), gap = CapabilityGaps.CHOSEN_SELF_ID)
            .runChosenSelfIdIsHonoured(this)
    }

    /** [assertRedOn]'s check, worded for a red that may name either end. */
    private fun assertRedNames(fragment: String, failure: Throwable) {
        assertTrue(
            fragment in failure.message.orEmpty(),
            "the red must name \"$fragment\"; got: ${failure.message}",
        )
    }

    // ── harnesses ────────────────────────────────────────────────────────────

    private fun harness(loom: Loom, gap: String?): SeamConformanceSuite = object : SeamConformanceSuite() {
        override fun newLoomPair(): Pair<Loom, Loom> = loom to loom
        override fun capabilities(): SeamCapabilities = SeamCapabilities.FULL
        override fun capabilityGaps(): Map<String, String> = emptyMap()
        override fun chosenSelfIdGap(): String? = gap
        override fun joinerRosterOrigin(): JoinerRosterOrigin =
            JoinerRosterOrigin.FilledByConstruction("a rig over one InMemoryLoom (#4194 positive control)")
    }

    /**
     * Weaves every rendezvous with its chosen id removed, so both ends present the ids the inner loom
     * mints for itself: Multipeer's observable, on the reference loom.
     *
     * Implemented rather than delegated (`Loom by inner`) for the reason [DecoratingJoinerLoom]
     * gives: [Loom.host] and [Loom.join] are default members, so delegation would forward them to the
     * inner loom's own `weave` and route past this override.
     */
    private class IdStrippingLoom(private val inner: Loom) : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = inner.weave(
            when (rendezvous) {
                is Rendezvous.New -> rendezvous.copy(chosenId = null)
                is Rendezvous.Existing -> rendezvous.copy(selfId = null)
            },
        )

        override fun capability(): TransportCapability = inner.capability()
    }
}
