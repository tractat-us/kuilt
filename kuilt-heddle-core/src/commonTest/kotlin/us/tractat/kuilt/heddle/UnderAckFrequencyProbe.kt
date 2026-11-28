package us.tractat.kuilt.heddle

import us.tractat.kuilt.heddle.EntitlementLedgerConservationTest.Companion.UNDER_ACK_SEED
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The frequency floor under the `e1` tolerance in `EntitlementLedgerConservationTest`'s under-ack
 * arm (#2673): 1,200 runs of the randomized relocation sequence with under-acked leaf finals, and a
 * floor on how many of them reach `PerEdgeSafety(e1)`, the strand's strict prefix.
 *
 * **Gated at the task level** (#2745): excluded from every test task unless
 * `-Pheddle.underAck.probe=true` (`kuilt-heddle-core/build.gradle.kts`), so an un-run probe is
 * absent from the results XML rather than present and green. It cost ~49 s of CI across the two
 * native targets for a *reachability* property, and what every build keeps instead is the breach
 * built by hand —
 * `EntitlementLedgerConservationTest.anUnderAckWhosePhantomCreditIsSpentBreaksPerEdgeSafetyOnTheStrandsPrefix` —
 * plus the treatment arm's first 80 runs. The hand-built pin proves the case is representable and
 * diagnosed exactly; only this probe proves the generator still finds it. Run it when the generator,
 * [EntitlementLedger.relocationPatch] or [EntitlementLedger.validate] changes:
 *
 *     ./gradlew :kuilt-heddle-core:jvmTest -Pheddle.underAck.probe=true --tests '*UnderAckFrequencyProbe*'
 *
 * and on a native target too, because a claim about what this counter reaches is a claim about
 * every target (#2592).
 *
 * **Why 1,200 runs.** Reaching the case is a tail event — the residue an under-ack strands has to
 * exceed `e1`'s cover **and** be spent through `g3` before the run ends — and a **chaotic** one,
 * not a smooth function of the generator's knobs: measured at 400 runs, biasing the coin to ¾ moved
 * the count *down* (3 → 2), so any perturbation re-samples it. Bias (the max-of-three under-ack
 * magnitude) multiplies the per-run rate ~2–3×, to ≈1.8%; sample size is what makes the count
 * stable. Re-seeding (the honest stand-in for an unrelated generator tweak) gives **3, 7, 13, 18** at
 * 600 runs and **14, 16, 20, 21, 22, 23, 23** at 1,200. At 600 a floor with any headroom would sit
 * below 3, the knife edge #2673 declined; at 1,200 the configured seed reads 22 and the worst of
 * seven trajectories is 14, so `>= 10` clears every one of them.
 *
 * **Not the inner step count.** Doubling the generator's `repeat(60)` to 120 was measured and is
 * *counter*productive — `prefixSafety` fell to 0, because the breach is a transient that later
 * honest delegation across `e1` washes out. Longer runs hide the case; more runs find it.
 */
class UnderAckFrequencyProbe {

    @Test
    fun theUnderAckArmReachesPerEdgeSafetyOnTheStrandsPrefixOftenEnough() {
        val rnd = Random(UNDER_ACK_SEED)
        val rig = EntitlementLedgerConservationTest.RelocationRig()
        val suite = EntitlementLedgerConservationTest()
        repeat(RUNS) { suite.randomizedRunWithRelocation(rnd, minted = 1_000L, allowUnderAck = true, rig = rig) }
        assertAll(
            // The probe's own witness that its body ran: on Kotlin/Native the XML's `time` is not one.
            { assertEquals(RUNS, rig.runs, "the probe did not make the runs its floors were measured at — $rig") },
            { assertTrue(rig.underAcks >= 600, "the under-ack rig fired too rarely — $rig") },
            { assertTrue(rig.moved >= 3_500, "too few generations actually moved — $rig") },
            { assertTrue(rig.accumulated >= 650, "the §12.3 accumulation arm fired too rarely — $rig") },
            {
                // The frequency floor (#2673): reachability, beside the magnitude bound in
                // `assertUnderAckIsAttributed` rather than in place of it. The bound reds when a move
                // leaks more than the fed lie explains; this reds when the arm stops reaching the
                // tolerated case at all. Neither implies the other.
                //
                // 10 against a measured 22. Not a tautology: reverting **both** bias knobs at this
                // run count reads 7 and reds it, and `allowUnderAck = false` reads 0.
                //
                // To re-derive: `prefixSafety` is printed by `RelocationRig.toString` only on failure,
                // so add a throwaway `{ assertTrue(false, "$rig") }` arm and read the count out of the
                // failure message, on a native target as well as the JVM.
                assertTrue(
                    rig.prefixSafety >= 10,
                    "the strand's strict prefix `e1` stopped reaching per-edge safety — the " +
                        "tolerance for it in assertUnderAckIsAttributed is now waving through a " +
                        "case nothing exercises — $rig",
                )
            },
        )
    }

    private companion object {
        const val RUNS = 1_200
    }
}
