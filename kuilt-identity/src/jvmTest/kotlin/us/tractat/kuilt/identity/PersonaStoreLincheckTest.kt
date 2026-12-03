package us.tractat.kuilt.identity

import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * Mints and retried mints, adopts of one key into two personas and of the signer into A, merges, a
 * forget of one persona, a reclaim and the reads: the owner and busy checks (#4046) and an adopt
 * racing a forget (#4061).
 *
 * The random scenarios sample which pairs run on two threads; the custom ones name the pairs this
 * class is about, and are the only guarantee. At [PersonaStoreLincheckHarness.DEFAULT] the run is a
 * regression gate: 8 random scenarios cover some of the 55 cross-thread pairs, and 100 invocations
 * per custom scenario is too few to find a race. [PersonaStoreLincheckDeepTest] runs the same class
 * at [PersonaStoreLincheckHarness.DEEP].
 *
 * The adopt of the signer, whose last statement names A, never runs alongside a forget of A: that
 * race is red on `main` and is [PersonaStoreForgetRaceLincheckTest]'s.
 */
open class PersonaStoreLincheckTest : PersonaStoreLincheckHarness() {
    protected open val budget: Budget = DEFAULT

    @Operation(cancellableOnSuspension = false) final override suspend fun mint() = super.mint()

    @Operation(cancellableOnSuspension = false) final override suspend fun mintCancelled() = super.mintCancelled()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptIntoB() = super.adoptIntoB()

    @Operation(nonParallelGroup = SIGNER_AND_FORGET, cancellableOnSuspension = false) final override suspend fun adoptSignerIntoA() = super.adoptSignerIntoA()

    @Operation(cancellableOnSuspension = false) final override suspend fun mergeIntoA() = super.mergeIntoA()

    @Operation(nonParallelGroup = SIGNER_AND_FORGET, cancellableOnSuspension = false) final override suspend fun forgetA() = super.forgetA()

    @Operation(cancellableOnSuspension = false) final override suspend fun reclaimSpare() = super.reclaimSpare()

    @Operation(cancellableOnSuspension = false) final override suspend fun personas() = super.personas()

    @Operation(cancellableOnSuspension = false) final override suspend fun pending() = super.pending()

    @Validate final override fun checkInvariants() = super.checkInvariants()

    @Test
    fun modelCheck() = runModelCheck(
        this::class,
        expected = setOf(
            Op.MINT, Op.MINT_CANCELLED, Op.ADOPT_A, Op.ADOPT_B, Op.ADOPT_SIGNER, Op.MERGE_A, Op.FORGET_A, Op.RECLAIM, Op.PERSONAS, Op.PENDING,
        ),
        budget = budget,
        custom = listOf(
            { parallel { thread { actor(::adoptIntoA) }; thread { actor(::forgetA) } } },
            { parallel { thread { actor(::adoptIntoA) }; thread { actor(::adoptIntoB) } } },
            { parallel { thread { actor(::adoptSignerIntoA) }; thread { actor(::adoptIntoA) } } },
            { parallel { thread { actor(::mint) }; thread { actor(::forgetA) } } },
            { parallel { thread { actor(::mintCancelled); actor(::mint) }; thread { actor(::mint) } } },
            { parallel { thread { actor(::reclaimSpare); actor(::pending) }; thread { actor(::mergeIntoA); actor(::personas) } } },
        ),
    )

    protected companion object {
        /**
         * An adopt of the signer alongside a forget of A leaves the signer naming A, red on `main`
         * (#4085). Once fixed, drop this group and add the pair to the custom scenarios.
         */
        const val SIGNER_AND_FORGET = "signerAndForget"
    }
}

/** [PersonaStoreLincheckTest] at [PersonaStoreLincheckHarness.DEEP]: only in `personaStoreLincheckDeep`. */
class PersonaStoreLincheckDeepTest : PersonaStoreLincheckTest() {
    override val budget: Budget = DEEP
}

/**
 * [PersonaStore.forgetPersonas] and [PersonaStore.forgetAll] against mints and retried mints (#4069),
 * merges, a forget of one persona, a reclaim, the reads and each other. Adopts run here too, but
 * never alongside a whole-device forget: that pairing is [PersonaStoreForgetRaceLincheckTest]'s, and
 * it is red on `main`. The random scenarios sample pairs, the custom ones are the guarantee, and
 * [PersonaStoreWholeDeviceLincheckDeepTest] runs the class at [PersonaStoreLincheckHarness.DEEP].
 */
open class PersonaStoreWholeDeviceLincheckTest : PersonaStoreLincheckHarness() {
    protected open val budget: Budget = DEFAULT

    @Operation(cancellableOnSuspension = false) final override suspend fun mint() = super.mint()

    @Operation(cancellableOnSuspension = false) final override suspend fun mintCancelled() = super.mintCancelled()

    @Operation(nonParallelGroup = ADOPTS_AND_ERASERS, cancellableOnSuspension = false) final override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation(nonParallelGroup = ADOPTS_AND_ERASERS, cancellableOnSuspension = false) final override suspend fun forgetPersonas() = super.forgetPersonas()

    @Operation(nonParallelGroup = ADOPTS_AND_ERASERS, cancellableOnSuspension = false) final override suspend fun forgetAll() = super.forgetAll()

    @Operation(cancellableOnSuspension = false) final override suspend fun mergeIntoA() = super.mergeIntoA()

    @Operation(cancellableOnSuspension = false) final override suspend fun forgetA() = super.forgetA()

    @Operation(cancellableOnSuspension = false) final override suspend fun reclaimSpare() = super.reclaimSpare()

    @Operation(cancellableOnSuspension = false) final override suspend fun personas() = super.personas()

    @Operation(cancellableOnSuspension = false) final override suspend fun pending() = super.pending()

    @Validate final override fun checkInvariants() = super.checkInvariants()

    @Test
    fun modelCheck() = runModelCheck(
        this::class,
        expected = setOf(
            Op.MINT, Op.MINT_CANCELLED, Op.ADOPT_A, Op.FORGET_PERSONAS, Op.FORGET_ALL, Op.MERGE_A, Op.FORGET_A, Op.RECLAIM, Op.PERSONAS, Op.PENDING,
        ),
        budget = budget,
        custom = listOf(
            { parallel { thread { actor(::mint) }; thread { actor(::forgetPersonas) } } },
            { parallel { thread { actor(::mint) }; thread { actor(::forgetAll) } } },
            { parallel { thread { actor(::mintCancelled); actor(::mint) }; thread { actor(::forgetPersonas) } } },
            { parallel { thread { actor(::forgetAll) }; thread { actor(::forgetAll) } } },
            { parallel { thread { actor(::forgetPersonas) }; thread { actor(::forgetAll) } } },
            { parallel { thread { actor(::forgetPersonas) }; thread { actor(::forgetA) } } },
            { parallel { thread { actor(::forgetAll); actor(::pending) }; thread { actor(::reclaimSpare); actor(::personas) } } },
            { parallel { thread { actor(::adoptIntoA); actor(::mergeIntoA) }; thread { actor(::mint) } } },
        ),
    )

    protected companion object {
        /**
         * An adopt alongside a whole-device forget binds a key the forget erased: the race
         * [PersonaStoreForgetRaceLincheckTest] finds on `main` (#4085). Once fixed, drop this group and
         * add the pairs to the custom scenarios.
         */
        const val ADOPTS_AND_ERASERS = "adoptsAndErasers"
    }
}

/** [PersonaStoreWholeDeviceLincheckTest] at [PersonaStoreLincheckHarness.DEEP]: only in `personaStoreLincheckDeep`. */
class PersonaStoreWholeDeviceLincheckDeepTest : PersonaStoreWholeDeviceLincheckTest() {
    override val budget: Budget = DEEP
}

/**
 * The positive controls: races Lincheck finds on `main`, both tracked by #4085. Each test passes when
 * Lincheck finds its race, breaking the invariant named, within half of [RACE_INVOCATIONS]; it prints
 * the invocation it found the race at.
 *
 * - An adopt that a whole-device forget runs inside binds the key the forget erased. A mint did the
 *   same until #4069's forget epoch; the epoch covers the mint and not the adopt.
 * - An adopt of a key whose last statement names A, refused by a forget of A's mark, leaves that key
 *   naming A: the forget skipped it as busy, trusting the adopt to bind it.
 */
class PersonaStoreForgetRaceLincheckTest : PersonaStoreLincheckHarness() {
    @Operation(cancellableOnSuspension = false) override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation(cancellableOnSuspension = false) override suspend fun adoptIntoB() = super.adoptIntoB()

    @Operation(cancellableOnSuspension = false) override suspend fun adoptSignerIntoA() = super.adoptSignerIntoA()

    @Operation(cancellableOnSuspension = false) override suspend fun forgetA() = super.forgetA()

    @Operation(cancellableOnSuspension = false) override suspend fun forgetPersonas() = super.forgetPersonas()

    @Operation(cancellableOnSuspension = false) override suspend fun forgetAll() = super.forgetAll()

    @Validate override fun checkInvariants() = super.checkInvariants()

    @Test
    fun adoptAgainstForgetPersonas() = findsRace(ERASED_KEY_BOUND, WHOLE_DEVICE) {
        parallel { thread { actor(::adoptIntoB) }; thread { actor(::forgetPersonas) } }
    }

    @Test
    fun adoptAgainstForgetAll() = findsRace(ERASED_KEY_BOUND, WHOLE_DEVICE) {
        parallel { thread { actor(::adoptIntoA) }; thread { actor(::forgetAll) } }
    }

    @Test
    fun refusedAdoptAgainstForget() = findsRace(STILL_NAMES, ONE_PERSONA) {
        parallel { thread { actor(::adoptSignerIntoA) }; thread { actor(::forgetA) } }
    }

    /** Lincheck, on [scenario] alone, reports a broken invariant whose message holds [broken], well inside its budget. */
    private fun findsRace(broken: String, movesTo: String, scenario: DSLScenarioBuilder.() -> Unit) {
        val notFound = "Lincheck did not find the race in $RACE_INVOCATIONS invocations. If #4085 is fixed, move this scenario " +
            "into $movesTo's custom scenarios, which the deep run checks at ${DEEP.perCustom} invocations, and drop its " +
            "nonParallelGroup. Otherwise the budget has drifted: Lincheck found it within ${RACE_INVOCATIONS / 2} until now."
        val failure = assertFails(notFound) {
            runModelCheck(PersonaStoreForgetRaceLincheckTest::class, emptySet(), Budget(0, 0, RACE_INVOCATIONS), listOf(scenario))
        }
        val foundAt = Tally.validations()
        println("${PersonaStoreForgetRaceLincheckTest::class.simpleName}: found \"$broken\" at invocation $foundAt of $RACE_INVOCATIONS")
        val message = failure.message.orEmpty()
        assertTrue("checkInvariants" in message && broken in message, "Lincheck failed, but not on the invariant: $failure")
        assertTrue(foundAt <= RACE_INVOCATIONS / 2, "found at invocation $foundAt, past half of $RACE_INVOCATIONS: the budget has drifted")
    }

    private companion object {
        const val RACE_INVOCATIONS = 5_000
        const val ERASED_KEY_BOUND = "is bound to erased key"
        const val STILL_NAMES = "still names"
        const val WHOLE_DEVICE = "PersonaStoreWholeDeviceLincheckTest"
        const val ONE_PERSONA = "PersonaStoreLincheckTest"
    }
}
