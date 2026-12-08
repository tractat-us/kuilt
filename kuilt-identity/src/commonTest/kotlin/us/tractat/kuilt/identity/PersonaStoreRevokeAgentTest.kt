package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A person persona's own delegation revocation list (personas spec § *The cut-off*):
 * [PersonaStore.revokeAgent] records a cutoff that voids every delegation the store gave the agent,
 * the store keeps it across a reopen, and [PersonaStore.publishRevocations] signs it, leaving out only
 * the cutoffs no delegation still needs. Real P-256 throughout.
 */
class PersonaStoreRevokeAgentTest {
    private val clock = SetClock(NOW)

    private class Fixture(
        val durable: InMemoryDurableStore,
        val keys: InMemoryDeviceKeyStore,
        val store: PersonaStore,
        val person: StoredPersona,
        val agent: PersonaId,
        val otherAgent: PersonaId,
        val stranger: StoredPersona,
    ) {
        suspend fun reopen(): PersonaStore = PersonaStore.open(durable, keys)

        suspend fun delegate(agent: PersonaId, notAfter: Long, clock: Clock): Delegation {
            val request = DelegationRequest(person.id, agent, setOf(DelegatedScope("board:write")), notAfter, Origin)
            val outcome = store.delegate(person.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
            return assertIs<DelegationOutcome.Delegated>(outcome, "rig: the person delegated").delegation
        }
    }

    private suspend fun fixture(): Fixture {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        val store = PersonaStore.open(durable, keys)
        val person = store.mint(Random(1))
        val agents = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val stranger = agents.mint(Random(3))
        return Fixture(durable, keys, store, person, agents.mint(Random(2)).id, agents.mint(Random(4)).id, stranger)
    }

    @Test
    fun theCutoffVoidsEveryDelegationTheStoreGaveTheAgent() = runTest {
        // Signed this millisecond, and one dated ahead by a clock since set back: a cutoff of now + 1
        // alone would leave the second good.
        val f = fixture()
        val now = f.delegate(f.agent, NOW + HOUR, clock)
        clock.millis = NOW + 10_000
        val ahead = f.delegate(f.agent, NOW + 10_000 + HOUR, clock)
        clock.millis = NOW
        val cutoff = f.store.revokeAgent(f.person.id, f.agent, clock)
        assertAll(
            { assertTrue(now.issuedAt < cutoff, "the one signed this millisecond") },
            { assertTrue(ahead.issuedAt < cutoff, "the one dated ahead of the clock") },
            { assertEquals(NOW + 10_001, cutoff, "a millisecond past the latest") },
            { assertEquals(mapOf(f.agent to cutoff), f.store.agentCutoffs(f.person.id)) },
        )
    }

    @Test
    fun withNoDelegationTheCutoffIsAMillisecondPastNow() = runTest {
        val f = fixture()
        val cutoff = f.store.revokeAgent(f.person.id, f.agent, clock)
        assertEquals(NOW + 1, cutoff)
    }

    @Test
    fun aCutoffOnlyMovesLater() = runTest {
        val f = fixture()
        clock.millis = NOW + HOUR
        val later = f.store.revokeAgent(f.person.id, f.agent, clock)
        clock.millis = NOW
        val again = f.store.revokeAgent(f.person.id, f.agent, clock)
        clock.millis = NOW + 2 * HOUR
        val latest = f.store.revokeAgent(f.person.id, f.agent, clock)
        assertAll(
            { assertEquals(NOW + HOUR + 1, later) },
            { assertEquals(later, again, "a clock set back does not move it earlier") },
            { assertEquals(NOW + 2 * HOUR + 1, latest, "control: a later revocation moves it") },
        )
    }

    @Test
    fun theCutoffsSurviveAReopen() = runTest {
        val f = fixture()
        val a = f.store.revokeAgent(f.person.id, f.agent, clock)
        val b = f.store.revokeAgent(f.person.id, f.otherAgent, clock)
        val reopened = f.reopen()
        assertEquals(mapOf(f.agent to a, f.otherAgent to b), reopened.agentCutoffs(f.person.id))
    }

    @Test
    fun revokeAgentRefusesAPersonNotHeldAndThePersonItself() = runTest {
        val f = fixture()
        val notHeld = assertFailsWith<IllegalArgumentException> { f.store.revokeAgent(f.stranger.id, f.agent, clock) }
        val itself = assertFailsWith<IllegalArgumentException> { f.store.revokeAgent(f.person.id, f.person.id, clock) }
        val cutoffs = f.store.agentCutoffs(f.person.id)
        assertAll(
            { assertTrue(notHeld.message.orEmpty().contains("does not hold")) },
            { assertTrue(itself.message.orEmpty().contains("itself")) },
            { assertEquals(emptyMap(), cutoffs, "nothing was recorded") },
        )
    }

    @Test
    fun thePublishedListIsSignedByTheDeviceAndHoldsTheCutoffs() = runTest {
        val f = fixture()
        val empty = f.store.publishRevocations(f.person.id, f.person.key, clock)
        val cutoff = f.store.revokeAgent(f.person.id, f.agent, clock)
        val list = f.store.publishRevocations(f.person.id, f.person.key, clock)
        val signed = list.isSignedByIssuer()
        assertAll(
            { assertEquals(emptyMap(), empty.cutoffs, "an empty list, before any revocation") },
            { assertEquals(GrantAuthority.Persona(f.person.id, f.person.key.id), list.issuer) },
            { assertEquals(mapOf(f.agent to cutoff), list.cutoffs) },
            { assertTrue(signed, "signed by this device's key") },
            { assertEquals(list, PublishedRevocations.decode(list.wire), "its wire reads back") },
        )
    }

    @Test
    fun aCutoffIsLeftOutOnceEveryDelegationItVoidsHasRunOut() = runTest {
        // Agent: one short delegation, revoked. Other agent: revoked, never delegated here, so another
        // of the person's devices may have, and it stays.
        val f = fixture()
        val short = f.delegate(f.agent, NOW + HOUR, clock)
        f.store.revokeAgent(f.person.id, f.agent, clock)
        f.store.revokeAgent(f.person.id, f.otherAgent, clock)
        val gone = short.notAfter + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        clock.millis = gone - 1
        val justBefore = f.store.publishRevocations(f.person.id, f.person.key, clock).cutoffs.keys
        clock.millis = gone
        val after = f.store.publishRevocations(f.person.id, f.person.key, clock).cutoffs.keys
        assertAll(
            { assertEquals(setOf(f.agent, f.otherAgent), justBefore, "a verifier whose clock runs behind may still honour it") },
            { assertEquals(setOf(f.otherAgent), after, "run out by the skew allowance: nothing it voids still counts") },
            { assertEquals(setOf(f.agent, f.otherAgent), f.store.agentCutoffs(f.person.id).keys, "the store still keeps both") },
        )
    }

    @Test
    fun aDelegationSignedAfterTheCutoffDoesNotKeepItIn() = runTest {
        // The cutoff voids only what was issued before it, so a re-delegation after it is no reason to keep it.
        val f = fixture()
        val first = f.delegate(f.agent, NOW + HOUR, clock)
        f.store.revokeAgent(f.person.id, f.agent, clock)
        clock.millis = NOW + 2
        f.delegate(f.agent, NOW + 2 + 3 * HOUR, clock)
        clock.millis = first.notAfter + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val list = f.store.publishRevocations(f.person.id, f.person.key, clock)
        assertEquals(emptyMap(), list.cutoffs)
    }

    @Test
    fun publishRefusesARetiredPersonAndAKeyThatDoesNotSpeakForIt() = runTest {
        val f = fixture()
        val control = f.store.publishRevocations(f.person.id, f.person.key, clock)
        val notItsKey = assertFailsWith<IllegalStateException> { f.store.publishRevocations(f.person.id, f.stranger.key, clock) }
        val notHeld = assertFailsWith<IllegalArgumentException> { f.store.publishRevocations(f.stranger.id, f.person.key, clock) }
        assertIs<RetirementOutcome.Retired>(f.store.retire(f.person.id, f.person.key), "rig: the person retired")
        val retired = assertFailsWith<IllegalStateException> { f.store.publishRevocations(f.person.id, f.person.key, clock) }
        assertAll(
            { assertNotNull(control, "control: its own key, before it retired") },
            { assertTrue(notItsKey.message.orEmpty().contains("does not speak for")) },
            { assertTrue(notHeld.message.orEmpty().contains("does not hold")) },
            { assertTrue(retired.message.orEmpty().contains("retired")) },
        )
    }

    @Test
    fun aDelegationDatedBeforeTheAgentsCutoffIsNeverSigned() = runTest {
        // Revoked, then asked again in the same millisecond: the store would say Delegated, and every
        // verifier that heard the list would answer Revoked.
        val f = fixture()
        val cutoff = f.store.revokeAgent(f.person.id, f.agent, clock)
        fun request(agent: PersonaId, notAfter: Long) = DelegationRequest(f.person.id, agent, setOf(DelegatedScope("board:write")), notAfter, Origin)
        var asked = 0
        val short = f.store.delegate(f.person.key, request(f.agent, NOW + HOUR), clock) { asked++; DelegationAnswer(it.scopes, it.notAfter) }
        val longLived = f.store.delegateUntilRevoked(f.person.key, request(f.agent, Grant.NO_EXPIRY), clock) { asked++; DelegationAnswer(it.scopes, it.notAfter) }
        val otherAgent = f.store.delegate(f.person.key, request(f.otherAgent, NOW + HOUR), clock) { asked++; DelegationAnswer(it.scopes, it.notAfter) }
        clock.millis = cutoff
        val atTheCutoff = f.store.delegate(f.person.key, request(f.agent, cutoff + HOUR), clock) { asked++; DelegationAnswer(it.scopes, it.notAfter) }
        assertAll(
            { assertEquals(NOW + 1, cutoff, "rig: the cutoff is a millisecond past the clock the delegations read") },
            { assertTrue(assertIs<DelegationOutcome.Refused>(short).reason.contains("revoked"), "a short one: $short") },
            { assertIs<DelegationOutcome.Refused>(longLived, "a long-lived one") },
            { assertIs<DelegationOutcome.Delegated>(otherAgent, "control: another agent, the same millisecond") },
            { assertIs<DelegationOutcome.Delegated>(atTheCutoff, "control: this agent, at the cutoff") },
            { assertEquals(2, asked, "refused before the approver was asked") },
        )
    }

    @Test
    fun aRevocationWhileTheApproverAnswersVoidsTheAnswer() = runTest {
        // The approver can take minutes. A revocation kept meanwhile is read again before anything is kept.
        val f = fixture()
        val request = DelegationRequest(f.person.id, f.agent, setOf(DelegatedScope("board:write")), NOW + HOUR, Origin)
        val revokedMeanwhile = f.store.delegate(f.person.key, request, clock) {
            f.store.revokeAgent(f.person.id, f.agent, clock)
            DelegationAnswer(it.scopes, it.notAfter)
        }
        clock.millis = NOW + 1
        val after = f.store.delegate(f.person.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
        assertAll(
            { assertIs<DelegationOutcome.Refused>(revokedMeanwhile) },
            { assertIs<DelegationOutcome.Delegated>(after, "control: asked again past the cutoff") },
            { assertEquals(listOf(NOW + 1), f.store.delegations(f.person.id).map { it.issuedAt }, "only the control was kept") },
        )
    }

    @Test
    fun aListPastTheBoundIsNeverSigned() = runTest {
        // 377 agents is the most MAX_BYTES holds; one more and no verifier would merge any of it.
        val f = fixture()
        val random = Random(4260)
        repeat(377) { f.store.revokeAgent(f.person.id, PersonaId.of(StatementHash(random.nextBytes(StatementHash.SIZE))), clock) }
        val atTheBound = f.store.publishRevocations(f.person.id, f.person.key, clock)
        f.store.revokeAgent(f.person.id, PersonaId.of(StatementHash(random.nextBytes(StatementHash.SIZE))), clock)
        val past = assertFailsWith<IllegalStateException> { f.store.publishRevocations(f.person.id, f.person.key, clock) }
        assertAll(
            { assertEquals(16_369, atTheBound.wire.size, "rig: 158 bytes and 43 an agent, 377 agents is within the bound") },
            { assertTrue(past.message.orEmpty().contains("past the ${PublishedRevocations.MAX_BYTES}"), "378 is past it: ${past.message}") },
            { assertEquals(377, PublishedRevocations.MAX_AGENTS, "the count the bound holds") },
        )
    }

    private class SetClock(var millis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(millis)
    }

    private object Origin : RequestOrigin {
        override val description: String = "a test"
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val HOUR = 3_600_000L
    }
}
