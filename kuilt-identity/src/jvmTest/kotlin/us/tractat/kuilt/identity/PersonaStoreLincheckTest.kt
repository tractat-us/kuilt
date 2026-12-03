package us.tractat.kuilt.identity

import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * Mints, adopts of one key into two personas, merges, a forget of one persona, a reclaim and the
 * reads, in every pairing but one: the owner and busy checks (#4046) and an adopt racing a forget
 * (#4061). The adopt of a key whose last statement names A never runs alongside a forget of A: that
 * race is red on `main`, and is [PersonaStoreForgetRaceLincheckTest]'s. Whole-device forgets are
 * [PersonaStoreWholeDeviceLincheckTest]'s.
 */
class PersonaStoreLincheckTest : PersonaStoreLincheckHarness() {
    @Operation override suspend fun mint() = super.mint()

    @Operation override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation override suspend fun adoptIntoB() = super.adoptIntoB()

    @Operation(nonParallelGroup = SIGNER_AND_FORGET) override suspend fun adoptSignerIntoA() = super.adoptSignerIntoA()

    @Operation override suspend fun mergeIntoA() = super.mergeIntoA()

    @Operation(nonParallelGroup = SIGNER_AND_FORGET) override suspend fun forgetA() = super.forgetA()

    @Operation override suspend fun reclaimSpare() = super.reclaimSpare()

    @Operation override suspend fun personas() = super.personas()

    @Operation override suspend fun pending() = super.pending()

    @Validate override fun checkInvariants() = super.checkInvariants()

    @Test
    fun modelCheck() = runModelCheck(
        PersonaStoreLincheckTest::class,
        expected = setOf(Op.MINT, Op.ADOPT_A, Op.ADOPT_B, Op.ADOPT_SIGNER, Op.MERGE_A, Op.FORGET_A, Op.RECLAIM, Op.PERSONAS, Op.PENDING),
        randomScenarios = 8,
        invocations = 100,
        custom = listOf(
            { parallel { thread { actor(::adoptIntoA) }; thread { actor(::forgetA) } } },
            { parallel { thread { actor(::adoptIntoA) }; thread { actor(::adoptIntoB) } } },
            { parallel { thread { actor(::adoptSignerIntoA) }; thread { actor(::adoptIntoA) } } },
            { parallel { thread { actor(::mint) }; thread { actor(::forgetA) } } },
            { parallel { thread { actor(::reclaimSpare); actor(::pending) }; thread { actor(::mergeIntoA); actor(::personas) } } },
        ),
    )

    private companion object {
        /** An adopt of the signer alongside a forget of A leaves the signer naming A: red on `main`. */
        const val SIGNER_AND_FORGET = "signerAndForget"
    }
}

/**
 * [PersonaStore.forgetPersonas] and [PersonaStore.forgetAll] against merges, a forget of one persona,
 * a reclaim, the reads and each other. Mints and adopts run here too, but never alongside a
 * whole-device forget: that pairing is [PersonaStoreForgetRaceLincheckTest]'s, and it is red on `main`.
 */
class PersonaStoreWholeDeviceLincheckTest : PersonaStoreLincheckHarness() {
    @Operation(nonParallelGroup = KEY_MAKERS_AND_ERASERS) override suspend fun mint() = super.mint()

    @Operation(nonParallelGroup = KEY_MAKERS_AND_ERASERS) override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation(nonParallelGroup = KEY_MAKERS_AND_ERASERS) override suspend fun forgetPersonas() = super.forgetPersonas()

    @Operation(nonParallelGroup = KEY_MAKERS_AND_ERASERS) override suspend fun forgetAll() = super.forgetAll()

    @Operation override suspend fun mergeIntoA() = super.mergeIntoA()

    @Operation override suspend fun forgetA() = super.forgetA()

    @Operation override suspend fun reclaimSpare() = super.reclaimSpare()

    @Operation override suspend fun personas() = super.personas()

    @Operation override suspend fun pending() = super.pending()

    @Validate override fun checkInvariants() = super.checkInvariants()

    @Test
    fun modelCheck() = runModelCheck(
        PersonaStoreWholeDeviceLincheckTest::class,
        expected = setOf(Op.FORGET_PERSONAS, Op.FORGET_ALL, Op.MERGE_A, Op.FORGET_A, Op.RECLAIM, Op.PERSONAS, Op.PENDING),
        randomScenarios = 8,
        invocations = 100,
        custom = listOf(
            { parallel { thread { actor(::forgetAll) }; thread { actor(::forgetAll) } } },
            { parallel { thread { actor(::forgetPersonas) }; thread { actor(::forgetAll) } } },
            { parallel { thread { actor(::forgetPersonas) }; thread { actor(::forgetA) } } },
            { parallel { thread { actor(::forgetAll); actor(::pending) }; thread { actor(::reclaimSpare); actor(::personas) } } },
        ),
    )

    private companion object {
        /**
         * A mint or an adopt alongside a whole-device forget binds a key the forget erased: the race
         * [PersonaStoreForgetRaceLincheckTest] finds on `main`. Kept apart here so this class is green.
         */
        const val KEY_MAKERS_AND_ERASERS = "keyMakersAndErasers"
    }
}

/**
 * The positive controls: races Lincheck finds on `main`. Each test passes when Lincheck finds its race
 * and the invariant it breaks, so the harness is shown to reach an interleaving that matters. When a
 * fix lands, its test here goes red: move its scenario into the green classes above.
 *
 * - A mint whose passkey prompt a whole-device forget runs inside binds the key the forget erased
 *   (#4069, whose forget epoch covers the mint and not the adopt).
 * - An adopt in the same place binds its key the same way.
 * - An adopt of a key whose last statement names A, refused by a forget of A's mark, leaves that key
 *   naming A: the forget skipped it as busy, trusting the adopt to bind it.
 */
class PersonaStoreForgetRaceLincheckTest : PersonaStoreLincheckHarness() {
    @Operation override suspend fun mint() = super.mint()

    @Operation override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation override suspend fun adoptIntoB() = super.adoptIntoB()

    @Operation override suspend fun adoptSignerIntoA() = super.adoptSignerIntoA()

    @Operation override suspend fun forgetA() = super.forgetA()

    @Operation override suspend fun forgetPersonas() = super.forgetPersonas()

    @Operation override suspend fun forgetAll() = super.forgetAll()

    @Validate override fun checkInvariants() = super.checkInvariants()

    @Test
    fun mintAgainstForgetPersonas() = findsRace(ERASED_KEY_BOUND) { parallel { thread { actor(::mint) }; thread { actor(::forgetPersonas) } } }

    @Test
    fun mintAgainstForgetAll() = findsRace(ERASED_KEY_BOUND) { parallel { thread { actor(::mint) }; thread { actor(::forgetAll) } } }

    @Test
    fun adoptAgainstForgetPersonas() = findsRace(ERASED_KEY_BOUND) { parallel { thread { actor(::adoptIntoB) }; thread { actor(::forgetPersonas) } } }

    @Test
    fun adoptAgainstForgetAll() = findsRace(ERASED_KEY_BOUND) { parallel { thread { actor(::adoptIntoA) }; thread { actor(::forgetAll) } } }

    @Test
    fun refusedAdoptAgainstForget() = findsRace(STILL_NAMES) { parallel { thread { actor(::adoptSignerIntoA) }; thread { actor(::forgetA) } } }

    /** Lincheck, on [scenario] alone, reports a broken invariant whose message holds [broken]. */
    private fun findsRace(broken: String, scenario: DSLScenarioBuilder.() -> Unit) {
        val failure = assertFails {
            runModelCheck(PersonaStoreForgetRaceLincheckTest::class, emptySet(), 0, INVOCATIONS_PER_RACE, listOf(scenario))
        }
        val message = failure.message.orEmpty()
        assertTrue("checkInvariants" in message && broken in message, "Lincheck failed, but not on the invariant: $failure")
    }

    private companion object {
        const val INVOCATIONS_PER_RACE = 2_000
        const val ERASED_KEY_BOUND = "is bound to erased key"
        const val STILL_NAMES = "still names"
    }
}
