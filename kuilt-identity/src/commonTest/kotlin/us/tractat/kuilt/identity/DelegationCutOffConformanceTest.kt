package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The cut-off end to end, as an app runs it (personas spec § *Phase 3 slices*, slice 4's conformance
 * row): a person's store signs, revokes and publishes; a verifier's cache hears; [DelegationTrust]
 * judges. Real P-256 and real stores throughout, nothing built by hand.
 *
 * Each row is one refusal beside the same delegation's [DelegationVerdict.Valid] in the same run:
 * a revoked delegation fails, a retired person's delegation fails, and a list the agent shows does
 * not make its person heard. The room carriage of these (slice 5) adds the room's own rows.
 */
class DelegationCutOffConformanceTest {
    private val clock = SetClock(NOW)
    private val write = DelegatedScope("board:write")

    private inner class Run(
        val people: PersonaStore,
        val person: StoredPersona,
        val agents: PersonaStore,
        val agent: StoredPersona,
    ) {
        /** The verifier: a server that admitted the person's page once (bee's login), and nothing else. */
        val cache = PersonaCache.inMemory(bound = 8)
        val trust = DelegationTrust(cache)

        val personStatements: List<PersonaStatement> get() = assertNotNull(people.graph(person.id)).statements
        val agentStatements: List<PersonaStatement> get() = assertNotNull(agents.graph(agent.id)).statements

        suspend fun admitThePerson() {
            assertNotNull(cache.merge(person.id, personStatements, presenterAdmitted = true, now = clock.millis), "rig: the person's page admitted")
        }

        suspend fun untilRevoked(): Delegation {
            val request = DelegationRequest(person.id, agent.id, setOf(write), Grant.NO_EXPIRY, Origin)
            val outcome = people.delegateUntilRevoked(person.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
            return assertIs<DelegationOutcome.Delegated>(outcome, "rig: the person delegated until revoked").delegation
        }

        suspend fun short(): Delegation {
            val request = DelegationRequest(person.id, agent.id, setOf(write), clock.millis + HOUR, Origin)
            val outcome = people.delegate(person.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
            return assertIs<DelegationOutcome.Delegated>(outcome, "rig: the person delegated").delegation
        }

        /** The person's page carries its list: it proved the person's key in this exchange. */
        suspend fun hearFromThePerson(): HearOutcome =
            cache.hear(people.publishRevocations(person.id, person.key, clock).wire, GrantPresenter.PersonaKey(person.key.id, person.id), personStatements)

        /** The agent carries the person's list, proving its own key. */
        suspend fun hearFromTheAgent(): HearOutcome =
            cache.hear(people.publishRevocations(person.id, person.key, clock).wire, GrantPresenter.PersonaKey(agent.key.id, agent.id), personStatements)

        suspend fun verify(delegation: Delegation): DelegationVerdict =
            trust.verify(delegation, GrantPresenter.PersonaKey(agent.key.id, agent.id), personStatements, agentStatements, setOf(write), clock.millis)

        fun valid(): DelegationVerdict = DelegationVerdict.Valid(person.id, agent.id, setOf(write))
    }

    private suspend fun run(seed: Int): Run {
        val people = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val agents = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        return Run(people, people.mint(Random(seed)), agents, agents.mint(Random(seed + 1)))
    }

    @Test
    fun aRevokedDelegationFails() = runTest {
        val r = run(1)
        r.admitThePerson()
        val longLived = r.untilRevoked()
        val short = r.short()
        val heard = r.hearFromThePerson()
        val beforeLong = r.verify(longLived)
        val beforeShort = r.verify(short)
        clock.millis += 1
        r.people.revokeAgent(r.person.id, r.agent.id, clock)
        val heardAgain = r.hearFromThePerson()
        val afterLong = r.verify(longLived)
        val afterShort = r.verify(short)
        clock.millis += 1
        val renewed = r.verify(r.untilRevoked())
        assertAll(
            { assertEquals(HearOutcome.Heard, heard, "rig: the empty list, from the person") },
            { assertEquals(r.valid(), beforeLong, "control: the long-lived delegation, its person heard") },
            { assertEquals(r.valid(), beforeShort, "control: the short one") },
            { assertEquals(HearOutcome.Heard, heardAgain) },
            { assertEquals(DelegationVerdict.Revoked, afterLong, "revoked, long-lived") },
            { assertEquals(DelegationVerdict.Revoked, afterShort, "revoked, short") },
            { assertEquals(r.valid(), renewed, "control: a delegation signed after the cutoff") },
        )
    }

    @Test
    fun aRetiredPersonsDelegationFails() = runTest {
        val r = run(3)
        r.admitThePerson()
        val longLived = r.untilRevoked()
        r.hearFromThePerson()
        val before = r.verify(longLived)
        assertIs<RetirementOutcome.Retired>(r.people.retire(r.person.id, r.person.key), "rig: the person retired")
        // The tombstone reaches the verifier the way the spec carries it: the app brings it, with any device of the person.
        r.cache.merge(r.person.id, assertNotNull(r.people.graph(r.person.id)).statements, presenterAdmitted = false, now = clock.millis)
        val after = r.verify(longLived)
        assertAll(
            { assertEquals(r.valid(), before, "control: before the retirement") },
            { assertEquals(DelegationVerdict.Retired, after) },
        )
    }

    @Test
    fun aListTheAgentShowsDoesNotMakeItsPersonHeard() = runTest {
        val r = run(5)
        r.admitThePerson()
        val longLived = r.untilRevoked()
        val first = r.verify(longLived)
        val byAgent = r.hearFromTheAgent()
        val afterAgent = r.verify(longLived)
        val byPerson = r.hearFromThePerson()
        val afterPerson = r.verify(longLived)
        assertAll(
            { assertEquals(DelegationVerdict.Unrevocable, first, "rig: nothing heard yet") },
            { assertEquals(HearOutcome.Merged, byAgent) },
            { assertEquals(DelegationVerdict.Unrevocable, afterAgent, "the agent's copy of the list") },
            { assertEquals(HearOutcome.Heard, byPerson) },
            { assertEquals(r.valid(), afterPerson, "control: the same list, from the person") },
        )
    }

    @Test
    fun delegateUntilRevokedSignsNoExpiryOnlyThroughTheApprover() = runTest {
        val r = run(7)
        var asked = 0
        val request = DelegationRequest(r.person.id, r.agent.id, setOf(write), Grant.NO_EXPIRY, Origin)
        val declined = r.people.delegateUntilRevoked(r.person.key, request, clock) { asked++; null }
        val notItsKey = r.people.delegateUntilRevoked(r.agent.key, request, clock) { asked++; DelegationAnswer(it.scopes, it.notAfter) }
        val signed = r.people.delegateUntilRevoked(r.person.key, request, clock) { asked++; DelegationAnswer(it.scopes, it.notAfter) }
        val delegation = assertIs<DelegationOutcome.Delegated>(signed).delegation
        val isSigned = delegation.isSignedByIssuer()
        assertAll(
            { assertEquals(DelegationOutcome.Declined, declined, "the approver said no") },
            { assertIs<DelegationOutcome.Refused>(notItsKey, "a key that does not speak for the person, refused before the approver") },
            { assertEquals(2, asked, "asked for the declined and the signed one only") },
            { assertEquals(Grant.NO_EXPIRY, delegation.notAfter) },
            { assertEquals(NOW, delegation.issuedAt) },
            { assertEquals(true, isSigned) },
            { assertEquals(listOf(delegation), r.people.delegations(r.person.id), "kept with the person, only the signed one") },
        )
    }

    @Test
    fun delegateStillRefusesALongLifetime() = runTest {
        // The only way to a long-lived delegation is the separate call.
        val r = run(9)
        val request = DelegationRequest(r.person.id, r.agent.id, setOf(write), Grant.NO_EXPIRY, Origin)
        val viaDelegate = r.people.delegate(r.person.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
        val viaUntilRevoked = r.people.delegateUntilRevoked(r.person.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
        assertAll(
            { assertIs<DelegationOutcome.Refused>(viaDelegate) },
            { assertIs<DelegationOutcome.Delegated>(viaUntilRevoked, "control") },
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
