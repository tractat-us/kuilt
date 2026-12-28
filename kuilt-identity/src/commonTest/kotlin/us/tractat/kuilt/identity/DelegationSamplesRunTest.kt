package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Executes the delegation samples on every target, so the snippet the cookbook quotes verbatim cannot
 * drift from code that runs. The sample reads a delegation it did not sign; this test signs one with
 * the module's internal encoder, then shows the sample another person, a missing scope, a pass and a
 * damaged signature, each of which it must refuse.
 */
class DelegationSamplesRunTest {
    @Test
    fun readDelegationSampleRuns(): TestResult = runTest {
        val device = DeviceKey.generate()
        val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
        val person = Inception.create(device.asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
        val agent = Inception.create(DeviceKey.generate().asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
        val stranger = Inception.create(DeviceKey.generate().asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
        val now = 1_700_000_000_000L
        val later = now + 3_600_000
        val issuer = GrantAuthority.Persona(person, device.id)
        val wire = Delegation.issue(device, issuer, GrantSubject.Persona(agent), setOf(DelegatedScope("board:write")), now, later).wire
        val readOnly = Delegation.issue(device, issuer, GrantSubject.Persona(agent), setOf(DelegatedScope("board:read")), now, later).wire
        val pass = Grant.issue(device, issuer, GrantSubject.Persona(agent), GrantScope.AnyRoomOfIssuer, now, later).wire
        val damaged = wire.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val genuine = sampleReadDelegation(wire, person)
        val forAnotherPerson = sampleReadDelegation(wire, stranger)
        val withoutTheScope = sampleReadDelegation(readOnly, person)
        val asAPass = sampleReadDelegation(pass, person)
        val badSignature = sampleReadDelegation(damaged, person)
        assertAll(
            { assertTrue(genuine, "control: the person's delegation holding board:write") },
            { assertFalse(forAnotherPerson, "another person's agent") },
            { assertFalse(withoutTheScope, "a delegation without the scope") },
            { assertFalse(asAPass, "a pass on the same terms") },
            { assertFalse(badSignature, "one signature byte changed") },
        )
    }

    /**
     * The signing sample, on the real clock it reads: a person who says yes gives the agent bytes the
     * reading sample accepts, and the store keeps them; one who says no gives nothing; the agent asking
     * for no more is renewed without a question; and a request past the ceiling is never put to the person at all.
     */
    @Test
    fun delegateSampleRuns(): TestResult = runTest {
        val personas = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = personas.mint(Random(4258))
        val agent = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(4259)).id
        val now = Clock.System.now().toEpochMilliseconds()
        val origin = object : RequestOrigin {
            override val description: String = "an agent on this machine"
        }

        fun request(notAfter: Long) = DelegationRequest(me.id, agent, setOf(DelegatedScope("board:write")), notAfter, origin)
        val questions = ArrayList<String>()
        val no = sampleDelegate(personas, me, request(now + 3_600_000)) { questions += it; false }
        val yes = sampleDelegate(personas, me, request(now + 3_600_000)) { questions += it; true }
        val keptOnce = personas.delegations(me.id)
        // The same again, less a minute: on the strength of that yes, whatever the person would say now.
        val renewal = sampleDelegate(personas, me, request(now + 3_540_000)) { questions += it; false }
        val tooLong = sampleDelegate(personas, me, request(Grant.NO_EXPIRY)) { questions += it; true }
        val accepted = yes?.let { sampleReadDelegation(it, me.id) } == true
        assertAll(
            { assertTrue(accepted, "the reading sample accepts what the person granted") },
            { assertEquals(listOf(Delegation.decode(assertNotNull(yes))), keptOnce, "and the store keeps it, only it") },
            { assertEquals(Delegation.decode(assertNotNull(renewal)), personas.delegations(me.id).last(), "asking for no more is renewed") },
            { assertNull(no, "the person said no") },
            { assertNull(tooLong, "a delegation with no expiry is refused") },
            { assertEquals(2, questions.size, "the person was asked twice, never about the renewal or the one with no expiry: $questions") },
            { assertEquals("an agent on this machine asks to act for you with [board:write]", questions.first()) },
        )
    }

    /**
     * The verifying sample, as a server shown a token: a person's real delegation to its agent, with each
     * persona's statements beside it, is the person; a key that is not the agent's, or a delegation
     * without the scope, is nobody. A valid one pins the person, so news about it merged by anyone is
     * kept, where before it was not.
     */
    @Test
    fun delegationTrustSampleRuns(): TestResult = runTest {
        val people = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = people.mint(Random(4259))
        val agents = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val agent = agents.mint(Random(4260))
        val now = Clock.System.now().toEpochMilliseconds()
        val origin = object : RequestOrigin {
            override val description: String = "an agent"
        }

        suspend fun delegated(scope: String): ByteArray {
            val request = DelegationRequest(me.id, agent.id, setOf(DelegatedScope(scope)), now + 3_600_000, origin)
            val outcome = people.delegate(me.key, request) { DelegationAnswer(it.scopes, it.notAfter) }
            return assertNotNull(outcome as? DelegationOutcome.Delegated, "rig: the person delegated, was $outcome").delegation.wire
        }
        val personWires = assertNotNull(people.graph(me.id)).statements.map { it.wire }
        val agentWires = assertNotNull(agents.graph(agent.id)).statements.map { it.wire }
        val write = delegated("board:write")
        val readOnly = delegated("board:read")
        val server = PersonaCache.inMemory(bound = 8)
        val personStatements = personWires.mapNotNull(PersonaStatement::decode)

        val unpinned = server.merge(me.id, personStatements, presenterAdmitted = false, now = now)
        val wrongKey = sampleDelegationTrust(server, write, personWires, agentWires, me.key.id, now)
        val withoutTheScope = sampleDelegationTrust(server, readOnly, personWires, agentWires, agent.key.id, now)
        val genuine = sampleDelegationTrust(server, write, personWires, agentWires, agent.key.id, now)
        val pinned = server.merge(me.id, personStatements, presenterAdmitted = false, now = now)
        assertAll(
            { assertEquals(me.id, genuine, "control: the agent's own key, a scope it holds") },
            { assertNull(wrongKey, "the person's key presenting as the agent") },
            { assertNull(withoutTheScope, "a delegation without board:write") },
            { assertNull(unpinned, "rig: before, news of the person was kept nowhere") },
            { assertNotNull(pinned, "after a valid delegation, the person is pinned") },
        )
    }

    /**
     * A long-lived delegation in a token, as bee's server meets it: refused while the server has not
     * heard the person, good once the person's own page carried its list, refused again once the person
     * revoked the agent and the page carried the new list. The agent carrying the list hears no one.
     */
    @Test
    fun aLongLivedDelegationInATokenRuns(): TestResult = runTest {
        val people = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = people.mint(Random(4262))
        val agents = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val agent = agents.mint(Random(4263))
        val origin = object : RequestOrigin {
            override val description: String = "an agent"
        }
        val token = assertNotNull(sampleDelegateUntilRevoked(people, me, agent.id, origin), "the person delegated until revoked")
        val personWires = assertNotNull(people.graph(me.id)).statements.map { it.wire }
        val agentWires = assertNotNull(agents.graph(agent.id)).statements.map { it.wire }
        val server = PersonaCache.inMemory(bound = 8)
        val now = Clock.System.now().toEpochMilliseconds()

        val unheard = sampleDelegationTrust(server, token, personWires, agentWires, agent.key.id, now)
        val agentCarried = sampleHearRevocations(server, people.publishRevocations(me.id, me.key).wire, agent.key.id, personWires, now)
        val stillUnheard = sampleDelegationTrust(server, token, personWires, agentWires, agent.key.id, now)
        val heard = sampleHearRevocations(server, people.publishRevocations(me.id, me.key).wire, me.key.id, personWires, now)
        val good = sampleDelegationTrust(server, token, personWires, agentWires, agent.key.id, now)
        val revoked = sampleHearRevocations(server, samplePublishRevocations(people, me, agent.id), me.key.id, personWires, now)
        val afterRevoking = sampleDelegationTrust(server, token, personWires, agentWires, agent.key.id, now)
        assertAll(
            { assertEquals(Grant.NO_EXPIRY, Delegation.decode(token)?.notAfter, "no expiry") },
            { assertNull(unheard, "refused before the server heard the person") },
            { assertFalse(agentCarried, "the agent's key carrying the list hears no one") },
            { assertNull(stillUnheard, "still refused") },
            { assertTrue(heard, "the person's own key carrying it") },
            { assertEquals(me.id, good, "control: good once heard") },
            { assertTrue(revoked, "the new list, from the person") },
            { assertNull(afterRevoking, "refused once revoked") },
        )
    }

    /**
     * The held-agent samples, as a server with agents of its own to hold: it mints one, the person's page
     * delegates to it, and it may write once the server heard the person, across a restart. It may not
     * once the person revoked it, and neither may an agent with no delegation or one the server forgot.
     */
    @Test
    fun heldAgentSamplesRun(): TestResult = runTest {
        val people = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = people.mint(Random(4264))
        val durable = InMemoryDurableStore()
        val agentKeys = InMemoryDeviceKeyStore()
        val agents = sampleHoldAgents(durable, agentKeys)
        val agent = agents.mint(Random(4265)).id
        val undelegated = agents.mint(Random(4266)).id
        val forgotten = agents.mint(Random(4267)).id
        val origin = object : RequestOrigin {
            override val description: String = "an agent held by this board"
        }
        val token = assertNotNull(sampleDelegateUntilRevoked(people, me, agent, origin), "the person delegated")
        val toForgotten = assertNotNull(sampleDelegateUntilRevoked(people, me, forgotten, origin), "and to another")
        val personWires = assertNotNull(people.graph(me.id)).statements.map { it.wire }
        val server = PersonaCache.inMemory(bound = 8)
        val now = Clock.System.now().toEpochMilliseconds()

        val unheard = sampleHeldAgentMayWrite(agents, server, agent, token, personWires, now)
        val heard = sampleHearRevocations(server, people.publishRevocations(me.id, me.key).wire, me.key.id, personWires, now)
        val good = sampleHeldAgentMayWrite(agents, server, agent, token, personWires, now)
        val withAnothers = sampleHeldAgentMayWrite(agents, server, undelegated, token, personWires, now)
        val beforeForget = sampleHeldAgentMayWrite(agents, server, forgotten, toForgotten, personWires, now)
        agents.forget(forgotten)
        val afterForget = sampleHeldAgentMayWrite(agents, server, forgotten, toForgotten, personWires, now)
        val afterRestart = sampleHeldAgentMayWrite(sampleHoldAgents(durable, agentKeys), server, agent, token, personWires, now)
        sampleHearRevocations(server, samplePublishRevocations(people, me, agent), me.key.id, personWires, now)
        val revoked = sampleHeldAgentMayWrite(agents, server, agent, token, personWires, now)
        assertAll(
            { assertFalse(unheard, "before the server heard the person") },
            { assertTrue(heard, "the person's page showed its list") },
            { assertTrue(good, "control: the agent the person delegated to") },
            { assertFalse(withAnothers, "another held agent, on that delegation") },
            { assertTrue(beforeForget, "control: the second agent, before the server forgot it") },
            { assertFalse(afterForget, "and after") },
            { assertTrue(afterRestart, "the agent and its key survive a restart") },
            { assertFalse(revoked, "once the person revoked it") },
        )
    }

    /**
     * The publishing sample: the bytes it returns are the person's list, signed by its device, naming
     * the agent with a cutoff past now, and the store keeps the cutoff.
     */
    @Test
    fun publishRevocationsSampleRuns(): TestResult = runTest {
        val people = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = people.mint(Random(4260))
        val agent = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(4261)).id
        val before = Clock.System.now().toEpochMilliseconds()
        val wire = samplePublishRevocations(people, me, agent)
        val list = assertNotNull(PublishedRevocations.decode(wire), "the sample returns a list")
        val signed = list.isSignedByIssuer()
        val cutoff = assertNotNull(list.cutoffs[agent], "naming the agent")
        assertAll(
            { assertEquals(GrantAuthority.Persona(me.id, me.key.id), list.issuer, "the person, through this device's key") },
            { assertTrue(signed, "signed") },
            { assertTrue(cutoff > before, "a cutoff past the moment it revoked") },
            { assertEquals(mapOf(agent to cutoff), people.agentCutoffs(me.id), "and the store keeps it") },
        )
    }
}
