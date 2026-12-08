@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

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
    private val durable = InMemoryDurableStore()
    private val keys = InMemoryDeviceKeyStore()
    private val clock = SetClock(NOW)

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys)

    /** The store, its person persona with a counting key, and an agent persona held on another device. */
    private suspend fun fixture(seed: Int = 1): Fixture {
        val store = open()
        val person = store.mint(Random(seed))
        val agent = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(seed + 100)).id
        return Fixture(store, person.id, CountingKey(person.key), agent)
    }

    private class Fixture(val store: PersonaStore, val person: PersonaId, val key: CountingKey, val agent: PersonaId) {
        fun request(notAfter: Long = NOW + HOUR, scopes: Set<DelegatedScope> = setOf(READ, WRITE)): DelegationRequest =
            DelegationRequest(person, agent, scopes, notAfter, Origin)
    }

    @Test
    fun aRefusingHookSignsAndKeepsNothing() = runTest {
        suspend fun arm(approver: Approver): List<() -> Unit> {
            val f = fixture()
            val outcome = f.store.delegate(f.key, f.request(), approver, clock)
            val kept = f.store.delegations(f.person)
            val keptAfterReopen = open().delegations(f.person)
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
        val outcome = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), Approver.yes(), clock))
        val delegation = outcome.delegation
        val decoded = Delegation.decode(delegation.wire)
        val reopened = open()
        assertAll(
            { assertEquals(delegation, decoded, "the wire decodes to the same delegation") },
            { assertTrue(decoded?.isSignedByIssuer() == true, "signed by its issuer's key") },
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
        val first = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), Approver.yes(), clock)).delegation
        clock.millis += 1
        val second = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(scopes = setOf(READ)), Approver.yes(), clock)).delegation
        assertAll(
            { assertEquals(listOf(first, second), f.store.delegations(f.person), "in the order they were signed") },
            { assertEquals(listOf(first, second), open().delegations(f.person), "across a reopen") },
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
            val outcome = f.store.delegate(f.key, f.request(notAfter = notAfter), approver, clock)
            listOf(
                { assertIs<DelegationOutcome.Refused>(outcome, "$name: $outcome") },
                { assertEquals(0, approver.asked, "$name: the hook was not asked") },
                { assertEquals(0, f.key.signs, "$name: nothing signed") },
                { assertEquals(emptyList(), f.store.delegations(f.person), "$name: nothing kept") },
            )
        }
        val f = fixture()
        val atCeiling = f.store.delegate(f.key, f.request(notAfter = NOW + Delegation.MAX_UNHEARD_LIFETIME_MILLIS), Approver.yes(), clock)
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
            return f.store.delegate(f.key, f.request(notAfter = notAfter), slow, clock) to f.key.signs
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
        assertAll(
            { assertFailsWith<IllegalArgumentException>("the agent's persona is not held here") { f.store.delegate(f.key, notHeld, approver, clock) } },
            { assertEquals(0, approver.asked, "the hook was not asked") },
            { assertEquals(0, f.key.signs) },
            { assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), approver, clock), "control: the held person signs") },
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
        val outcome = f.store.delegate(other, f.request(), approver, clock)
        assertAll(
            { assertIs<DelegationOutcome.Refused>(outcome, "$outcome") },
            { assertEquals(0, approver.asked, "the hook was not asked") },
            { assertEquals(0, other.signs, "nothing signed") },
            { assertEquals(emptyList(), f.store.delegations(f.person)) },
            { assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), approver, clock), "control: the person's own key signs") },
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
        assertAll(
            { assertFailsWith<IllegalStateException>("a scope not asked for") { f.store.delegate(f.key, f.request(), extraScope, clock) } },
            { assertFailsWith<IllegalStateException>("later than asked") { f.store.delegate(f.key, f.request(), later, clock) } },
            { assertEquals(0, f.key.signs, "nothing signed") },
            { assertEquals(emptyList(), f.store.delegations(f.person), "nothing kept") },
            {
                val granted = assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), narrower, clock)).delegation
                assertEquals(setOf(READ) to NOW + HOUR - MINUTE, granted.scopes to granted.notAfter, "control: the narrower grant is what is signed")
            },
        )
    }

    @Test
    fun forgettingThePersonForgetsItsDelegations() = runTest {
        val f = fixture()
        assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(), Approver.yes(), clock))
        f.store.forget(f.person)
        assertAll(
            { assertEquals(emptyList(), f.store.delegations(f.person)) },
            { assertEquals(emptyList(), open().delegations(f.person)) },
        )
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

    /** The person's key, counting its signatures. */
    private class CountingKey(private val inner: PersonaDeviceKey) : PersonaDeviceKey by inner {
        var signs = 0

        override suspend fun sign(message: ByteArray): ByteArray {
            signs++
            return inner.sign(message)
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
