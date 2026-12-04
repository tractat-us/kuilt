package us.tractat.kuilt.identity

import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test

/**
 * Mints and retried mints, adopts of one key into two personas and of the signer into A, merges, a
 * forget of one persona, a reclaim and the reads: the owner and busy checks (#4046), an adopt
 * racing a forget (#4061), and an adopt of the signer, whose last statement names A, racing a forget
 * of A (#4085).
 *
 * The random scenarios sample which pairs run on two threads; the custom ones name the pairs this
 * class is about, and are the only guarantee. No build runs this class (#4116); run it by hand through
 * `personaStoreLincheckDeep`. At [PersonaStoreLincheckHarness.DEFAULT] the run is small: 2 random scenarios cover a few of the 55 cross-thread pairs, and 5 invocations
 * per custom scenario is too few to find a race. [PersonaStoreLincheckDeepTest] runs the same class
 * at [PersonaStoreLincheckHarness.DEEP].
 */
open class PersonaStoreLincheckTest : PersonaStoreLincheckHarness() {
    protected open val budget: Budget = DEFAULT

    @Operation(cancellableOnSuspension = false) final override suspend fun mint() = super.mint()

    @Operation(cancellableOnSuspension = false) final override suspend fun mintCancelled() = super.mintCancelled()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptIntoB() = super.adoptIntoB()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptSignerIntoA() = super.adoptSignerIntoA()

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
            // #4085: a forget of A skipped the signer as busy, and the adopt its mark refused never bound it.
            { parallel { thread { actor(::adoptSignerIntoA) }; thread { actor(::forgetA) } } },
        ),
    )
}

/** [PersonaStoreLincheckTest] at [PersonaStoreLincheckHarness.DEEP]: only in `personaStoreLincheckDeep`. */
class PersonaStoreLincheckDeepTest : PersonaStoreLincheckTest() {
    override val budget: Budget = DEEP
}

/**
 * [PersonaStore.forgetPersonas] and [PersonaStore.forgetAll] against mints and retried mints (#4069),
 * adopts (#4085), merges, a forget of one persona, a reclaim, the reads and each other. The random
 * scenarios sample pairs, the custom ones are the guarantee, no build runs it (#4116), and
 * [PersonaStoreWholeDeviceLincheckDeepTest] runs the class at [PersonaStoreLincheckHarness.DEEP].
 * The `adoptIntoA; mergeIntoA ‖ mint` scenario is there so an adopt answers and a merge runs at any
 * budget: in 4 random scenarios at 5 invocations each, no adopt answered. The last two pair an adopt
 * with each whole-device forget (#4085). Two overlapping forgets with a write between them need three
 * threads; `PersonaStoreOverlappingForgetsTest` forces those interleavings instead (#4117).
 */
open class PersonaStoreWholeDeviceLincheckTest : PersonaStoreLincheckHarness() {
    protected open val budget: Budget = DEFAULT

    @Operation(cancellableOnSuspension = false) final override suspend fun mint() = super.mint()

    @Operation(cancellableOnSuspension = false) final override suspend fun mintCancelled() = super.mintCancelled()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptIntoA() = super.adoptIntoA()

    @Operation(cancellableOnSuspension = false) final override suspend fun adoptIntoB() = super.adoptIntoB()

    @Operation(cancellableOnSuspension = false) final override suspend fun forgetPersonas() = super.forgetPersonas()

    @Operation(cancellableOnSuspension = false) final override suspend fun forgetAll() = super.forgetAll()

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
            Op.MINT, Op.MINT_CANCELLED, Op.ADOPT_A, Op.ADOPT_B, Op.FORGET_PERSONAS, Op.FORGET_ALL, Op.MERGE_A, Op.FORGET_A, Op.RECLAIM, Op.PERSONAS, Op.PENDING,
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
            // #4085: the adopt held its key busy while the forget erased it, then bound the erased handle.
            { parallel { thread { actor(::adoptIntoA) }; thread { actor(::forgetAll) } } },
            { parallel { thread { actor(::adoptIntoB) }; thread { actor(::forgetPersonas) } } },
        ),
    )
}

/** [PersonaStoreWholeDeviceLincheckTest] at [PersonaStoreLincheckHarness.DEEP]: only in `personaStoreLincheckDeep`. */
class PersonaStoreWholeDeviceLincheckDeepTest : PersonaStoreWholeDeviceLincheckTest() {
    override val budget: Budget = DEEP
}
