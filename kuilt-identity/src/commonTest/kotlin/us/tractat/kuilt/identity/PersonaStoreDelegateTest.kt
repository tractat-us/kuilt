@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * [PersonaStore.delegate] (#4258): a person persona's device signs a delegation only through the
 * approval hook, never one that outlives [Delegation.MAX_UNHEARD_LIFETIME_MILLIS], and keeps what it
 * signed across a reopen.
 *
 * Real P-256 throughout, so [Delegation.isSignedByIssuer] checks a real signature. Every refusal arm
 * that kuilt itself must make is run with an approver that would say yes, so a refusal there cannot
 * be the approver's; the arm where the approver says no uses one that says no. Each refusal sits
 * beside a control that signs, and every arm counts the key's signatures and the hook's calls.
 */
class PersonaStoreDelegateTest {
    private val clock = SetClock(NOW)

    /**
     * A store over a durable store and a key store of its own, its person persona with a counting key,
     * and an agent persona held on another device.
     */
    private suspend fun fixture(seed: Int = 1): Fixture {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        val store = PersonaStore.open(durable, keys)
        val person = store.mint(Random(seed))
        val agent = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(seed + 100)).id
        return Fixture(durable, keys, store, person.id, CountingKey(person.key), agent)
    }

    private class Fixture(
        val durable: InMemoryDurableStore,
        val keys: InMemoryDeviceKeyStore,
        val store: PersonaStore,
        val person: PersonaId,
        val key: CountingKey,
        val agent: PersonaId,
    ) {
        /** The same store as the next launch opens it. */
        suspend fun reopen(): PersonaStore = PersonaStore.open(durable, keys)

        fun request(notAfter: Long = NOW + HOUR, scopes: Set<DelegatedScope> = setOf(READ, WRITE)): DelegationRequest =
            DelegationRequest(person, agent, scopes, notAfter, Origin)
    }

    @Test
    fun aRefusingHookSignsAndKeepsNothing() = runTest {
        suspend fun arm(approver: Approver): List<() -> Unit> {
            val f = fixture()
            val outcome = f.store.delegate(f.key, f.request(), clock, approver)
            val kept = f.store.delegations(f.person)
            val keptAfterReopen = f.reopen().delegations(f.person)
            return if (approver.says) {
                listOf(
                    { assertIs<DelegationOutcome.Delegated>(outcome, "control: a hook that says yes signs") },
                    { assertEquals(1, f.key.signs, "control: one signature") },
                    { assertEquals(1, kept.size, "control: and keeps it") },
                    { assertEquals(1, keptAfterReopen.size, "control: across a reopen") },
                )
            } else {
                listOf(
                    { assertEquals(DelegationOutcome.Declined, outcome) },
                    { assertEquals(1, approver.asked, "the hook was asked") },
                    { assertEquals(0, f.key.signs, "the key signed nothing") },
                    { assertEquals(emptyList(), kept, "the store keeps nothing") },
                    { assertEquals(emptyList(), keptAfterReopen, "nor does a reopened store") },
                )
            }
        }
        assertAll(*(arm(Approver.no()) + arm(Approver.yes())).toTypedArray())
    }

    @Test
    fun anApprovedDelegationDecodesIsSignedAndSurvivesAReopen() = runTest {
        val f = fixture()
        val outcome = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), clock, Approver.yes()))
        val delegation = outcome.delegation
        val decoded = Delegation.decode(delegation.wire)
        val signed = decoded?.isSignedByIssuer() == true
        val reopened = f.reopen()
        assertAll(
            { assertEquals(delegation, decoded, "the wire decodes to the same delegation") },
            { assertTrue(signed, "signed by its issuer's key") },
            { assertEquals(GrantAuthority.Persona(f.person, f.key.id), delegation.issuer) },
            { assertEquals(GrantSubject.Persona(f.agent), delegation.subject) },
            { assertEquals(setOf(READ, WRITE), delegation.scopes) },
            { assertEquals(NOW, delegation.issuedAt) },
            { assertEquals(NOW + HOUR, delegation.notAfter) },
            { assertEquals(listOf(delegation), f.store.delegations(f.person), "the store keeps it") },
            { assertEquals(listOf(delegation), reopened.delegations(f.person), "and a reopened store still has it") },
        )
    }

    @Test
    fun aSecondDelegationIsKeptAfterTheFirst() = runTest {
        val f = fixture()
        val first = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), clock, Approver.yes())).delegation
        clock.millis += 1
        val second = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(scopes = setOf(READ)), clock, Approver.yes())).delegation
        val reopened = f.reopen()
        assertAll(
            { assertEquals(listOf(first, second), f.store.delegations(f.person), "in the order they were signed") },
            { assertEquals(listOf(first, second), reopened.delegations(f.person), "across a reopen") },
        )
    }

    /**
     * Every lifetime past the ceiling, [Grant.NO_EXPIRY] and a millisecond short of it included, and
     * every expiry not after now, is refused before the hook is asked. The approver says yes, so the
     * refusal is kuilt's. The control is a lifetime exactly at the ceiling.
     */
    @Test
    fun aLifetimePastTheCeilingIsRefusedBeforeTheHookIsAsked() = runTest {
        val refused = mapOf(
            "a millisecond past the ceiling" to NOW + Delegation.MAX_UNHEARD_LIFETIME_MILLIS + 1,
            "NO_EXPIRY" to Grant.NO_EXPIRY,
            "a millisecond short of NO_EXPIRY" to Grant.NO_EXPIRY - 1,
            "now" to NOW,
            "before now" to NOW - 1,
        )
        val arms = refused.flatMap { (name, notAfter) ->
            val f = fixture()
            val approver = Approver.yes()
            val outcome = f.store.delegate(f.key, f.request(notAfter = notAfter), clock, approver)
            listOf<() -> Unit>(
                { assertIs<DelegationOutcome.Refused>(outcome, "$name: $outcome") },
                { assertEquals(0, approver.asked, "$name: the hook was not asked") },
                { assertEquals(0, f.key.signs, "$name: nothing signed") },
                { assertEquals(emptyList(), f.store.delegations(f.person), "$name: nothing kept") },
            )
        }
        val f = fixture()
        val atCeiling = f.store.delegate(f.key, f.request(notAfter = NOW + Delegation.MAX_UNHEARD_LIFETIME_MILLIS), clock, Approver.yes())
        assertAll(
            *arms.toTypedArray(),
            { assertIs<DelegationOutcome.Delegated>(atCeiling, "control: a lifetime exactly at the ceiling signs") },
        )
    }

    /**
     * The delegation is dated when the hook has answered, which may be minutes after the request:
     * [Delegation.issuedAt] is then, and a grant that ran out meanwhile, or that a clock set back
     * would stretch past the ceiling, is refused with nothing signed.
     */
    @Test
    fun theDelegationIsDatedWhenTheHookAnswers() = runTest {
        suspend fun signedAfter(step: Long, notAfter: Long): Pair<DelegationOutcome, Int> {
            val f = fixture()
            clock.millis = NOW
            val slow = Approver { request -> clock.millis += step; DelegationAnswer(request.scopes, request.notAfter) }
            return f.store.delegate(f.key, f.request(notAfter = notAfter), clock, slow) to f.key.signs
        }
        val (tenMinutes, _) = signedAfter(step = 10 * MINUTE, notAfter = NOW + HOUR)
        val (ranOut, ranOutSigns) = signedAfter(step = HOUR, notAfter = NOW + HOUR)
        val (setBack, setBackSigns) = signedAfter(step = -1, notAfter = NOW + Delegation.MAX_UNHEARD_LIFETIME_MILLIS)
        assertAll(
            { assertEquals(NOW + 10 * MINUTE, assertIs<DelegationOutcome.Delegated>(tenMinutes).delegation.issuedAt) },
            { assertIs<DelegationOutcome.Refused>(ranOut, "the grant ran out while the hook answered") },
            { assertEquals(0, ranOutSigns) },
            { assertIs<DelegationOutcome.Refused>(setBack, "a clock set back would stretch it past the ceiling") },
            { assertEquals(0, setBackSigns) },
        )
    }

    @Test
    fun theIssuerMustBeAPersonaThisStoreHolds() = runTest {
        val f = fixture()
        val approver = Approver.yes()
        val notHeld = DelegationRequest(f.agent, f.person, setOf(READ), NOW + HOUR, Origin)
        val thrown = thrownBy { f.store.delegate(f.key, notHeld, clock, approver) }
        val askedBefore = approver.asked
        val signsBefore = f.key.signs
        val control = f.store.delegate(f.key, f.request(), clock, approver)
        assertAll(
            { assertIs<IllegalArgumentException>(thrown, "the agent's persona is not held here") },
            { assertEquals(0, askedBefore, "the hook was not asked") },
            { assertEquals(0, signsBefore) },
            { assertIs<DelegationOutcome.Delegated>(control, "control: the held person signs") },
        )
    }

    @Test
    fun theSubjectMustBeAnotherPersona() = runTest {
        val f = fixture()
        assertAll(
            { assertFailsWith<IllegalArgumentException> { DelegationRequest(f.person, f.person, setOf(READ), NOW + HOUR, Origin) } },
            { DelegationRequest(f.person, f.agent, setOf(READ), NOW + HOUR, Origin) },
        )
    }

    /** A key that does not speak for the person, another persona's on this device, is refused before the hook. */
    @Test
    fun aKeyThatDoesNotSpeakForThePersonIsRefused() = runTest {
        val f = fixture()
        val other = CountingKey(f.store.mint(Random(77)).key)
        val approver = Approver.yes()
        val outcome = f.store.delegate(other, f.request(), clock, approver)
        val askedBefore = approver.asked
        val keptBefore = f.store.delegations(f.person)
        val control = f.store.delegate(f.key, f.request(), clock, approver)
        assertAll(
            { assertIs<DelegationOutcome.Refused>(outcome, "$outcome") },
            { assertEquals(0, askedBefore, "the hook was not asked") },
            { assertEquals(0, other.signs, "nothing signed") },
            { assertEquals(emptyList(), keptBefore) },
            { assertIs<DelegationOutcome.Delegated>(control, "control: the person's own key signs") },
        )
    }

    /**
     * An answer granting more than was asked, a scope or a millisecond more, is an error in the
     * approver: it throws, and nothing is signed or kept. The control grants less than was asked, and
     * the delegation carries exactly that.
     */
    @Test
    fun anAnswerBeyondTheRequestThrowsAndKeepsNothing() = runTest {
        val f = fixture()
        val extraScope = Approver { DelegationAnswer(it.scopes + DelegatedScope("board:admin"), it.notAfter) }
        val later = Approver { DelegationAnswer(it.scopes, it.notAfter + 1) }
        val narrower = Approver { DelegationAnswer(setOf(READ), it.notAfter - MINUTE) }
        val moreScopes = thrownBy { f.store.delegate(f.key, f.request(), clock, extraScope) }
        val longer = thrownBy { f.store.delegate(f.key, f.request(), clock, later) }
        val signsBefore = f.key.signs
        val keptBefore = f.store.delegations(f.person)
        val control = f.store.delegate(f.key, f.request(), clock, narrower)
        assertAll(
            { assertIs<IllegalStateException>(moreScopes, "a scope not asked for") },
            { assertIs<IllegalStateException>(longer, "later than asked") },
            { assertEquals(0, signsBefore, "nothing signed") },
            { assertEquals(emptyList(), keptBefore, "nothing kept") },
            {
                val granted = assertIs<DelegationOutcome.Delegated>(control).delegation
                assertEquals(setOf(READ) to NOW + HOUR - MINUTE, granted.scopes to granted.notAfter, "control: the narrower grant is what is signed")
            },
        )
    }

    /** A retired person signs nothing, and its hook is not asked. The control is the same store unretired. */
    @Test
    fun aRetiredPersonIsRefusedBeforeTheHookIsAsked() = runTest {
        suspend fun arm(retired: Boolean): List<() -> Unit> {
            val f = fixture()
            if (retired) assertIs<RetirementOutcome.Retired>(f.store.retire(f.person, f.key.inner))
            val rigFired = f.store.graph(f.person)?.isRetired
            val approver = Approver.yes()
            val outcome = f.store.delegate(f.key, f.request(), clock, approver)
            val kept = f.store.delegations(f.person)
            return if (retired) {
                listOf(
                    { assertEquals(true, rigFired, "the rig: the person is retired") },
                    { assertIs<DelegationOutcome.Refused>(outcome, "$outcome") },
                    { assertEquals(0, approver.asked, "the hook was not asked") },
                    { assertEquals(0, f.key.signs, "nothing signed") },
                    { assertEquals(emptyList(), kept, "nothing kept") },
                )
            } else {
                listOf(
                    { assertIs<DelegationOutcome.Delegated>(outcome, "control: unretired, it signs") },
                    { assertEquals(1, f.key.signs) },
                )
            }
        }
        assertAll(*(arm(retired = true) + arm(retired = false)).toTypedArray())
    }

    /**
     * The person retired or forgotten while the hook answers: the graph is read again once it has, so
     * nothing is signed. Each arm counts that its rig ran inside the hook; the control's hook does
     * nothing else, and signs.
     */
    @Test
    fun aPersonRetiredOrForgottenWhileTheHookAnswersIsRefusedUnsigned() = runTest {
        val retired = interleave(Window.IN_THE_HOOK, Interruption.RETIRE)
        val forgotten = interleave(Window.IN_THE_HOOK, Interruption.FORGET)
        val control = interleave(Window.IN_THE_HOOK, Interruption.NOTHING)
        assertAll(
            *refusedArm("retired in the hook", retired, signs = 0).toTypedArray(),
            *refusedArm("forgotten in the hook", forgotten, signs = 0).toTypedArray(),
            { assertIs<DelegationOutcome.Delegated>(control.outcome, "control: ${control.outcome}") },
            { assertEquals(1 to 1, control.fired to control.signs, "control: the hook ran once, and the key signed") },
        )
    }

    /**
     * The person retired or forgotten in the window after the key signs and before the store keeps the
     * delegation: the graph is read once more under the store's lock, and the signed delegation is
     * dropped. The control signs and keeps.
     */
    @Test
    fun aPersonRetiredOrForgottenWhileTheKeySignsIsRefusedAndNothingKept() = runTest {
        val retired = interleave(Window.AFTER_THE_KEY_SIGNS, Interruption.RETIRE)
        val forgotten = interleave(Window.AFTER_THE_KEY_SIGNS, Interruption.FORGET)
        val control = interleave(Window.AFTER_THE_KEY_SIGNS, Interruption.NOTHING)
        assertAll(
            *refusedArm("retired as the key signed", retired, signs = 1).toTypedArray(),
            *refusedArm("forgotten as the key signed", forgotten, signs = 1).toTypedArray(),
            { assertIs<DelegationOutcome.Delegated>(control.outcome, "control: ${control.outcome}") },
            { assertEquals(1, control.kept.size, "control: kept") },
        )
    }

    private enum class Window { IN_THE_HOOK, AFTER_THE_KEY_SIGNS }

    private enum class Interruption { RETIRE, FORGET, NOTHING }

    private class Interleaved(
        val interruption: Interruption,
        val outcome: DelegationOutcome,
        val fired: Int,
        val signs: Int,
        val kept: List<Delegation>,
        val keptAfterReopen: List<Delegation>,
        val retired: Boolean,
        val held: Boolean,
    )

    /** One delegate call, with [interruption] run once in [window]. */
    private suspend fun interleave(window: Window, interruption: Interruption): Interleaved {
        val f = fixture()
        var fired = 0
        val interrupt: suspend () -> Unit = {
            fired++
            when (interruption) {
                Interruption.RETIRE -> assertIs<RetirementOutcome.Retired>(f.store.retire(f.person, f.key.inner))
                Interruption.FORGET -> f.store.forget(f.person)
                Interruption.NOTHING -> Unit
            }
        }
        val approver = when (window) {
            Window.IN_THE_HOOK -> Approver { request -> interrupt(); DelegationAnswer(request.scopes, request.notAfter) }
            Window.AFTER_THE_KEY_SIGNS -> Approver.yes().also {
                f.key.afterSign = {
                    f.key.afterSign = {}
                    interrupt()
                }
            }
        }
        val outcome = f.store.delegate(f.key, f.request(), clock, approver)
        val kept = f.store.delegations(f.person)
        val reopened = f.reopen()
        return Interleaved(
            interruption,
            outcome,
            fired,
            f.key.signs,
            kept,
            reopened.delegations(f.person),
            retired = reopened.graph(f.person)?.isRetired == true,
            held = reopened.personas().any { it.id == f.person },
        )
    }

    private fun refusedArm(name: String, arm: Interleaved, signs: Int): List<() -> Unit> = listOf(
        { assertEquals(1, arm.fired, "$name: the rig ran once") },
        {
            when (arm.interruption) {
                Interruption.RETIRE -> assertTrue(arm.retired, "$name: the rig retired the person")
                Interruption.FORGET -> assertTrue(!arm.held, "$name: the rig forgot the person")
                Interruption.NOTHING -> Unit
            }
        },
        { assertIs<DelegationOutcome.Refused>(arm.outcome, "$name: ${arm.outcome}") },
        { assertEquals(signs, arm.signs, "$name: signatures made") },
        { assertEquals(emptyList(), arm.kept, "$name: nothing kept") },
        { assertEquals(emptyList(), arm.keptAfterReopen, "$name: nor after a reopen") },
    )

    @Test
    fun forgettingThePersonForgetsItsDelegations() = runTest {
        val f = fixture()
        assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), clock, Approver.yes()))
        f.store.forget(f.person)
        val reopened = f.reopen()
        assertAll(
            { assertEquals(emptyList(), f.store.delegations(f.person)) },
            { assertEquals(emptyList(), reopened.delegations(f.person)) },
        )
    }

    /** What [block] threw, or `null` when it returned; a test's own cancellation still propagates. */
    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (failure: IllegalArgumentException) {
        failure
    } catch (failure: IllegalStateException) {
        currentCoroutineContext().ensureActive()
        failure
    }

    private class SetClock(var millis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(millis)
    }

    private object Origin : RequestOrigin {
        override val description: String = "a test"
    }

    /** An approver that counts the times it is asked. [says] is whether it means to say yes, for the arms that branch on it. */
    private class Approver(val says: Boolean = true, private val answering: suspend (DelegationRequest) -> DelegationAnswer?) : DelegationApprover {
        var asked = 0

        override suspend fun answer(request: DelegationRequest): DelegationAnswer? {
            asked++
            return answering(request)
        }

        companion object {
            fun yes(): Approver = Approver { DelegationAnswer(it.scopes, it.notAfter) }

            fun no(): Approver = Approver(says = false) { null }
        }
    }

    /** The person's key, counting its signatures. [afterSign] runs once each has been made: the window before the store keeps it. */
    private class CountingKey(val inner: PersonaDeviceKey) : PersonaDeviceKey by inner {
        var signs = 0
        var afterSign: suspend () -> Unit = {}

        override suspend fun sign(message: ByteArray): ByteArray {
            signs++
            return inner.sign(message).also { afterSign() }
        }
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        val READ = DelegatedScope("board:read")
        val WRITE = DelegatedScope("board:write")
    }
}
