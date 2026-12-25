@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
    SessionInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.DelegatedScope
import us.tractat.kuilt.identity.Delegation
import us.tractat.kuilt.identity.DelegationAnswer
import us.tractat.kuilt.identity.DelegationOutcome
import us.tractat.kuilt.identity.DelegationRequest
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.RequestOrigin
import us.tractat.kuilt.identity.Retirement
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.retire
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmissionRequest
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * An agent shows a room its person's delegation (#4261, personas spec § *Carrying a delegation into a
 * room*). The host checks it before it decides, its policy is told whom the agent acts for, and the
 * seat records it. A delegation that does not hold refuses nobody: the agent is then a persona acting
 * for nobody, which each refusal test here pairs with the same delegation, or the same agent, holding.
 */
class RoomDelegationTest {
    private val agentPeer = PeerId("agent")
    private val agentAgain = PeerId("agent-again")
    private val ada = PeerId("ada")
    private val write = DelegatedScope("board:write")

    // ── What the policy and the roster are told ───────────────────────────────

    @Test
    fun aGoodDelegationTellsThePolicyAndTheRosterWhomTheAgentActsFor() = runTest {
        val w = world()
        w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
        w.host.knock(agentAgain, w.agent, nonce = 2)
        val told = w.asked.map { it.delegation }
        assertAll(
            { assertEquals(listOf(w.person.id, null), told.map { it?.person }, "the policy hears of the person only beside a delegation") },
            { assertEquals(w.agent.id, told[0]?.agent) },
            { assertEquals(setOf(write), told[0]?.scopes, "and every scope it holds") },
            { assertEquals(w.agent.id, w.host.member(agentPeer)?.persona, "the agent keeps its own name") },
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "beside its person's") },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona, "control: with none shown it is still admitted") },
            { assertNull(w.host.member(agentAgain)?.actingFor) },
        )
        w.host.room.leave()
    }

    @Test
    fun aDelegationThatDoesNotHoldLeavesAPlainPersona() = runTest {
        val w = world()
        val other = persona(51, seed = 5)
        val good = w.delegate()
        val shown = listOf(
            "undecodable" to Shown(byteArrayOf(1, 2, 3), w.person.statements()),
            "to another agent" to Shown(w.delegate(to = other).wire, w.person.statements()),
            "without the person's statements" to Shown(good.wire, emptyList()),
            "long-lived, from a person not heard" to Shown(w.delegateUntilRevoked().wire, w.person.statements()),
            "good" to Shown(good.wire, w.person.statements()),
        )
        val seen = shown.mapIndexed { i, (what, s) ->
            w.host.knock(agentPeer, w.agent, nonce = (i + 1).toByte(), shown = s)
            val member = w.host.member(agentPeer)
            w.host.say(agentPeer, AdmitMessage.Goodbye)
            what to (member?.persona to member?.actingFor)
        }
        assertAll(
            *seen.dropLast(1).map { (what, member) ->
                { assertEquals(w.agent.id to null, member, "$what: admitted as itself, acting for nobody") }
            }.toTypedArray(),
            { assertEquals(w.agent.id to w.person.id, seen.last().second, "control: the good one, in the same room") },
            { assertEquals(emptyList(), w.host.rejectsTo(agentPeer), "nobody was refused") },
        )
        w.host.room.leave()
    }

    @Test
    fun anExpiredDelegationLeavesAPlainPersona() = runTest {
        val w = world()
        val short = w.delegate(notAfter = 2_000)
        w.knock(agentPeer, w.agent, nonce = 1, delegation = short)
        val before = w.host.member(agentPeer)?.actingFor
        w.host.say(agentPeer, AdmitMessage.Goodbye)
        testScheduler.advanceTimeBy(2.seconds)
        testScheduler.runCurrent()
        w.knock(agentPeer, w.agent, nonce = 2, delegation = short)
        assertAll(
            { assertEquals(w.person.id, before, "control: good while it was in date") },
            { assertEquals(w.agent.id, w.host.member(agentPeer)?.persona) },
            { assertNull(w.host.member(agentPeer)?.actingFor) },
        )
        w.host.room.leave()
    }

    /** A device's proof names no persona, so what it shows beside it is nobody's delegation and is not read. */
    @Test
    fun aDeviceShowingADelegationIsAdmittedAsItsDevice() = runTest {
        val w = world()
        val device = fakeKeyStore(61).deviceKey()
        w.host.say(agentPeer, w.host.hello("agent", device.id, 1))
        val proof = w.host.proof(w.host.challengesTo(agentPeer).last(), device, agentPeer)
        w.host.say(agentPeer, AdmitMessage.Proof(proof.statement, delegation = w.delegate().wire, delegationStatements = w.person.statements()))
        assertAll(
            { assertEquals(device.id, w.host.member(agentPeer)?.key, "rig: the device was admitted") },
            { assertNull(w.host.member(agentPeer)?.actingFor) },
            { assertNull(w.asked.single().delegation) },
        )
        w.host.room.leave()
    }

    // ── A revocation ──────────────────────────────────────────────────────────

    /** Ada's own list, shown when she joins, revokes the agent for whoever knocks after. */
    @Test
    fun aListThePersonShowsRevokesTheAgent() = runTest {
        val w = world()
        val delegation = w.delegate()
        w.knock(agentPeer, w.agent, nonce = 1, delegation = delegation)
        w.person.store.revokeAgent(w.person.id, w.agent.id, w.clock)
        w.host.knock(ada, w.person, nonce = 2, shown = Shown(revocations = w.list()))
        w.knock(agentAgain, w.agent, nonce = 3, delegation = delegation)
        assertAll(
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "control: good before Ada came") },
            { assertEquals(w.person.id, w.host.member(ada)?.persona, "rig: Ada was admitted") },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona) },
            { assertNull(w.host.member(agentAgain)?.actingFor, "the same delegation, after") },
        )
        w.host.room.leave()
    }

    /**
     * The revocation reaches the host while its policy decides. The policy's yes was to an agent acting
     * for Ada, so it is asked again about the agent alone, and the seat names nobody.
     */
    @Test
    fun aRevocationHeardWhileThePolicyDecidesAsksItAgain() = runTest {
        var duringFirst: suspend () -> Unit = {}
        val w = world { request -> if (request.delegation != null) duringFirst() }
        // Ada has been here, so the cache holds her, and what it hears of her.
        w.host.knock(ada, w.person, nonce = 1)
        w.asked.clear()
        val delegation = w.delegate()
        w.knock(agentPeer, w.agent, nonce = 2, delegation = delegation)
        val undisturbed = w.asked.map { it.delegation?.person }
        w.asked.clear()
        duringFirst = {
            w.person.store.revokeAgent(w.person.id, w.agent.id, w.clock)
            w.personas.hear(w.list(), null, emptyList())
        }
        w.knock(agentAgain, w.agent, nonce = 3, delegation = delegation)
        assertAll(
            { assertEquals(listOf(w.person.id), undisturbed, "control: undisturbed, the policy is asked once") },
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "control") },
            { assertEquals(listOf(w.person.id, null), w.asked.map { it.delegation?.person }, "asked again, about the agent alone") },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona) },
            { assertNull(w.host.member(agentAgain)?.actingFor) },
        )
        w.host.room.leave()
    }

    /** The delegation runs out while the policy decides, with nothing merged: the clock alone voids it. */
    @Test
    fun aDelegationThatRunsOutWhileThePolicyDecidesAsksItAgain() = runTest {
        var now = 0L
        val w = world(clock = { Instant.fromEpochMilliseconds(now) }) { request -> if (request.delegation != null) now = 500 }
        w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate(notAfter = 400))
        assertAll(
            { assertEquals(listOf(w.person.id, null), w.asked.map { it.delegation?.person }) },
            { assertEquals(w.agent.id, w.host.member(agentPeer)?.persona) },
            { assertNull(w.host.member(agentPeer)?.actingFor) },
        )
        w.host.room.leave()
    }

    // ── Hearing the person ────────────────────────────────────────────────────

    /**
     * A delegation until revoked counts only where the person was heard: her own list, shown on her
     * first visit, when the cache does not hold her yet, is enough. The same list from the agent is not.
     */
    @Test
    fun aLongLivedDelegationCountsOnceThePersonShowedHerList() = runTest {
        val w = world()
        val longLived = w.delegateUntilRevoked()
        suspend fun actingFor(nonce: Byte, revocations: ByteArray? = null): Any? {
            w.host.knock(agentPeer, w.agent, nonce, Shown(longLived.wire, w.person.statements(), revocations))
            return w.host.member(agentPeer)?.actingFor.also { w.host.say(agentPeer, AdmitMessage.Goodbye) }
        }
        val unheard = actingFor(1)
        val agentsCopy = actingFor(2, w.list())
        val afterAgentsCopy = actingFor(3)
        w.host.knock(ada, w.person, nonce = 4, shown = Shown(revocations = w.list()))
        val heard = actingFor(5)
        assertAll(
            { assertNull(unheard) },
            { assertNull(agentsCopy, "the agent carrying her list does not make her heard") },
            { assertNull(afterAgentsCopy) },
            { assertEquals(w.person.id, heard, "her own device carrying it does, on its first visit") },
        )
        w.host.room.leave()
    }

    /** Seating an agent pins its person, so a retirement heard before she ever joined is kept. */
    @Test
    fun aRetirementOfThePersonHeardAfterItsAgentWasSeatedStands() = runTest {
        val w = world()
        val delegation = w.delegate()
        val statements = w.person.statements()
        w.host.knock(agentPeer, w.agent, nonce = 1, shown = Shown(delegation.wire, statements))
        val graph = assertNotNull(w.person.store.graph(w.person.id))
        val retirement = assertIs<PersonaWrite.Written<Retirement>>(graph.retire(w.person.key)).statement
        w.personas.merge(w.person.id, listOf(retirement), presenterAdmitted = false, now = 0)
        w.host.knock(agentAgain, w.agent, nonce = 2, shown = Shown(delegation.wire, statements))
        assertAll(
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "control: good before") },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona) },
            { assertNull(w.host.member(agentAgain)?.actingFor, "the retirement was kept, though the agent left it out") },
        )
        w.host.room.leave()
    }

    // ── A held seat ───────────────────────────────────────────────────────────

    /** A seat held for an agent comes back as it was only to a good delegation from the same person. */
    @Test
    fun aHeldSeatIsRestoredOnlyWithTheDelegationStillGood() = runTest {
        suspend fun TestScope.comeBack(shows: suspend World.(Delegation) -> Delegation?): Pair<World, List<MembershipEvent>> {
            val w = world()
            val first = w.delegate()
            w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
            w.knock(agentPeer, w.agent, nonce = 2, delegation = first)
            assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "rig: seated as Ada's agent")
            w.host.partition(agentPeer, alive = setOf(ada))
            val mark = w.host.events.mark()
            w.knock(agentPeer, w.agent, nonce = 3, delegation = w.shows(first))
            return w to w.host.events.since(mark)
        }
        val (same, sameEvents) = comeBack { it }
        val (renewed, renewedEvents) = comeBack { delegate(notAfter = 7_200_000) }
        val (without, withoutEvents) = comeBack { null }
        fun List<MembershipEvent>.reseated() = any { it is MembershipEvent.Left } && any { it is MembershipEvent.Joined }
        assertAll(
            { assertEquals(same.person.id, same.host.member(agentPeer)?.actingFor, "control: restored with the same delegation") },
            { assertTrue(!sameEvents.reseated(), "$sameEvents") },
            { assertEquals(renewed.person.id, renewed.host.member(agentPeer)?.actingFor, "and with a renewal of it") },
            { assertTrue(!renewedEvents.reseated(), "$renewedEvents") },
            { assertEquals(Liveness.Connected, without.host.member(agentPeer)?.liveness, "without one it is let in afresh") },
            { assertNull(without.host.member(agentPeer)?.actingFor, "and the roster stops naming Ada") },
            { assertTrue(withoutEvents.reseated(), "$withoutEvents") },
            { assertNull(without.asked.last().delegation, "the policy was asked about it as itself") },
        )
        listOf(same, renewed, without).forEach { it.host.room.leave() }
    }

    // ── What a joiner shows ───────────────────────────────────────────────────

    /** Real rooms at both ends: the agent's room shows what its source answers, and the person's her list. */
    @Test
    fun aRoomShowsItsDelegationAndItsPersonsList() = runTest {
        val clock = virtualTimeClock()
        val person = persona(41, seed = 1)
        val agent = persona(42, seed = 2)
        val longLived = delegation(person, agent, Grant.NO_EXPIRY, clock)
        val source = DelegationSource { PresentedDelegation(longLived, person.proof()) }
        val seen = mutableListOf<Member>()
        val loom = InMemoryLoom()
        val host = SeamHostRoomFactory(loom, backgroundScope, clock::now, fakeKeyStore(30), actAs = { ActAs.Device })
            .host(Pattern("p"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        suspend fun visit(device: Int, actAs: ActAs) {
            val room = SeamRoomFactory(loom, backgroundScope, clock::now, fakeKeyStore(device), actAs = { actAs }, deviceId = { "d" })
                .join(InMemoryTag("p"), memberName = "m$device")
            seen += host.roster.first { it.size == 1 }
            room.leave()
            host.roster.first { it.isEmpty() }
        }
        visit(42, ActAs.Persona(agent.stored, agent.store, source))
        visit(41, ActAs.Persona(person.stored, person.store))
        visit(42, ActAs.Persona(agent.stored, agent.store, source))
        visit(42, ActAs.Persona(agent.stored, agent.store))
        visit(42, ActAs.Persona(agent.stored, agent.store) { error("the app's store is broken") })
        // Somebody else's delegation: the room never shows it.
        visit(41, ActAs.Persona(person.stored, person.store, source))
        assertAll(
            { assertEquals(listOf(agent.id, person.id, agent.id, agent.id, agent.id, person.id), seen.map { it.persona }, "every visit is admitted") },
            {
                assertEquals(
                    listOf(null, null, person.id, null, null, null),
                    seen.map { it.actingFor },
                    "good only once Ada's own room showed her list, and only for the agent showing it",
                )
            },
        )
        host.leave()
    }

    /** [sampleJoinActingForAPerson] joins a host running [sampleAdmitAgentsOf], which turns away an agent of nobody. */
    @Test
    fun theSamplesRun() = runTest {
        val clock = virtualTimeClock()
        val ana = persona(41, seed = 1)
        val agent = persona(42, seed = 2)
        val shown = PresentedDelegation(delegation(ana, agent, 3_600_000, clock), ana.proof())
        val policy = sampleAdmitAgentsOf(setOf(ana.id), RejectCode.Unspecified)
        val loom = InMemoryLoom()
        val host = SeamHostRoomFactory(loom, backgroundScope, clock::now, fakeKeyStore(30), actAs = { ActAs.Device })
            .host(Pattern("p"), admission = HostAdmission(policy, RevocationList.inMemory(), fakePersonaCache()))
        val joined = sampleJoinActingForAPerson(loom, backgroundScope, clock::now, fakeKeyStore(42), agent.stored, agent.store, { shown }, InMemoryTag("p"))
        val member = host.roster.first { it.size == 1 }.single()
        val ofNobody = policy.decide(AdmissionRequest(agent.key.id, "Agent", deviceId = null, persona = agent.id))
        assertAll(
            { assertEquals(agent.id to ana.id, member.persona to member.actingFor) },
            { assertIs<AdmissionDecision.Reject>(ofNobody) },
        )
        joined.leave()
        host.leave()
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    /** What stands beside a proof. */
    private class Shown(val delegation: ByteArray? = null, val statements: List<ByteArray> = emptyList(), val revocations: ByteArray? = null)

    private class Holder(val store: PersonaStore, val stored: StoredPersona) {
        val id get() = stored.id
        val key get() = stored.key

        fun proof(): List<PersonaStatement> =
            checkNotNull(store.graph(id)).proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements

        fun statements(): List<ByteArray> = proof().map { it.wire }
    }

    private suspend fun persona(device: Int, seed: Int): Holder {
        val keys = fakeKeyStore(device)
        val store = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
        return Holder(store, store.mint(Random(seed)))
    }

    private suspend fun delegation(from: Holder, to: Holder, notAfter: Long, clock: Clock): Delegation {
        val origin = object : RequestOrigin {
            override val description = "a test"
        }
        val request = DelegationRequest(from.id, to.id, setOf(write), notAfter, origin)
        val outcome = if (notAfter == Grant.NO_EXPIRY) {
            from.store.delegateUntilRevoked(from.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
        } else {
            from.store.delegate(from.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
        }
        return assertIs<DelegationOutcome.Delegated>(outcome).delegation
    }

    /** A host, Ada ([person]) and her [agent], and every request the host's policy was [asked]. */
    private inner class World(
        val host: RawHost,
        val personas: PersonaCache,
        val person: Holder,
        val agent: Holder,
        val asked: MutableList<AdmissionRequest>,
        val clock: Clock,
    ) {
        suspend fun delegate(to: Holder = agent, notAfter: Long = 3_600_000): Delegation = delegation(person, to, notAfter, clock)

        suspend fun delegateUntilRevoked(): Delegation = delegation(person, agent, Grant.NO_EXPIRY, clock)

        /** Ada's published list, as her device signs it now. */
        suspend fun list(): ByteArray = person.store.publishRevocations(person.id, person.key, clock).wire
    }

    private suspend fun World.knock(from: PeerId, who: Holder, nonce: Byte, delegation: Delegation?) =
        host.knock(from, who, nonce, if (delegation == null) Shown() else Shown(delegation.wire, person.statements()))

    private suspend fun TestScope.world(clock: () -> Instant = virtualClock(), deciding: suspend (AdmissionRequest) -> Unit = {}): World {
        val asked = mutableListOf<AdmissionRequest>()
        val policy = AdmissionPolicy { asked += it; deciding(it); AdmissionDecision.Admit(GrantTerms(1.hours)) }
        val personas = fakePersonaCache(64)
        val host = rawHost(joiners = setOf(agentPeer, agentAgain, ada), clock = clock, admission = HostAdmission(policy, RevocationList.inMemory(), personas))
        val hostClock = object : Clock {
            override fun now() = clock()
        }
        return World(host, personas, persona(41, seed = 1), persona(42, seed = 2), asked, hostClock)
    }

    /** One whole exchange: [who] proves its persona from [from], with [shown] beside the proof. */
    private suspend fun RawHost.knock(from: PeerId, who: Holder, nonce: Byte, shown: Shown = Shown()) {
        val before = challengesTo(from).size
        say(from, hello(from.value, who.key.id, nonce))
        assertEquals(before + 1, challengesTo(from).size, "rig: ${from.value}'s Hello drew a challenge")
        val c = challengesTo(from).last()
        val proof = AdmissionProof.signV2(who.key, who.id, c.roomId, c.hostKey, c.hostPersona, KEY_SEAT_HOST.value, from.value, null, c.hostNonce)
        say(from, AdmitMessage.Proof(proof.wire, emptyList(), who.statements(), shown.delegation, shown.statements, shown.revocations))
    }
}
