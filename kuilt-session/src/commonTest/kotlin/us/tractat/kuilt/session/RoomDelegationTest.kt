@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
    SessionInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantBasis
import us.tractat.kuilt.identity.HearOutcome
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.RequestOrigin
import us.tractat.kuilt.identity.Retirement
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.RevocationOutcome
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.retire
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmissionRequest
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.partition.ResumeResult
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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
    private val read = DelegatedScope("board:read")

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
            w.host.sayGoodbye(agentPeer)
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
        w.host.sayGoodbye(agentPeer)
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
            return w.host.member(agentPeer)?.actingFor.also { w.host.sayGoodbye(agentPeer) }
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

    /**
     * The same proven key comes back without what its seat was admitted on, and the policy refuses it.
     * The seat goes all the same: kept, it would heal on the next heartbeat, still naming Ada. The
     * control is a stranger under the same id, refused by the same policy, who evicts nobody.
     */
    @Test
    fun aRefusedAgentWithoutItsDelegationDoesNotKeepItsSeat() = runTest {
        suspend fun TestScope.after(knock: suspend World.() -> Unit): World {
            val w = world(refusing = { it.delegation == null && it.displayName == "agent" })
            w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
            w.knock(agentPeer, w.agent, nonce = 2, delegation = w.delegate())
            assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "rig: seated as Ada's agent")
            w.host.partition(agentPeer, alive = setOf(ada))
            w.knock()
            assertEquals(1, w.host.rejectsTo(agentPeer).size, "rig: the policy refused the knock")
            w.host.ping(agentPeer)
            testScheduler.runCurrent()
            return w
        }
        val itself = after { knock(agentPeer, agent, nonce = 3, delegation = null) }
        val stranger = after { host.knock(agentPeer, persona(51, seed = 5), nonce = 3) }
        assertAll(
            { assertNull(itself.host.member(agentPeer), "the seat is gone, and no heartbeat heals it") },
            { assertEquals(stranger.person.id, stranger.host.member(agentPeer)?.actingFor, "control: a stranger evicts nobody") },
        )
        listOf(itself, stranger).forEach { it.host.room.leave() }
    }

    /** What the policy vetted is the person and the scopes: other scopes from the same person are asked about. */
    @Test
    fun aHeldSeatShownOtherScopesIsAskedAboutAgain() = runTest {
        val w = world()
        w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
        w.knock(agentPeer, w.agent, nonce = 2, delegation = w.delegate(scopes = setOf(read, write)))
        w.host.partition(agentPeer, alive = setOf(ada))
        w.asked.clear()
        w.knock(agentPeer, w.agent, nonce = 3, delegation = w.delegate(scopes = setOf(read)))
        assertAll(
            { assertEquals(listOf<Set<DelegatedScope>?>(setOf(read)), w.asked.map { it.delegation?.scopes }, "asked once, about the narrower one") },
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor) },
        )
        w.host.room.leave()
    }

    /**
     * Seated plain, since its source failed at the first join, an agent that comes back showing a good
     * delegation is asked about, and gains its person. Refused, it keeps the plain seat it was vetted for.
     */
    @Test
    fun aPlainSeatGainsItsPersonOnlyThroughThePolicy() = runTest {
        suspend fun TestScope.gain(refused: Boolean): World {
            val w = world(refusing = { refused && it.delegation != null })
            w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
            w.knock(agentPeer, w.agent, nonce = 2, delegation = null)
            assertEquals(w.agent.id, w.host.member(agentPeer)?.persona, "rig: seated as itself")
            w.host.partition(agentPeer, alive = setOf(ada))
            w.asked.clear()
            w.knock(agentPeer, w.agent, nonce = 3, delegation = w.delegate())
            return w
        }
        val admitted = gain(refused = false)
        val refused = gain(refused = true)
        assertAll(
            { assertEquals(listOf(admitted.person.id), admitted.asked.map { it.delegation?.person }, "the policy is told") },
            { assertEquals(admitted.person.id, admitted.host.member(agentPeer)?.actingFor) },
            { assertEquals(1, refused.host.rejectsTo(agentPeer).size, "refused as that person's agent") },
            { assertEquals(refused.agent.id, refused.host.member(agentPeer)?.persona, "the seat it was vetted for is untouched") },
            { assertNull(refused.host.member(agentPeer)?.actingFor) },
        )
        listOf(admitted, refused).forEach { it.host.room.leave() }
    }

    /**
     * The agent comes back under a new id without its delegation. Its old seat goes too, whatever the policy
     * answers: kept, it would heal on the old id's heartbeat, still naming Ada.
     */
    @Test
    fun aPartitionedSeatUnderAnotherIdGoesWithItsDelegation() = runTest {
        suspend fun TestScope.comeBack(refused: Boolean): World {
            val w = world(refusing = { refused && it.delegation == null && it.displayName == agentAgain.value })
            w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
            w.knock(agentPeer, w.agent, nonce = 2, delegation = w.delegate())
            assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "rig: seated as Ada's agent")
            w.host.partition(agentPeer, alive = setOf(ada))
            w.knock(agentAgain, w.agent, nonce = 3, delegation = null)
            w.host.ping(agentPeer)
            testScheduler.runCurrent()
            return w
        }
        val refused = comeBack(refused = true)
        val admitted = comeBack(refused = false)
        assertAll(
            { assertEquals(1, refused.host.rejectsTo(agentAgain).size, "rig: the policy refused it") },
            { assertNull(refused.host.member(agentPeer), "refused, and the old seat is gone") },
            { assertNull(admitted.host.member(agentPeer), "admitted as itself, and the old seat is gone") },
            { assertEquals(admitted.agent.id, admitted.host.member(agentAgain)?.persona) },
            { assertNull(admitted.host.member(agentAgain)?.actingFor) },
        )
        listOf(refused, admitted).forEach { it.host.room.leave() }
    }

    /** A connected seat of the same key is a member who is here, and a revocation evicts nobody. */
    @Test
    fun aConnectedSeatUnderAnotherIdIsLeftAlone() = runTest {
        val w = world()
        w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
        w.knock(agentAgain, w.agent, nonce = 2, delegation = null)
        assertAll(
            { assertEquals(Liveness.Connected, w.host.member(agentPeer)?.liveness) },
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor) },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona, "beside the one it joined as itself") },
            { assertNull(w.host.member(agentAgain)?.actingFor) },
        )
        w.host.room.leave()
    }

    /**
     * An accepted limit: giving up a seat under another id is best effort. The agent's plain seat comes
     * back, and its window is spent on it. The seat naming Ada drops before the host acts on that answer.
     * The restore must come first and ends the exchange, so the other seat stays until its own window ends.
     * The control drops it before the return.
     */
    @Test
    fun anAcceptedLimitASeatThatDropsWhileAnotherIsRestoredStaysUntilItsWindowEnds() = runTest {
        // The seat naming Ada is read here, before another world moves the shared clock past its window.
        suspend fun TestScope.comeBack(dropsMeanwhile: Boolean): Pair<World, Member?> {
            val w = world()
            w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
            w.knock(agentPeer, w.agent, nonce = 2, delegation = w.delegate())
            w.knock(agentAgain, w.agent, nonce = 3, delegation = null)
            w.host.partition(agentAgain, alive = setOf(ada, agentPeer))
            if (!dropsMeanwhile) w.host.partition(agentPeer, alive = setOf(ada))
            val answer = CompletableDeferred<Unit>()
            w.host.hold.holdAnswer = answer
            w.knock(agentAgain, w.agent, nonce = 4, delegation = null)
            assertEquals(listOf<ResumeResult.HostVerdict>(ResumeResult.Success), w.host.hold.verdicts, "rig: the plain seat's window is spent")
            if (dropsMeanwhile) w.host.partition(agentPeer, alive = setOf(ada))
            answer.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(Liveness.Connected, w.host.member(agentAgain)?.liveness, "rig: the plain seat is restored")
            return w to w.host.member(agentPeer)
        }
        val (before, given) = comeBack(dropsMeanwhile = false)
        val (meanwhile, left) = comeBack(dropsMeanwhile = true)
        meanwhile.host.advanceKeeping(setOf(ada, agentAgain), KEY_SEAT_HEARTBEAT.reconnectWindow)
        assertAll(
            { assertNull(given, "control: dropped before the return, it is given up") },
            { assertIs<Liveness.Partitioned>(left?.liveness, "dropped meanwhile, it is left") },
            { assertEquals(meanwhile.person.id, left?.actingFor, "naming the person the policy vetted it for") },
            { assertNull(meanwhile.host.member(agentAgain)?.actingFor, "and the restored seat names nobody") },
            { assertNull(meanwhile.host.member(agentPeer), "gone when its window ends") },
        )
        listOf(before, meanwhile).forEach { it.host.room.leave() }
    }

    /**
     * An accepted limit, as above: the seat naming Ada drops while the policy decides about the agent's new
     * id. A policy that then throws or runs out ends the exchange with no further look at the seats. The
     * control is a policy that answers, even with a refusal.
     */
    @Test
    fun anAcceptedLimitASeatThatDropsBeforeThePolicyFailsStaysUntilItsWindowEnds() = runTest {
        suspend fun TestScope.dropWhileDeciding(ends: CompletableDeferred<Unit>.() -> Unit): Pair<World, Member?> {
            val policy = CompletableDeferred<Unit>()
            val w = world(refusing = { it.delegation == null }) { if (it.delegation == null && it.displayName == agentAgain.value) policy.await() }
            w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
            w.knock(agentAgain, w.agent, nonce = 2, delegation = null)
            assertEquals(null, w.asked.last().delegation, "rig: the policy is deciding about the agent alone")
            w.host.partition(agentPeer, alive = emptySet())
            policy.ends()
            // Past the challenge's deadline, and well inside the seat's window.
            w.host.advanceKeeping(emptySet(), KEY_SEAT_ADMIT_TIMEOUT)
            return w to w.host.member(agentPeer)
        }
        val (answered, given) = dropWhileDeciding { complete(Unit) }
        val (threw, leftByThrow) = dropWhileDeciding { completeExceptionally(IllegalStateException("the policy is broken")) }
        val (ranOut, leftByTimeout) = dropWhileDeciding { }
        val left = listOf(leftByThrow, leftByTimeout)
        listOf(threw, ranOut).forEach { it.host.advanceKeeping(emptySet(), KEY_SEAT_HEARTBEAT.reconnectWindow) }
        assertAll(
            { assertNull(given, "control: once the policy answers, it is given up") },
            { assertEquals(listOf<RejectCode>(RejectCode.Unspecified), answered.host.rejectsTo(agentAgain).map { it.code }, "control: refused") },
            { assertEquals(listOf<RejectCode>(RejectCode.AdmissionPolicyFailed), threw.host.rejectsTo(agentAgain).map { it.code }, "rig: it threw") },
            { assertEquals(emptyList(), ranOut.host.rejectsTo(agentAgain), "rig: it ran out") },
            { left.forEach { assertIs<Liveness.Partitioned>(it?.liveness, "left partitioned") } },
            { assertEquals(listOf<PersonaId?>(threw.person.id, ranOut.person.id), left.map { it?.actingFor }, "naming the person the policy vetted it for") },
            { listOf(threw, ranOut).forEach { assertNull(it.host.member(agentAgain), "the new id is not seated") } },
            { listOf(threw, ranOut).forEach { assertNull(it.host.member(agentPeer), "gone when its window ends") } },
        )
        listOf(answered, threw, ranOut).forEach { it.host.room.leave() }
    }

    /** A seat taken over under a new id keeps naming the person, and so does the pass it is issued. */
    @Test
    fun aTakeoverKeepsTheDelegationOnTheSeatAndThePass() = runTest {
        val w = world()
        val delegation = w.delegate()
        w.host.admit(ada, fakeKeyStore(71).deviceKey(), nonce = 1)
        w.knock(agentPeer, w.agent, nonce = 2, delegation = delegation)
        w.host.partition(agentPeer, alive = setOf(ada))
        w.asked.clear()
        w.knock(agentAgain, w.agent, nonce = 3, delegation = delegation)
        val pass = w.host.passesTo(agentAgain).last()
        assertAll(
            { assertNull(w.host.member(agentPeer), "rig: the old seat was taken over") },
            { assertEquals(emptyList(), w.asked, "rig: unasked, as a restore is") },
            { assertEquals(w.person.id, w.host.member(agentAgain)?.actingFor) },
            { assertEquals(GrantBasis(w.person.id, setOf(write)), pass.basis) },
        )
        w.host.room.leave()
    }

    // ── A return on a pass ────────────────────────────────────────────────────

    /**
     * A pass lets an agent back unasked only as whom the policy vetted. Bob, whom the policy refuses,
     * never reaches the roster on a pass given to Ada's agent, and nor do other scopes from Ada go
     * unasked. The control is the same delegation, let back unasked.
     */
    @Test
    fun aPassSeatsAnAgentOnlyAsThePersonThePolicyVetted() = runTest {
        val bob = persona(43, seed = 3)
        suspend fun TestScope.comeBack(signedBy: Holder?, scopes: Set<DelegatedScope>): World {
            val w = world(refusing = { it.delegation?.person == bob.id })
            w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
            val pass = w.host.passesTo(agentPeer).last()
            w.host.sayGoodbye(agentPeer)
            assertNull(w.host.member(agentPeer), "rig: it left")
            w.asked.clear()
            val from = signedBy ?: w.person
            w.knock(agentPeer, w.agent, nonce = 2, delegation(from, w.agent, 3_600_000, w.clock, scopes), from, listOf(pass))
            return w
        }
        val same = comeBack(null, setOf(write))
        val bobs = comeBack(bob, setOf(write))
        val wider = comeBack(null, setOf(read, write))
        assertAll(
            { assertEquals(emptyList(), same.asked, "control: the pass answers for what was vetted") },
            { assertEquals(same.person.id, same.host.member(agentPeer)?.actingFor, "control") },
            { assertEquals(listOf(bob.id), bobs.asked.map { it.delegation?.person }, "the policy is asked about Bob") },
            { assertNull(bobs.host.member(agentPeer), "and its refusal stands") },
            { assertEquals(listOf<Set<DelegatedScope>?>(setOf(read, write)), wider.asked.map { it.delegation?.scopes }) },
        )
        listOf(same, bobs, wider).forEach { it.host.room.leave() }
    }

    /**
     * Ruled 2026-12-24 (#4261): an agent let in on a delegation comes back on its pass only beside a good
     * one from the same person. Revoked, and coming back every 40 minutes on an hour's readmit, it would
     * otherwise be let in for ever, each return drawing a fresh pass. The control is never revoked.
     */
    @Test
    fun aRevokedAgentDoesNotComeBackOnItsPass() = runTest {
        suspend fun TestScope.returns(revoked: Boolean): Pair<World, List<Boolean>> {
            val w = world(refusing = { it.delegation == null })
            val delegation = w.delegate(notAfter = 4.hours.inWholeMilliseconds)
            w.knock(agentPeer, w.agent, nonce = 1, delegation = delegation)
            assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "rig: seated as Ada's agent")
            if (revoked) {
                w.person.store.revokeAgent(w.person.id, w.agent.id, w.clock)
                assertEquals(HearOutcome.Merged, w.personas.hear(w.list(), null, emptyList()), "rig: the host heard")
            }
            w.asked.clear()
            val seated = (2..5).map { nonce ->
                w.host.sayGoodbye(agentPeer)
                testScheduler.advanceTimeBy(40.minutes)
                testScheduler.runCurrent()
                w.knock(agentPeer, w.agent, nonce.toByte(), delegation, grants = listOf(w.host.passesTo(agentPeer).last()))
                w.host.member(agentPeer) != null
            }
            return w to seated
        }
        val (kept, keptSeated) = returns(revoked = false)
        val (revoked, revokedSeated) = returns(revoked = true)
        assertAll(
            { assertEquals(List(4) { true }, keptSeated, "control: never revoked, it returns every time") },
            { assertEquals(emptyList(), kept.asked, "control: and unasked") },
            { assertEquals(List(4) { false }, revokedSeated, "revoked, it is never let back in") },
            { assertEquals(4, revoked.asked.size, "the policy was asked each time") },
        )
        listOf(kept, revoked).forEach { it.host.room.leave() }
    }

    /**
     * The pass itself says it was given for Ada's agent, so a host that restarted, and remembers no
     * departure, still wants her delegation beside it: the seating pass, and one renewed since. The
     * controls are the same passes beside it, and a pass given to the agent as itself.
     */
    @Test
    fun aRestartedHostKnowsThePassWasGivenOnADelegation() = runTest {
        val before = world(readmitFor = 4.seconds)
        before.knock(agentPeer, before.agent, nonce = 1, delegation = before.delegate())
        before.host.advanceKeeping(setOf(agentPeer), 2.seconds)
        val (first, renewed) = before.host.passesTo(agentPeer)
        before.knock(agentAgain, before.agent, nonce = 2, delegation = null)
        val plain = before.host.passesTo(agentAgain).last()
        before.host.room.leave()
        suspend fun TestScope.askedAfterRestart(pass: Grant, shows: suspend World.() -> Delegation?): List<PersonaId?> {
            // Its key and its persona cache are durable; everything else is new.
            val w = world(personas = before.personas)
            w.knock(agentPeer, w.agent, nonce = 1, delegation = w.shows(), grants = listOf(pass))
            assertNotNull(w.host.member(agentPeer), "rig: this policy admits everyone")
            w.host.room.leave()
            return w.asked.map { it.delegation?.person }
        }
        val alone = listOf(first, renewed).map { askedAfterRestart(it) { null } }
        val beside = listOf(first, renewed).map { askedAfterRestart(it) { delegate() } }
        val plainAlone = askedAfterRestart(plain) { null }
        val plainBeside = askedAfterRestart(plain) { delegate() }
        assertAll(
            { assertTrue(renewed.issuedAt > first.issuedAt, "rig: a renewal, not the seating pass again") },
            { assertEquals(List(2) { listOf<PersonaId?>(null) }, alone, "neither pass is good alone") },
            { assertEquals(List(2) { emptyList<PersonaId?>() }, beside, "control: both are, beside her delegation") },
            { assertEquals(emptyList(), plainAlone, "control: a pass given to the agent as itself needs none") },
            { assertEquals(listOf<PersonaId?>(before.person.id), plainBeside, "and names nobody unasked") },
        )
    }

    /** The host's own record of the pass it signed last is held to the same rule as a pass presented. */
    @Test
    fun theHostsRecordOfAPassNeedsTheDelegationToo() = runTest {
        suspend fun TestScope.asked(shows: suspend World.() -> Delegation?): List<PersonaId?> {
            val w = world()
            w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
            w.host.sayGoodbye(agentPeer)
            w.asked.clear()
            w.knock(agentPeer, w.agent, nonce = 2, delegation = w.shows())
            w.host.room.leave()
            return w.asked.map { it.delegation?.person }
        }
        val without = asked { null }
        val with = asked { delegate() }
        assertAll(
            { assertEquals(listOf<PersonaId?>(null), without) },
            { assertEquals(emptyList(), with, "control: back on the record beside it") },
        )
    }

    /** Revoked after its pass was checked and before it is seated, the agent is not let in on the pass. */
    @Test
    fun aRevocationBetweenThePassCheckAndTheSeatStopsTheReturn() = runTest {
        suspend fun TestScope.comeBack(revoked: Boolean): Pair<World, Int> {
            val w = world(refusing = { it.delegation == null })
            val delegation = w.delegate()
            w.knock(agentPeer, w.agent, nonce = 1, delegation = delegation)
            val pass = w.host.passesTo(agentPeer).last()
            w.host.sayGoodbye(agentPeer)
            w.asked.clear()
            var pins = 0
            assertIs<SeamRoom>(w.host.room).seatSettledForTest = { outcome ->
                if (outcome == "Pin") {
                    pins++
                    if (revoked) {
                        w.person.store.revokeAgent(w.person.id, w.agent.id, w.clock)
                        assertEquals(HearOutcome.Merged, w.personas.hear(w.list(), null, emptyList()), "rig: the host heard")
                    }
                }
            }
            w.knock(agentPeer, w.agent, nonce = 2, delegation, grants = listOf(pass))
            return w to pins
        }
        val (kept, keptPins) = comeBack(revoked = false)
        val (stopped, stoppedPins) = comeBack(revoked = true)
        assertAll(
            { assertEquals(1 to 1, keptPins to stoppedPins, "rig: each return reached the pin") },
            { assertEquals(emptyList(), kept.asked, "control: undisturbed, the pass lets it in unasked") },
            { assertEquals(kept.person.id, kept.host.member(agentPeer)?.actingFor, "control") },
            { assertEquals(listOf<PersonaId?>(null), stopped.asked.map { it.delegation?.person }, "the policy is asked about the agent alone") },
            { assertNull(stopped.host.member(agentPeer), "and its refusal stands") },
        )
        listOf(kept, stopped).forEach { it.host.room.leave() }
    }

    // ── A list heard before the person is held ────────────────────────────────

    /**
     * Ada's own device shows a list that revokes the agent, and is refused, while the policy decides about
     * the agent: the host held nobody then, so the list had nowhere to go (#4458). The control shows no list.
     */
    @Test
    fun aListHeardWhileThePolicyDecidesCountsThoughItsPersonWasRefused() = runTest {
        suspend fun TestScope.seated(revoked: Boolean): World {
            val h = asking()
            val w = h.w
            if (revoked) w.person.store.revokeAgent(w.person.id, w.agent.id, w.clock)
            w.host.knock(ada, w.person, nonce = 2, shown = Shown(revocations = w.list()))
            assertEquals(1, w.host.rejectsTo(ada).size, "rig: Ada's device was refused")
            assertNull(w.personas.graph(w.person.id), "rig: and the host holds nobody")
            w.asked.clear()
            h.answer(this)
            return w
        }
        val kept = seated(revoked = false)
        val revoked = seated(revoked = true)
        assertAll(
            { assertEquals(kept.person.id, kept.host.member(agentPeer)?.actingFor, "control: a list that names nobody costs it nothing") },
            { assertEquals(emptyList(), kept.asked, "control: and the policy is not asked again") },
            { assertEquals(revoked.agent.id, revoked.host.member(agentPeer)?.persona) },
            { assertNull(revoked.host.member(agentPeer)?.actingFor, "revoked before it was seated") },
            { assertEquals(listOf<PersonaId?>(null), revoked.asked.map { it.delegation?.person }, "the policy is asked again, about the agent alone") },
        )
        listOf(kept, revoked).forEach { it.host.room.leave() }
    }

    /**
     * Ada's laptop shows its own list. Neither the agent nor the pinned entry knows the laptop, so the list
     * counts only with the statements it came with.
     */
    @Test
    fun anEarlyListFromAnotherDeviceOfThePersonCounts() = runTest {
        val h = asking()
        val laptop = h.w.laptop()
        laptop.store.revokeAgent(h.w.person.id, h.w.agent.id, h.w.clock)
        h.w.host.knock(ada, laptop, nonce = 2, shown = Shown(revocations = h.w.list(laptop)))
        val kept = h.w.kept()
        h.answer(this)
        assertAll(
            { assertEquals(1, kept, "rig: kept") },
            { assertEquals(1, h.w.host.rejectsTo(ada).size, "rig: the laptop was refused") },
            { assertEquals(h.w.agent.id, h.w.host.member(agentPeer)?.persona) },
            { assertNull(h.w.host.member(agentPeer)?.actingFor) },
        )
        h.w.host.room.leave()
    }

    /** The policy refuses the agent, so its person is never pinned: the list goes, and buys the person nothing. */
    @Test
    fun anEarlyListPinsNobodyAndGoesWhenThePolicyRefuses() = runTest {
        val h = asking(refusing = { true })
        h.w.host.knock(ada, h.w.person, nonce = 2, shown = Shown(revocations = h.w.list()))
        val whileDeciding = h.w.kept() to h.w.personas.graph(h.w.person.id)
        h.answer(this)
        assertAll(
            { assertEquals(1 to null, whileDeciding, "kept beside the exchange, and the cache holds nobody for it") },
            { assertEquals(1, h.w.host.rejectsTo(agentPeer).size, "rig: the agent was refused") },
            { assertNull(h.w.personas.graph(h.w.person.id)) },
            { assertEquals(0, h.w.kept(), "gone with the exchange") },
        )
        h.w.host.room.leave()
    }

    /** What is not verifiably the person's own, from the person's own device, is not kept. Each would fill memory or lie. */
    @Test
    fun onlyThePersonsOwnListFromTheirOwnDeviceIsKept() = runTest {
        val h = asking()
        val bob = persona(51, seed = 5)
        val bobs = h.w.list(bob)
        val genuine = h.w.list()
        val forged = genuine.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        var nonce: Byte = 2
        suspend fun keptAfter(who: Holder, list: ByteArray): Int {
            h.w.host.knock(ada, who, nonce++, Shown(revocations = list))
            return h.w.kept()
        }
        val kept = listOf(
            "Bob's own list, whom nobody awaits" to keptAfter(bob, bobs),
            "Bob's list, shown by Ada" to keptAfter(h.w.person, bobs),
            "Ada's list, shown by Bob" to keptAfter(bob, genuine),
            "Ada's list, its signature changed" to keptAfter(h.w.person, forged),
            "no list at all" to keptAfter(h.w.person, byteArrayOf(1, 2, 3)),
            "Ada's own" to keptAfter(h.w.person, genuine),
        )
        assertAll(
            *kept.dropLast(1).map { (what, count) -> { assertEquals(0, count, what) } }.toTypedArray(),
            { assertEquals(1, kept.last().second, "control: ${kept.last().first}") },
        )
        h.answer(this)
        h.w.host.room.leave()
    }

    /**
     * A replayed list counts for its cutoffs alone: its device was refused, so Ada is not heard, and a
     * delegation until revoked still names nobody. The control is the same list from a device let in.
     */
    @Test
    fun anEarlyListDoesNotMakeItsPersonHeard() = runTest {
        suspend fun TestScope.longLivedAfter(letIn: Boolean): World {
            val h = asking()
            h.w.host.knock(ada, h.w.person, nonce = 2, shown = Shown(revocations = h.w.list()))
            assertEquals(1, h.w.kept(), "rig: kept")
            h.answer(this)
            assertEquals(h.w.person.id, h.w.host.member(agentPeer)?.actingFor, "rig: the person is pinned")
            if (letIn) h.w.host.knock(ada, h.w.person, nonce = 3, shown = Shown(revocations = h.w.list()))
            h.w.knock(agentAgain, h.w.agent, nonce = 4, delegation = h.w.delegateUntilRevoked())
            return h.w
        }
        val replayed = longLivedAfter(letIn = false)
        val heard = longLivedAfter(letIn = true)
        assertAll(
            { assertEquals(replayed.agent.id, replayed.host.member(agentAgain)?.persona) },
            { assertNull(replayed.host.member(agentAgain)?.actingFor) },
            { assertEquals(heard.person.id, heard.host.member(agentAgain)?.actingFor, "control: heard from her own device since") },
        )
        listOf(replayed, heard).forEach { it.host.room.leave() }
    }

    /**
     * The agent is pinned and seated while the host is still checking the list. Too late for that seat, and
     * not lost: the person is held by then, so the list counts at the agent's next knock.
     */
    @Test
    fun aListStillBeingCheckedWhenTheAgentIsSeatedIsNotLost() = runTest {
        val checked = CompletableDeferred<Unit>()
        var checks = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { operation ->
            if (operation is FakeKeyOperation.Verify && "kuilt/revocations" in operation.message.decodeToString()) {
                checks++
                checked.await()
            }
        }
        val h = asking(store = fakeKeyStore(HOST_DEVICE, scheme))
        h.w.person.store.revokeAgent(h.w.person.id, h.w.agent.id, h.w.clock)
        h.w.host.knock(ada, h.w.person, nonce = 2, shown = Shown(revocations = h.w.list()))
        h.answer(this)
        val seated = h.w.host.member(agentPeer)?.actingFor
        checked.complete(Unit)
        testScheduler.runCurrent()
        h.w.knock(agentAgain, h.w.agent, nonce = 3, delegation = h.delegation)
        assertAll(
            { assertEquals(1, checks, "rig: the check was held") },
            { assertEquals(h.w.person.id, seated, "rig: the agent was seated meanwhile") },
            { assertEquals(h.w.agent.id, h.w.host.member(agentAgain)?.persona) },
            { assertNull(h.w.host.member(agentAgain)?.actingFor) },
        )
        h.w.host.room.leave()
    }

    /** A host that cannot check a list keeps none, and still decides about the device that showed it. */
    @Test
    fun aListTheHostCannotCheckCostsItsDeviceNothing() = runTest {
        var failed = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { operation ->
            if (operation is FakeKeyOperation.Verify && "kuilt/revocations" in operation.message.decodeToString()) {
                failed++
                error("the provider cannot run")
            }
        }
        val h = asking(store = fakeKeyStore(HOST_DEVICE, scheme), refusing = { false })
        h.w.host.knock(ada, h.w.person, nonce = 2, shown = Shown(revocations = h.w.list()))
        assertAll(
            { assertEquals(1, failed, "rig: the check threw") },
            { assertEquals(0, h.w.kept()) },
            { assertEquals(h.w.person.id, h.w.host.member(ada)?.persona, "let in all the same") },
        )
        h.answer(this)
        h.w.host.room.leave()
    }

    /** A host whose cache cannot merge a list goes on as if none was shown: its device is seated all the same. */
    @Test
    fun aListTheHostCannotMergeCostsItsDeviceNothing() = runTest {
        var failed = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { operation ->
            if (operation is FakeKeyOperation.Verify && "kuilt/revocations" in operation.message.decodeToString()) {
                failed++
                error("the provider cannot run")
            }
        }
        val w = world(personas = PersonaCache.inMemory(64, scheme))
        w.host.knock(ada, w.person, nonce = 1, shown = Shown(revocations = w.list()))
        assertAll(
            { assertEquals(1, failed, "rig: the merge threw") },
            { assertEquals(w.person.id, w.host.member(ada)?.persona, "let in all the same") },
        )
        w.host.room.leave()
    }

    /** Ada's device shows her retirement, and is refused, while the policy decides about her agent (#4489). */
    @Test
    fun aRetirementHeardWhileThePolicyDecidesCounts() = runTest {
        val h = asking()
        val retirement = h.w.retirement()
        h.w.host.knock(ada, h.w.person, nonce = 2, own = h.w.person.statements() + retirement.wire)
        assertEquals(1, h.w.host.rejectsTo(ada).size, "rig: a retired persona is refused")
        h.answer(this)
        h.assertSeatedAsItself()
        h.w.host.room.leave()
    }

    /**
     * Ada's laptop signed the delegation. Her phone shows that it revoked the laptop, and is refused, while
     * the policy decides about her agent (#4489). The control shows the phone's statements from before.
     */
    @Test
    fun aRevocationOfTheSigningDeviceHeardWhileThePolicyDecidesCounts() = runTest {
        suspend fun TestScope.seated(revoked: Boolean): Asking {
            lateinit var laptop: Holder
            val h = asking(signedBy = { laptop().also { laptop = it } })
            val before = h.w.person.graphWires()
            assertIs<RevocationOutcome.Revoked>(h.w.person.store.revoke(h.w.person.id, h.w.person.key, laptop.key.id))
            h.w.host.knock(ada, h.w.person, nonce = 2, own = if (revoked) h.w.person.graphWires() else before)
            assertEquals(1, h.w.host.rejectsTo(ada).size, "rig: the phone was refused")
            h.answer(this)
            return h
        }
        val kept = seated(revoked = false)
        val revoked = seated(revoked = true)
        assertEquals(kept.w.person.id, kept.w.host.member(agentPeer)?.actingFor, "control: the laptop's word is good")
        revoked.assertSeatedAsItself()
        listOf(kept, revoked).forEach { it.w.host.room.leave() }
    }

    /**
     * Only news about the person, signed by the person, is kept, and nothing for a person nobody awaits. Any
     * device may carry it. None of it pins anyone, and it goes when the policy refuses the agent.
     */
    @Test
    fun onlyThePersonsOwnStandingNewsIsKept() = runTest {
        val h = asking(refusing = { true })
        val w = h.w
        val bob = persona(51, seed = 5)
        w.laptop()
        val plain = w.person.graphWires()
        val retirement = w.retirement().wire
        val bobs = assertIs<PersonaWrite.Written<Retirement>>(assertNotNull(bob.store.graph(bob.id)).retire(bob.key)).statement.wire
        val forged = retirement.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        var nonce: Byte = 2
        suspend fun keptAfter(who: Holder, own: List<ByteArray>, signing: Holder = who): Int {
            w.host.knock(ada, who, nonce++, own = own, signing = signing)
            return w.kept()
        }
        val kept = listOf(
            "statements with no news in them" to keptAfter(w.person, plain),
            "her retirement, its signature changed" to keptAfter(w.person, plain + forged),
            "Bob's retirement beside her statements" to keptAfter(w.person, plain + bobs),
            "Bob's own, whom nobody awaits" to keptAfter(bob, bob.statements() + bobs),
            "her retirement, shown by Bob's device in her name" to keptAfter(w.person, plain + retirement, signing = bob),
            "the same again" to keptAfter(w.person, plain + retirement),
        )
        val heldMeanwhile = w.personas.graph(w.person.id)
        h.answer(this)
        assertAll(
            *kept.take(4).map { (what, count) -> { assertEquals(0, count, what) } }.toTypedArray(),
            *kept.drop(4).map { (what, count) -> { assertEquals(2, count, "$what: kept once, with the laptop's endorsement it names") } }.toTypedArray(),
            { assertEquals(kept.size, w.host.rejectsTo(ada).size, "rig: each was refused") },
            { assertNull(heldMeanwhile, "the cache holds nobody for it") },
            { assertEquals(1, w.host.rejectsTo(agentPeer).size, "rig: the agent was refused") },
            { assertNull(w.personas.graph(w.person.id), "and nobody after") },
            { assertEquals(0, w.kept(), "gone with the exchange") },
        )
        w.host.room.leave()
    }

    /** The agent is seated while the host is still checking the news: too late for that seat, and not lost. */
    @Test
    fun newsStillBeingCheckedWhenTheAgentIsSeatedIsNotLost() = runTest {
        val checked = CompletableDeferred<Unit>()
        val news = NewsCheck { checked.await() }
        val h = asking(store = fakeKeyStore(HOST_DEVICE, news.scheme))
        val retirement = h.w.retirement().also { news.watched = it }
        h.w.host.knock(ada, h.w.person, nonce = 2, own = h.w.person.statements() + retirement.wire)
        h.answer(this)
        val seated = h.w.host.member(agentPeer)?.actingFor
        checked.complete(Unit)
        testScheduler.runCurrent()
        h.w.knock(agentAgain, h.w.agent, nonce = 3, delegation = h.delegation)
        assertAll(
            { assertTrue(news.reached > 0, "rig: the check was held") },
            { assertEquals(h.w.person.id, seated, "rig: the agent was seated meanwhile") },
            { assertEquals(h.w.agent.id, h.w.host.member(agentAgain)?.persona) },
            { assertNull(h.w.host.member(agentAgain)?.actingFor) },
        )
        h.w.host.room.leave()
    }

    /** News the host cannot check is not kept, and the host goes on deciding about the agent. */
    @Test
    fun newsTheHostCannotCheckIsNotKept() = runTest {
        val news = NewsCheck { error("the provider cannot run") }
        val h = asking(store = fakeKeyStore(HOST_DEVICE, news.scheme))
        val retirement = h.w.retirement().also { news.watched = it }
        h.w.host.knock(ada, h.w.person, nonce = 2, own = h.w.person.statements() + retirement.wire)
        val kept = h.w.kept()
        h.answer(this)
        assertAll(
            { assertTrue(news.reached > 0, "rig: the check threw") },
            { assertEquals(0, kept) },
            { assertEquals(h.w.person.id, h.w.host.member(agentPeer)?.actingFor) },
        )
        h.w.host.room.leave()
    }

    // ── The pin, and a host that fails ────────────────────────────────────────

    /** Anyone can make up a person and sign for it, so one the policy refuses never enters the host's cache. */
    @Test
    fun aRefusedAgentsPersonIsNotPinned() = runTest {
        val refused = world(refusing = { true })
        val admitted = world()
        listOf(refused, admitted).forEach { it.knock(agentPeer, it.agent, nonce = 1, delegation = it.delegate()) }
        assertAll(
            { assertEquals(listOf<PersonaId?>(refused.person.id), refused.asked.map { it.delegation?.person }, "rig: refused as her agent") },
            { assertNull(refused.personas.graph(refused.person.id)) },
            { assertNotNull(admitted.personas.graph(admitted.person.id), "control: pinned once admitted"); Unit },
        )
        listOf(refused, admitted).forEach { it.host.room.leave() }
    }

    /** The person is pinned before the seat, so a revocation heard while the Welcomes go out is kept. */
    @Test
    fun aRevocationHeardAsTheAgentIsSeatedIsKept() = runTest {
        val w = world()
        val delegation = w.delegate()
        var heard: HearOutcome? = null
        assertIs<SeamRoom>(w.host.room).seatSettledForTest = { outcome ->
            if (outcome == "Admitted" && heard == null) {
                w.person.store.revokeAgent(w.person.id, w.agent.id, w.clock)
                heard = w.personas.hear(w.list(), null, w.person.proof())
            }
        }
        w.knock(agentPeer, w.agent, nonce = 1, delegation = delegation)
        w.knock(agentAgain, w.agent, nonce = 2, delegation = delegation)
        assertAll(
            { assertEquals(HearOutcome.Merged, heard, "heard in the gap, and kept") },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona) },
            { assertNull(w.host.member(agentAgain)?.actingFor, "so it counts from then on") },
        )
        w.host.room.leave()
    }

    /** A host that cannot pin the person would miss her revocation, so it seats no agent of hers, for now. */
    @Test
    fun aPinThatFailsRefusesRetryably() = runTest {
        val durable = FailingWrites()
        val w = world(personas = PersonaCache.open(durable, 64, FakeKeyScheme(Random(0))))
        durable.failing = true
        w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
        val refused = w.host.rejectsTo(agentPeer)
        val seated = w.host.member(agentPeer)
        w.knock(agentAgain, w.agent, nonce = 2, delegation = null)
        durable.failing = false
        w.knock(agentPeer, w.agent, nonce = 3, delegation = w.delegate())
        assertAll(
            { assertTrue(durable.failed > 0, "rig: a write failed") },
            { assertEquals(listOf<RejectCode>(RejectCode.HostFailed), refused.map { it.code }) },
            { assertNull(seated) },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona, "the room keeps serving, and needs no pin for a plain persona") },
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "the retry, once the store writes") },
        )
        w.host.room.leave()
    }

    /**
     * An accepted limit (#4489): the pin is written and the replay of a kept list is not. The agent is refused,
     * the list goes with its exchange, and the retry is seated on the delegation the list revoked. The control
     * fails no write.
     */
    @Test
    fun anAcceptedLimitARetryAfterAFailedReplayIsSeated() = runTest {
        suspend fun TestScope.retried(failing: Boolean): Pair<World, FailingWrites> {
            val durable = FailingWrites()
            val h = asking(personas = PersonaCache.open(durable, 64, FakeKeyScheme(Random(0))))
            h.w.person.store.revokeAgent(h.w.person.id, h.w.agent.id, h.w.clock)
            h.w.host.knock(ada, h.w.person, nonce = 2, shown = Shown(revocations = h.w.list()))
            assertEquals(1, h.w.kept(), "rig: kept")
            // The pin, then the person's entry, then the list.
            if (failing) durable.failAfter = 2
            h.answer(this)
            assertEquals(if (failing) listOf<RejectCode>(RejectCode.HostFailed) else emptyList(), h.w.host.rejectsTo(agentPeer).map { it.code }, "rig")
            durable.failAfter = null
            h.w.knock(agentAgain, h.w.agent, nonce = 3, delegation = h.delegation)
            return h.w to durable
        }
        val (written, _) = retried(failing = false)
        val (lost, durable) = retried(failing = true)
        assertAll(
            { assertNull(written.host.member(agentAgain)?.actingFor, "control: the replayed list stands") },
            { assertEquals(1, durable.failed, "rig: one write failed") },
            { assertNotNull(lost.personas.graph(lost.person.id), "rig: and it was the list's"); Unit },
            { assertEquals(lost.person.id, lost.host.member(agentAgain)?.actingFor, "seated, until the list is heard again") },
        )
        listOf(written, lost).forEach { it.host.room.leave() }
    }

    /** A host whose provider cannot check a delegation says so, retryably, and keeps serving. */
    @Test
    fun aCheckThatThrowsIsTheHostsFailure() = runTest {
        val ada = persona(41, seed = 1)
        var failing = false
        var failed = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { operation ->
            if (failing && operation is FakeKeyOperation.Verify && operation.key == ada.key.id) {
                failed++
                error("the provider cannot run")
            }
        }
        val w = world(store = fakeKeyStore(HOST_DEVICE, scheme))
        failing = true
        w.knock(agentPeer, w.agent, nonce = 1, delegation = w.delegate())
        val refused = w.host.rejectsTo(agentPeer)
        w.knock(agentAgain, w.agent, nonce = 2, delegation = null)
        failing = false
        w.knock(agentPeer, w.agent, nonce = 3, delegation = w.delegate())
        assertAll(
            { assertTrue(failed > 0, "rig: the check threw") },
            { assertEquals(listOf<RejectCode>(RejectCode.HostFailed), refused.map { it.code }) },
            { assertTrue(refused.all { it.code.retryable }) },
            { assertEquals(w.agent.id, w.host.member(agentAgain)?.persona, "the room keeps serving") },
            { assertEquals(w.person.id, w.host.member(agentPeer)?.actingFor, "the retry, once the provider runs") },
        )
        w.host.room.leave()
    }

    // ── What a joiner shows ───────────────────────────────────────────────────

    /**
     * A source that never answers, and one whose own timeout throws, each cost the join its delegation
     * and not the join. One still being asked when its room dies sends nothing.
     */
    @Test
    fun aSourceThatNeverAnswersDoesNotHoldTheJoin() = runTest {
        val agent = persona(42, seed = 2)
        suspend fun TestScope.seatedWith(leaving: Boolean = false, source: DelegationSource): Member? {
            val loom = InMemoryLoom()
            val process = processScope()
            val host = SeamHostRoomFactory(loom, backgroundScope, virtualClock(), fakeKeyStore(30), actAs = { ActAs.Device })
                .host(Pattern("p"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            SeamRoomFactory(loom, process, virtualClock(), fakeKeyStore(42), actAs = { ActAs.Persona(agent.stored, agent.store, source) }, deviceId = { "d" })
                .join(InMemoryTag("p"), memberName = "agent")
            testScheduler.runCurrent()
            if (leaving) process.cancel()
            // Half the admit timeout: well inside it, so the host still holds the challenge.
            val seated = withTimeoutOrNull(SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT / 2) { host.roster.first { it.size == 1 }.single() }
            process.cancel()
            host.leave()
            return seated
        }
        val silent = seatedWith { awaitCancellation() }
        val ownTimeout = seatedWith { withTimeout(1.milliseconds) { awaitCancellation() } }
        val dead = seatedWith(leaving = true) { awaitCancellation() }
        assertAll(
            { assertEquals(agent.id to null, silent?.persona to silent?.actingFor, "one that never answers") },
            { assertEquals(agent.id to null, ownTimeout?.persona to ownTimeout?.actingFor, "one whose own timeout ran out") },
            { assertNull(dead, "a dead room sends no proof") },
        )
    }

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

    /**
     * Bob was here when the agent came, and Carol came after, so each hears of it another way. The agent comes
     * back with no delegation once its seat is gone, and then acts for nobody on every roster.
     */
    @Test
    fun everyMembersRosterNamesWhomAnAgentActsFor() = runTest {
        val clock = virtualTimeClock()
        val person = persona(41, seed = 1)
        val agent = persona(42, seed = 2)
        val source = DelegationSource { PresentedDelegation(delegation(person, agent, 3_600_000, clock), person.proof()) }
        val (bob, carol) = PeerId("bob") to PeerId("carol")
        val board = Switchboard(setOf(KEY_SEAT_HOST, agentPeer, agentAgain, bob, carol))
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val bobRoom = boardRoom(board, bob, fakeKeyStore(43), SessionRole.Joiner)
        testScheduler.runCurrent()
        val agentRoom = boardRoom(board, agentPeer, fakeKeyStore(42), SessionRole.Joiner, actAs = ActAs.Persona(agent.stored, agent.store, source))
        testScheduler.runCurrent()
        val carolRoom = boardRoom(board, carol, fakeKeyStore(44), SessionRole.Joiner)
        testScheduler.runCurrent()
        val rooms = mapOf("the host" to host, "Bob, who was here" to bobRoom, "Carol, who came after" to carolRoom)
        fun shownOf(peer: PeerId) = rooms.mapValues { (_, room) -> room.roster.value.singleOrNull { it.id == peer }?.let { it.persona to it.actingFor } }
        val acting = shownOf(agentPeer)
        val bobOnCarols = carolRoom.roster.value.single { it.id == bob }.actingFor
        agentRoom.leave()
        boardRoom(board, agentAgain, fakeKeyStore(42), SessionRole.Joiner, actAs = ActAs.Persona(agent.stored, agent.store))
        testScheduler.runCurrent()
        val forNobody = shownOf(agentAgain)
        assertAll(
            { assertEquals(rooms.mapValues { agent.id to person.id }, acting) },
            { assertNull(bobOnCarols, "control: a member that acts for nobody") },
            { assertEquals(rooms.mapValues { agent.id to null }, forNobody, "control: the same agent, showing no delegation") },
        )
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

    /** Runs [at] when the host checks [watched] for its news: after the check that judged the joiner. */
    private class NewsCheck(private val at: suspend () -> Unit) {
        var watched: PersonaStatement? = null
        var reached = 0
        private var checks = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { operation ->
            val signature = watched?.signatures?.single()?.value
            if (operation is FakeKeyOperation.Verify && signature != null && operation.signature.contentEquals(signature) && ++checks > 1) {
                reached++
                at()
            }
        }
    }

    /** A durable store whose writes throw while [failing], or once [failAfter] more have been written. */
    private class FailingWrites(private val inner: DurableStore = InMemoryDurableStore()) : DurableStore by inner {
        var failing = false
        var failAfter: Int? = null
        var failed = 0

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (failing || failAfter?.let { left -> failAfter = left - 1; left <= 0 } == true) {
                failed++
                error("the disk is full")
            }
            inner.write(key, bytes)
        }
    }

    /** What stands beside a proof. */
    private class Shown(val delegation: ByteArray? = null, val statements: List<ByteArray> = emptyList(), val revocations: ByteArray? = null)

    private class Holder(val store: PersonaStore, val stored: StoredPersona) {
        val id get() = stored.id
        val key get() = stored.key

        fun proof(): List<PersonaStatement> =
            checkNotNull(store.graph(id)).proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements

        fun statements(): List<ByteArray> = proof().map { it.wire }

        /** Every statement this device's store holds about its persona. */
        fun graphWires(): List<ByteArray> = checkNotNull(store.graph(id)).statements.map { it.wire }
    }

    private suspend fun persona(device: Int, seed: Int): Holder {
        val keys = fakeKeyStore(device)
        val store = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
        return Holder(store, store.mint(Random(seed)))
    }

    private suspend fun delegation(from: Holder, to: Holder, notAfter: Long, clock: Clock, scopes: Set<DelegatedScope> = setOf(write)): Delegation {
        val origin = object : RequestOrigin {
            override val description = "a test"
        }
        val request = DelegationRequest(from.id, to.id, scopes, notAfter, origin)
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
        suspend fun delegate(to: Holder = agent, notAfter: Long = 3_600_000, scopes: Set<DelegatedScope> = setOf(write)): Delegation =
            delegation(person, to, notAfter, clock, scopes)

        suspend fun delegateUntilRevoked(): Delegation = delegation(person, agent, Grant.NO_EXPIRY, clock)

        /** Ada's published list, as her device signs it now. */
        suspend fun list(of: Holder = person): ByteArray = of.store.publishRevocations(of.id, of.key, clock).wire

        /** How many early lists and statements the host keeps. */
        fun kept(): Int = assertIs<SeamRoom>(host.room).earlyRevocations.retained

        /** Ada's word that her persona is over, signed and not kept by her store. */
        suspend fun retirement(): Retirement =
            assertIs<PersonaWrite.Written<Retirement>>(assertNotNull(person.store.graph(person.id)).retire(person.key)).statement

        /** Ada's second device, which her first one endorsed. */
        suspend fun laptop(): Holder {
            val keys = fakeKeyStore(45)
            val store = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
            val key = keys.newPersonaKey()
            assertIs<PersonaWrite.Written<*>>(person.store.endorse(person.id, person.key, key.id, key.sealingKey, DeviceRank.Trusted))
            return Holder(store, assertNotNull(store.adopt(key, assertNotNull(person.store.graph(person.id)))))
        }
    }

    /** Ada's agent has knocked on [w] with [delegation], and the host's policy is deciding until [yes]. */
    private class Asking(val w: World, val delegation: Delegation, private val yes: CompletableDeferred<Unit>) {
        fun answer(scope: TestScope) {
            yes.complete(Unit)
            scope.testScheduler.runCurrent()
        }
    }

    /** The person's word stopped counting before the agent was seated, so it is seated as itself, after a second question. */
    private fun Asking.assertSeatedAsItself() = assertAll(
        { assertEquals(w.agent.id, w.host.member(agentPeer)?.persona) },
        { assertNull(w.host.member(agentPeer)?.actingFor, "its person's word no longer counts") },
        { assertNull(w.asked.last().delegation, "the policy is asked again, about the agent alone") },
    )

    /** A host that holds nobody yet, deciding about Ada's agent. Ada's own device is refused, unless [refusing] says otherwise. */
    private suspend fun TestScope.asking(
        store: DeviceKeyStore = fakeKeyStore(HOST_DEVICE),
        personas: PersonaCache = fakePersonaCache(64),
        refusing: (AdmissionRequest) -> Boolean = { it.displayName == ada.value },
        signedBy: suspend World.() -> Holder = { person },
    ): Asking {
        val yes = CompletableDeferred<Unit>()
        val w = world(store = store, personas = personas, refusing = refusing) { if (it.delegation != null) yes.await() }
        val signer = w.signedBy()
        val delegation = delegation(signer, w.agent, 3_600_000, w.clock)
        w.knock(agentPeer, w.agent, nonce = 1, delegation = delegation, signedBy = signer)
        assertEquals(listOf<PersonaId?>(w.person.id), w.asked.map { it.delegation?.person }, "rig: the policy is deciding")
        assertNull(w.personas.graph(w.person.id), "rig: the host holds nobody")
        return Asking(w, delegation, yes)
    }

    private suspend fun World.knock(
        from: PeerId,
        who: Holder,
        nonce: Byte,
        delegation: Delegation?,
        signedBy: Holder = person,
        grants: List<Grant> = emptyList(),
    ) = host.knock(from, who, nonce, if (delegation == null) Shown() else Shown(delegation.wire, signedBy.statements()), grants)

    private suspend fun TestScope.world(
        clock: () -> Instant = virtualClock(),
        personas: PersonaCache = fakePersonaCache(64),
        store: DeviceKeyStore = fakeKeyStore(HOST_DEVICE),
        readmitFor: Duration = 1.hours,
        refusing: (AdmissionRequest) -> Boolean = { false },
        deciding: suspend (AdmissionRequest) -> Unit = {},
    ): World {
        val asked = mutableListOf<AdmissionRequest>()
        val policy = AdmissionPolicy {
            asked += it
            deciding(it)
            if (refusing(it)) AdmissionDecision.Reject(RejectCode.Unspecified) else AdmissionDecision.Admit(GrantTerms(readmitFor))
        }
        val host = rawHost(
            joiners = setOf(agentPeer, agentAgain, ada),
            store = store,
            clock = clock,
            admission = HostAdmission(policy, RevocationList.inMemory(), personas),
        )
        val hostClock = object : Clock {
            override fun now() = clock()
        }
        return World(host, personas, persona(41, seed = 1), persona(42, seed = 2), asked, hostClock)
    }

    /**
     * One whole exchange: [who] proves its persona from [from], showing its [own] statements, with [shown]
     * beside the proof. [signing] is whose key says so, for a stranger who claims to be [who].
     */
    private suspend fun RawHost.knock(
        from: PeerId,
        who: Holder,
        nonce: Byte,
        shown: Shown = Shown(),
        grants: List<Grant> = emptyList(),
        own: List<ByteArray> = who.statements(),
        signing: Holder = who,
    ) {
        val before = challengesTo(from).size
        say(from, hello(from.value, signing.key.id, nonce))
        assertEquals(before + 1, challengesTo(from).size, "rig: ${from.value}'s Hello drew a challenge")
        val c = challengesTo(from).last()
        val proof = AdmissionProof.signV2(signing.key, who.id, c.roomId, c.hostKey, c.hostPersona, KEY_SEAT_HOST.value, from.value, null, c.hostNonce)
        answering(from, c, signing.key)
        say(from, AdmitMessage.Proof(proof.wire, grants.map { it.wire }, own, shown.delegation, shown.statements, shown.revocations))
    }
}
