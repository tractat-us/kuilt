package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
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
 * A host that holds agent personas for people (personas spec § *The agent's key: two homes*): it mints
 * each agent in a [PersonaStore] and a [DeviceKeyStore] of the agents' own, the person's page delegates
 * to it, and the host acts as it. Real P-256 and real stores throughout.
 *
 * The host is a custodian. It can act as the agent, within the scopes the person gave, and as nobody
 * else: these rows hold it to that. Each refusal sits beside the same delegation's
 * [DelegationVerdict.Valid] in the same run.
 */
class HostHeldAgentTest {
    private val clock = SetClock(NOW)
    private val write = DelegatedScope("board:write")

    /** A person, on a page of its own: the host never sees this store. */
    private inner class Person(val store: PersonaStore, val keys: DeviceKeyStore, val me: StoredPersona) {
        val statements: List<PersonaStatement> get() = assertNotNull(store.graph(me.id)).statements

        suspend fun delegateTo(agent: PersonaId): Delegation {
            val request = DelegationRequest(me.id, agent, setOf(write), Grant.NO_EXPIRY, TheHost)
            val outcome = store.delegateUntilRevoked(me.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
            return assertIs<DelegationOutcome.Delegated>(outcome, "rig: the person delegated").delegation
        }

        suspend fun list(): ByteArray = store.publishRevocations(me.id, me.key, clock).wire
    }

    /** The host: its own personas, the agents it holds, and what it knows of other people. */
    private inner class Host(val agentKeys: DeviceKeyStore = InMemoryDeviceKeyStore()) {
        private val durable = InMemoryDurableStore()
        private val ownKeys = InMemoryDeviceKeyStore()
        val people = PersonaCache.inMemory(bound = 8)

        suspend fun own(): PersonaStore = PersonaStore.open(durable, ownKeys)

        /** Opened afresh at each call, as after a restart. */
        suspend fun agents(): PersonaStore = sampleHoldAgents(durable, agentKeys)

        /** The person's page signs in, proving its key, and shows its list. */
        suspend fun hear(person: Person): HearOutcome {
            people.merge(person.me.id, person.statements, presenterAdmitted = true, now = clock.millis)
            return people.hear(person.list(), GrantPresenter.PersonaKey(person.me.key.id, person.me.id), person.statements)
        }

        suspend fun verify(
            delegation: Delegation,
            person: Person,
            presenting: GrantPresenter.PersonaKey,
            agentStatements: List<PersonaStatement>,
            scopes: Set<DelegatedScope> = setOf(write),
        ): DelegationVerdict = DelegationTrust(people).verify(delegation, presenting, person.statements, agentStatements, scopes, clock.millis)

        /** The host acting as [agent], with the key it holds for it now. */
        suspend fun actAs(agent: PersonaId, delegation: Delegation, person: Person, scopes: Set<DelegatedScope> = setOf(write)): DelegationVerdict {
            val agents = agents()
            val held = assertNotNull(agents.personas().find { it.id == agent }, "rig: the host holds the agent")
            return verify(delegation, person, held.presenting(), assertNotNull(agents.graph(agent)).statements, scopes)
        }
    }

    private suspend fun person(seed: Int): Person {
        val keys = InMemoryDeviceKeyStore()
        val store = PersonaStore.open(InMemoryDurableStore(), keys)
        return Person(store, keys, store.mint(Random(seed)))
    }

    private fun StoredPersona.presenting() = GrantPresenter.PersonaKey(key.id, id)

    @Test
    fun theHostsOwnPersonasAndTheAgentsItHoldsStayApart(): TestResult = runTest {
        val own = InMemoryDeviceKeyStore()
        val agents = InMemoryDeviceKeyStore()
        assertEquals(emptySet(), heldAgentMixes({ own }, { agents }))
    }

    /**
     * The control for every run of [heldAgentMixes], and why the spec rejects holding agents in the
     * host's own key store: a store key of their own does not keep them apart.
     */
    @Test
    fun oneKeyStoreForBothMixesThemInEveryWay(): TestResult = runTest {
        val shared = InMemoryDeviceKeyStore()
        assertEquals(HeldAgentMix.entries.toSet(), heldAgentMixes({ shared }, { shared }))
    }

    @Test
    fun aHeldAgentActsWithinItsPersonsScopesAndNoFurther(): TestResult = runTest {
        val iain = person(1)
        val host = Host()
        val agent = host.agents().mint(Random(2)).id
        val delegation = iain.delegateTo(agent)
        val unheard = host.actAs(agent, delegation, iain)
        val heard = host.hear(iain)
        val acting = host.actAs(agent, delegation, iain)
        val further = host.actAs(agent, delegation, iain, setOf(write, DelegatedScope("board:delete")))
        assertAll(
            { assertEquals(DelegationVerdict.Unrevocable, unheard, "holding the agent's key does not make its person heard") },
            { assertEquals(HearOutcome.Heard, heard) },
            { assertEquals(DelegationVerdict.Valid(iain.me.id, agent, setOf(write)), acting, "control: the scope it was given") },
            { assertEquals(DelegationVerdict.NotDelegated, further, "a scope it was not") },
        )
    }

    /** The host has the agent's key alone, and everything it might try with it in the person's name fails. */
    @Test
    fun theHostHoldsNoKeyOfThePersonsAndCannotActAsThem(): TestResult = runTest {
        val iain = person(3)
        val host = Host()
        val agent = host.agents().mint(Random(4))
        val delegation = iain.delegateTo(agent.id)
        host.hear(iain)
        val control = host.actAs(agent.id, delegation, iain)
        val hostsKeys = host.agentKeys.personaKeyHandles().map { assertNotNull(host.agentKeys.personaKey(it)).id }
        val personsKeys = iain.keys.personaKeyHandles().map { assertNotNull(iain.keys.personaKey(it)).id }

        assertAll(
            { assertEquals(listOf(agent.key.id), hostsKeys, "the agents' key store holds the agent's key, only it") },
            { assertEquals(listOf(iain.me.key.id), personsKeys, "and the person's own store holds theirs, only it") },
        )

        // Widening its own scopes through the store: it does not hold the person.
        val wider = DelegationRequest(iain.me.id, agent.id, setOf(DelegatedScope("board:delete")), NOW + HOUR, TheHost)
        val throughTheStore = assertFailsWith<IllegalArgumentException> {
            host.agents().delegate(agent.key, wider, clock) { DelegationAnswer(it.scopes, it.notAfter) }
        }
        // And around it, in the person's name with the only key it has.
        val forged = Delegation.issue(agent.key, GrantAuthority.Persona(iain.me.id, agent.key.id), GrantSubject.Persona(agent.id), wider.scopes, NOW, NOW + HOUR)
        val forgedSigned = forged.isSignedByIssuer()
        val withTheForgery = host.actAs(agent.id, forged, iain, wider.scopes)
        assertAll(
            { assertIs<DelegationVerdict.Valid>(control, "control: the delegation the person signed") },
            { assertTrue(throughTheStore.message.orEmpty().contains("does not hold"), "${throughTheStore.message}") },
            { assertTrue(forgedSigned, "rig: the forgery's signature is good, so only the signer's standing can refuse it") },
            { assertEquals(DelegationVerdict.SignerNotValid, withTheForgery) },
        )
    }

    /** Agents held side by side are as separate as agents on two machines. */
    @Test
    fun onlyTheKeyHeldForAnAgentPresentsItsDelegation(): TestResult = runTest {
        val iain = person(5)
        val host = Host()
        val agents = host.agents()
        val agent = agents.mint(Random(6))
        val neighbour = agents.mint(Random(7))
        val own = host.own().mint(Random(8))
        val delegation = iain.delegateTo(agent.id)
        host.hear(iain)
        val statements = assertNotNull(agents.graph(agent.id)).statements
        val control = host.verify(delegation, iain, agent.presenting(), statements)
        val asTheNeighbour = host.verify(delegation, iain, neighbour.presenting(), assertNotNull(agents.graph(neighbour.id)).statements)
        val neighbourClaiming = host.verify(delegation, iain, GrantPresenter.PersonaKey(neighbour.key.id, agent.id), statements)
        val hostClaiming = host.verify(delegation, iain, GrantPresenter.PersonaKey(own.key.id, agent.id), statements)
        assertAll(
            { assertIs<DelegationVerdict.Valid>(control, "control: the agent's own key") },
            { assertEquals(DelegationVerdict.WrongSubject, asTheNeighbour, "another held agent, as itself") },
            { assertEquals(DelegationVerdict.WrongSubject, neighbourClaiming, "another held agent's key, as this agent") },
            { assertEquals(DelegationVerdict.WrongSubject, hostClaiming, "the host's own persona's key, as this agent") },
        )
    }

    /** The person ends the agent without the host's help: the host still holds its key, and it is of no use. */
    @Test
    fun revokingAHeldAgentStopsItAndNoOther(): TestResult = runTest {
        val iain = person(9)
        val sam = person(10)
        val host = Host()
        val agent = host.agents().mint(Random(11)).id
        val another = host.agents().mint(Random(12)).id
        val sams = host.agents().mint(Random(13)).id
        val delegation = iain.delegateTo(agent)
        val toAnother = iain.delegateTo(another)
        val fromSam = sam.delegateTo(sams)
        host.hear(iain)
        host.hear(sam)
        val before = host.actAs(agent, delegation, iain)
        clock.millis += 1
        iain.store.revokeAgent(iain.me.id, agent, clock)
        val heard = host.hear(iain)
        val after = host.actAs(agent, delegation, iain)
        val stillHeld = host.agents().personas().map { it.id }.toSet()
        val anotherAfter = host.actAs(another, toAnother, iain)
        val samsAfter = host.actAs(sams, fromSam, sam)
        assertAll(
            { assertIs<DelegationVerdict.Valid>(before, "control: before the revocation") },
            { assertEquals(HearOutcome.Heard, heard) },
            { assertEquals(DelegationVerdict.Revoked, after) },
            { assertEquals(setOf(agent, another, sams), stillHeld, "rig: the host still holds the revoked agent's key") },
            { assertIs<DelegationVerdict.Valid>(anotherAfter, "the person's other agent") },
            { assertIs<DelegationVerdict.Valid>(samsAfter, "another person's agent") },
        )
    }

    private class SetClock(var millis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(millis)
    }

    private object TheHost : RequestOrigin {
        override val description: String = "an agent this host holds"
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val HOUR = 3_600_000L
    }
}
