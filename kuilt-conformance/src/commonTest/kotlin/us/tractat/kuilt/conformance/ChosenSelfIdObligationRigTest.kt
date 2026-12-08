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
 * The **positive control** for [SeamConformanceSuite.chosenSelfIdIsHonouredAtBothEnds] (#4194):
 * proof that the obligation can go red, and that it goes red on the assertions it names.
 *
 * Every in-tree harness honours a chosen id, so on the real fabrics the obligation cannot fail: an
 * early `return` before its checks would leave the whole suite green. The rows below are what reds
 * instead.
 *
 *  - [aLoomThatIgnoresTheChosenIdsFails] — the obligation against a loom that drops
 *    the chosen ids.
 *  - [aLoomThatHonoursTheChosenIdsPasses] — the control: the reference loom, which honours them.
 *    Without it a rig that failed to weave at all would look like a successful demonstration.
 *
 * Driving the `internal` body ([SeamConformanceSuite.runChosenSelfIdIsHonoured]) rather than the
 * inherited `@Test` wrapper follows [JoinerRosterObligationRigTest]: it composes inside one
 * `runTest`, which is what wasmJs needs. The harnesses are **anonymous** objects because a named
 * concrete subclass would be collected by the JUnit4 (Android) runner as its own test class.
 */
class ChosenSelfIdObligationRigTest {

    // ── a loom that keeps its own ids must fail ──────────────────────────────

    @Test
    fun aLoomThatIgnoresTheChosenIdsFails(): TestResult = runTest {
        val failure = assertFailsWith<AssertionError>(
            "a loom that weaves both ends under its own ids must FAIL the chosen-peer-id obligation",
        ) {
            harness(IdStrippingLoom(InMemoryLoom())).runChosenSelfIdIsHonoured(this)
        }

        // The SHAPE of the red: both selfId arms, and nothing else. The far-end awaits are unbounded
        // and come after these, so a red that names them proves the obligation ran to its checks
        // rather than wedging or failing in setup.
        assertAll(
            { assertRedNames("the host must present the id its rendezvous chose", failure) },
            { assertRedNames("the joiner must present the id its rendezvous chose", failure) },
            { assertArmCount(2, failure) },
        )
    }

    @Test
    fun aLoomThatHonoursTheChosenIdsPasses(): TestResult = runTest {
        // Control for the red: the reference loom. It reaches the far-end checks — the rosters
        // and the attributed broadcasts — and passes them.
        harness(InMemoryLoom()).runChosenSelfIdIsHonoured(this)
    }

    /** [assertRedOn]'s check, worded for a red that may name either end. */
    private fun assertRedNames(fragment: String, failure: Throwable) {
        assertTrue(
            fragment in failure.message.orEmpty(),
            "the red must name \"$fragment\"; got: ${failure.message}",
        )
    }

    // ── harnesses ────────────────────────────────────────────────────────────

    private fun harness(loom: Loom): SeamConformanceSuite = object : SeamConformanceSuite() {
        override fun newLoomPair(): Pair<Loom, Loom> = loom to loom
        override fun capabilities(): SeamCapabilities = SeamCapabilities.FULL
        override fun capabilityGaps(): Map<String, String> = emptyMap()
        override fun joinerRosterOrigin(): JoinerRosterOrigin =
            JoinerRosterOrigin.FilledByConstruction("a rig over one InMemoryLoom (#4194 positive control)")
    }

    /**
     * Weaves every rendezvous with its chosen id removed, so both ends present the ids the inner loom
     * mints for itself: the observable of a fabric that keeps its own id on the wire.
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
