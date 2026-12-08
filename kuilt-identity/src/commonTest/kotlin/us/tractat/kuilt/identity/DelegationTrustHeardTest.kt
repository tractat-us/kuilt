@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The cut-off at the verifier (personas spec § *The cut-off*, *What a verifier checks*, verdicts 6
 * and 7): [PersonaCache.hear] takes a person's published list, and [DelegationTrust] reads what was
 * heard. Every refusal sits beside the same delegation's [DelegationVerdict.Valid] in the same fixture.
 *
 * The person H (O, A, B) and the agent G (P, Q), as in `DelegationTrustTest`. The verifier has
 * admitted H's device, so its cache holds H's entry, which the heard state lives beside.
 */
class DelegationTrustHeardTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)
    private val stranger = key(4)
    private val p = key(11)
    private val q = key(12)
    private val write = DelegatedScope("board:write")

    private inner class World(
        val hInception: Inception,
        val oa: Endorsement,
        val ob: Endorsement,
        val gInception: Inception,
        val pq: Endorsement,
        val cache: PersonaCache,
    ) {
        val person: PersonaId get() = hInception.persona
        val agent: PersonaId get() = gInception.persona
        val personStatements: List<PersonaStatement> get() = listOf(hInception, oa, ob)
        val agentStatements: List<PersonaStatement> get() = listOf(gInception, pq)
        val trust = DelegationTrust(cache, scheme)

        /** A, a device of the person, carrying its own list. */
        val asPerson: GrantPresenter.PersonaKey get() = GrantPresenter.PersonaKey(a.id, person)

        /** Q, the agent, carrying a list it was handed. */
        val asAgent: GrantPresenter.PersonaKey get() = GrantPresenter.PersonaKey(q.id, agent)

        suspend fun delegation(issuedAt: Long = ISSUED_AT, notAfter: Long = ISSUED_AT + HOUR): Delegation =
            Delegation.issue(a, GrantAuthority.Persona(person, a.id), GrantSubject.Persona(agent), setOf(write), issuedAt, notAfter)

        suspend fun verify(delegation: Delegation, presenter: GrantPresenter = asAgent): DelegationVerdict =
            trust.verify(delegation, presenter, personStatements, agentStatements, setOf(write), NOW)

        suspend fun list(cutoffs: Map<PersonaId, Long> = emptyMap(), signer: DeviceKey = a): ByteArray =
            PublishedRevocations.issue(signer, GrantAuthority.Persona(person, signer.id), cutoffs).wire

        suspend fun hear(wire: ByteArray, carrier: GrantPresenter.PersonaKey? = asPerson, statements: List<PersonaStatement> = personStatements): HearOutcome =
            cache.hear(wire, carrier, statements)

        val valid: DelegationVerdict get() = DelegationVerdict.Valid(person, agent, setOf(write))
    }

    /** [cache], or a fresh one, having admitted H's device. */
    private suspend fun world(cache: PersonaCache = PersonaCache.inMemory(bound = 8, scheme), admitted: Boolean = true): World {
        val h = incept(1)
        val oa = endorse(h.persona, o, device(o, h), a.id)
        val ob = endorse(h.persona, o, device(o, oa), b.id)
        val g = incept(11)
        val pq = endorse(g.persona, p, device(p, g), q.id)
        if (admitted) assertNotNull(cache.merge(h.persona, listOf(h, oa, ob), presenterAdmitted = true, now = NOW), "rig: H's device admitted")
        return World(h, oa, ob, g, pq, cache)
    }

    @Test
    fun aDelegationIssuedBeforeAHeardCutoffIsRevoked() = runTest {
        val w = world()
        val before = w.delegation(issuedAt = ISSUED_AT)
        val atIt = w.delegation(issuedAt = ISSUED_AT + 1)
        val first = w.verify(before)
        val heard = w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)))
        val v1 = w.verify(before)
        val v2 = w.verify(atIt)
        assertAll(
            { assertEquals(w.valid, first, "control: good before the list was heard") },
            { assertEquals(HearOutcome.Heard, heard, "rig: the person's device carried it") },
            { assertEquals(DelegationVerdict.Revoked, v1, "issued a millisecond before the cutoff") },
            { assertEquals(w.valid, v2, "control: issued at the cutoff") },
        )
    }

    @Test
    fun aCutoffCarriedByTheAgentStillRevokes() = runTest {
        // More cutoffs are always safe: a list counts from anyone, it only fails to make the person heard.
        val w = world()
        val delegation = w.delegation()
        val first = w.verify(delegation)
        val merged = w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)), carrier = w.asAgent)
        val v1 = w.verify(delegation)
        assertAll(
            { assertEquals(w.valid, first, "control") },
            { assertEquals(HearOutcome.Merged, merged) },
            { assertEquals(DelegationVerdict.Revoked, v1) },
        )
    }

    @Test
    fun aListTheAgentShowsDoesNotMakeItsPersonHeard() = runTest {
        // The rejected design on #4241: an agent carrying an old, empty list everywhere would make its
        // revoked long-lived delegation look revocable.
        val w = world()
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        val empty = w.list()
        val byAgent = w.hear(empty, carrier = w.asAgent)
        val afterAgent = w.verify(longLived)
        val byNobody = w.hear(empty, carrier = null)
        val afterNobody = w.verify(longLived)
        // A key of the agent's presenting as the person: the carrier must prove a key valid for the person.
        val byImpostor = w.hear(empty, carrier = GrantPresenter.PersonaKey(q.id, w.person))
        val afterImpostor = w.verify(longLived)
        val byPerson = w.hear(empty)
        val afterPerson = w.verify(longLived)
        assertAll(
            { assertEquals(HearOutcome.Merged, byAgent) },
            { assertEquals(DelegationVerdict.Unrevocable, afterAgent, "the agent's own list does not count") },
            { assertEquals(HearOutcome.Merged, byNobody) },
            { assertEquals(DelegationVerdict.Unrevocable, afterNobody, "nor does a list nobody proved a key for") },
            { assertEquals(HearOutcome.Merged, byImpostor) },
            { assertEquals(DelegationVerdict.Unrevocable, afterImpostor, "nor one from a key the person never endorsed") },
            { assertEquals(HearOutcome.Heard, byPerson) },
            { assertEquals(w.valid, afterPerson, "control: the person's device carried the same empty list") },
        )
    }

    @Test
    fun aKeyOfThePersonsCountsOnlyWhenItPresentsAsThePerson() = runTest {
        // An agent running on the person's own device may prove A while presenting as the agent. The
        // carrier counts by who it presents as, not by which graphs its key happens to be valid in.
        val w = world()
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        val empty = w.list()
        val asAgent = w.hear(empty, carrier = GrantPresenter.PersonaKey(a.id, w.agent))
        val afterAgent = w.verify(longLived)
        val asPerson = w.hear(empty, carrier = GrantPresenter.PersonaKey(a.id, w.person))
        val afterPerson = w.verify(longLived)
        assertAll(
            { assertEquals(HearOutcome.Merged, asAgent) },
            { assertEquals(DelegationVerdict.Unrevocable, afterAgent, "A, presenting as the agent") },
            { assertEquals(HearOutcome.Heard, asPerson) },
            { assertEquals(w.valid, afterPerson, "control: A, presenting as the person") },
        )
    }

    @Test
    fun aListPastSixteenKibMergesNothingAndHearsNoOne() = runTest {
        // 158 bytes and 43 an agent: 377 agents is 16,369 bytes, 378 is 16,412.
        val w = world()
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        val random = Random(4260)
        val others = List(377) { PersonaId.of(StatementHash(random.nextBytes(StatementHash.SIZE))) }
        val atTheBound = w.list(others.associateWith { ISSUED_AT })
        val past = w.list((others + w.agent).associateWith { ISSUED_AT + 1 })
        val refused = w.hear(past)
        val afterRefused = w.verify(longLived)
        val control = world()
        val heard = control.hear(atTheBound)
        val afterHeard = control.verify(control.delegation(notAfter = Grant.NO_EXPIRY))
        assertAll(
            { assertEquals(16_369, atTheBound.size, "rig: at the bound") },
            { assertEquals(16_412, past.size, "rig: past it, naming the agent") },
            { assertEquals(HearOutcome.TooLarge, refused) },
            { assertEquals(DelegationVerdict.Unrevocable, afterRefused, "not heard, and its cutoff for the agent not merged") },
            { assertEquals(HearOutcome.Heard, heard, "control: 377 agents is heard") },
            { assertEquals(control.valid, afterHeard, "control") },
        )
    }

    @Test
    fun aListThisBuildCannotReadMakesThePersonNotHeard() = runTest {
        // A later build's arm: the list is signed by a key valid for the person, so the person spoke,
        // and this build fails closed rather than skip what it cannot read.
        val w = world()
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        val short = w.delegation()
        w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)))
        val beforeUnreadable = w.verify(longLived)
        val layout = Layout.encode(
            PublishedRevocations.TAG,
            PublishedRevocations.VERSION,
            listOf(with(Grant) { GrantAuthority.Persona(w.person, a.id).encode() }, "4b524c02".hexToByteArray() + byteArrayOf(0x03, 0x00, 0x00) + ByteArray(8)),
        )
        val later = StatementCodec.signed(a, layout)
        val unreadable = w.hear(later)
        val v1 = w.verify(longLived)
        val v2 = w.verify(short)
        val again = w.hear(w.list())
        val v3 = w.verify(w.delegation(issuedAt = ISSUED_AT + 1, notAfter = Grant.NO_EXPIRY))
        assertAll(
            { assertEquals(DelegationVerdict.Revoked, beforeUnreadable, "rig: heard, and the agent revoked") },
            { assertEquals(HearOutcome.Unreadable, unreadable) },
            { assertEquals(DelegationVerdict.Revoked, v1, "the cutoff already merged stays") },
            { assertEquals(DelegationVerdict.Revoked, v2, "for a short one too") },
            { assertEquals(HearOutcome.Heard, again, "a list this build reads, from the person") },
            { assertEquals(w.valid, v3, "heard again: a long-lived delegation after the cutoff is good") },
        )
    }

    @Test
    fun aListOfALaterVersionMakesThePersonNotHeard() = runTest {
        // Version 1 freezes field 0 as the issuer, so a later version from a valid signer is the person
        // speaking in words this build cannot read: it fails closed, as a later arm does.
        val w = world()
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        w.hear(w.list())
        val heard = w.verify(longLived)
        val layout = Layout.encode(
            PublishedRevocations.TAG,
            2,
            listOf(with(Grant) { GrantAuthority.Persona(w.person, a.id).encode() }, "c0ffee".hexToByteArray()),
        )
        val later = StatementCodec.signed(a, layout)
        val damaged = w.hear(later.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        val afterDamaged = w.verify(longLived)
        val unreadable = w.hear(later, carrier = null)
        val after = w.verify(longLived)
        assertAll(
            { assertEquals(w.valid, heard, "rig: heard") },
            { assertEquals(HearOutcome.BadSignature, damaged, "control: a version-2 list whose signature is not its signer's") },
            { assertEquals(w.valid, afterDamaged, "control: it changed nothing") },
            { assertEquals(HearOutcome.Unreadable, unreadable) },
            { assertEquals(DelegationVerdict.Unrevocable, after, "not heard, whoever carried it") },
        )
    }

    @Test
    fun pastTheCutoffsAPersonMayHoldNothingMergesAndThePersonIsNotHeard() = runTest {
        // Distinct lists from one person would otherwise add up without end, each rewriting the cache.
        // A verifier holds as many cutoffs a person as one list can carry, keeps every one of them, and
        // fails closed past that.
        val w = world()
        val short = w.delegation()
        val random = Random(4261)
        fun strangers(n: Int) = List(n) { PersonaId.of(StatementHash(random.nextBytes(StatementHash.SIZE))) }
        val full = strangers(PublishedRevocations.MAX_AGENTS - 1) + w.agent
        val atTheCap = w.hear(w.list(full.associateWith { ISSUED_AT + 1 }))
        val revoked = w.verify(short)
        val relisted = w.hear(w.list(full.associateWith { ISSUED_AT + 2 }))
        val renewed = w.delegation(issuedAt = ISSUED_AT + 2, notAfter = Grant.NO_EXPIRY)
        val heardAtTheCap = w.verify(renewed)
        val newcomer = strangers(1).single()
        val past = w.hear(w.list(mapOf(newcomer to ISSUED_AT + 3)))
        val afterPast = w.verify(renewed)
        val stillRevoked = w.verify(short)
        val held = assertNotNull(w.cache.heardOf(w.person), "rig: a heard record")
        assertAll(
            { assertEquals(HearOutcome.Heard, atTheCap, "control: ${PublishedRevocations.MAX_AGENTS} agents, the most one list holds") },
            { assertEquals(DelegationVerdict.Revoked, revoked, "rig: the agent's cutoff merged") },
            { assertEquals(HearOutcome.Heard, relisted, "control: the same agents again, later, stay at the cap") },
            { assertEquals(w.valid, heardAtTheCap, "control: heard at the cap") },
            { assertEquals(HearOutcome.CutoffsFull, past, "one agent more") },
            { assertEquals(DelegationVerdict.Unrevocable, afterPast, "the person is not heard") },
            { assertEquals(DelegationVerdict.Revoked, stillRevoked, "every cutoff held is kept") },
            { assertEquals(PublishedRevocations.MAX_AGENTS, held.cutoffs.size, "and the newcomer's is not merged") },
            { assertEquals(ISSUED_AT + 2, held.cutoffs[w.agent], "the later of the agent's two") },
        )
    }

    @Test
    fun anUnreadableListLeavesAHeardPersonNotHeard() = runTest {
        val w = world()
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        w.hear(w.list())
        val heard = w.verify(longLived)
        val layout = Layout.encode(
            PublishedRevocations.TAG,
            PublishedRevocations.VERSION,
            listOf(with(Grant) { GrantAuthority.Persona(w.person, a.id).encode() }, "4b524c03".hexToByteArray()),
        )
        val unreadable = w.hear(StatementCodec.signed(a, layout))
        val after = w.verify(longLived)
        assertAll(
            { assertEquals(w.valid, heard, "control: heard") },
            { assertEquals(HearOutcome.Unreadable, unreadable) },
            { assertEquals(DelegationVerdict.Unrevocable, after) },
        )
    }

    @Test
    fun aListForAPersonTheCacheDoesNotHoldIsDropped() = runTest {
        val w = world(admitted = false)
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        val dropped = w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)))
        val after = w.verify(longLived)
        w.cache.merge(w.person, w.personStatements, presenterAdmitted = true, now = NOW)
        val heard = w.hear(w.list())
        val control = w.verify(longLived)
        assertAll(
            { assertEquals(HearOutcome.NotCached, dropped) },
            { assertEquals(DelegationVerdict.Unrevocable, after, "nothing heard, nothing merged") },
            { assertEquals(HearOutcome.Heard, heard, "control: once the person's device is admitted") },
            { assertEquals(w.valid, control, "control") },
        )
    }

    @Test
    fun aListSignedByAKeyNotValidForThePersonMergesNothing() = runTest {
        val w = world()
        val delegation = w.delegation()
        val byStranger = w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1), signer = stranger))
        val afterStranger = w.verify(delegation)
        val revokeB = revoke(w.person, o, device(o, w.ob), b.id)
        val byRevoked = w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1), signer = b), statements = w.personStatements + revokeB)
        val afterRevoked = w.verify(delegation)
        val byA = w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)))
        val afterA = w.verify(delegation)
        assertAll(
            { assertEquals(HearOutcome.SignerNotValid, byStranger, "a key the person never endorsed") },
            { assertEquals(w.valid, afterStranger, "its cutoff was not merged") },
            { assertEquals(HearOutcome.SignerNotValid, byRevoked, "B, revoked by the statements beside the list") },
            { assertEquals(w.valid, afterRevoked, "its cutoff was not merged") },
            { assertEquals(HearOutcome.Heard, byA, "control: A, valid") },
            { assertEquals(DelegationVerdict.Revoked, afterA, "control") },
        )
    }

    @Test
    fun aMergedCutoffStaysWhenItsSignerIsRevokedLater() = runTest {
        // Revoking delegations is the safe direction.
        val w = world()
        val delegation = w.delegation()
        w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1), signer = b))
        val revokeB = revoke(w.person, o, device(o, w.ob), b.id)
        w.cache.merge(w.person, w.personStatements + revokeB, presenterAdmitted = true, now = NOW)
        val v1 = w.verify(delegation)
        assertEquals(DelegationVerdict.Revoked, v1)
    }

    @Test
    fun aChangedSignatureOrNoListAtAllMergesNothing() = runTest {
        val w = world()
        val delegation = w.delegation()
        val good = w.list(mapOf(w.agent to ISSUED_AT + 1))
        val damaged = good.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val bad = w.hear(damaged)
        val malformed = w.hear(delegation.wire)
        val afterBoth = w.verify(delegation)
        assertAll(
            { assertEquals(HearOutcome.BadSignature, bad) },
            { assertEquals(HearOutcome.Malformed, malformed, "a delegation is not a list") },
            { assertEquals(w.valid, afterBoth, "control: nothing merged") },
        )
    }

    @Test
    fun theLaterCutoffWinsWhicheverListArrivesFirst() = runTest {
        val early = mapOf<PersonaId, Long>()
        val w1 = world()
        val w2 = world()
        val oldList = w1.list(early + (w1.agent to ISSUED_AT))
        val newList = w1.list(early + (w1.agent to ISSUED_AT + 1))
        w1.hear(oldList)
        w1.hear(newList)
        w2.hear(newList)
        w2.hear(oldList)
        val delegation = w1.delegation()
        val v1 = w1.verify(delegation)
        val v2 = w2.verify(delegation)
        assertAll(
            { assertEquals(DelegationVerdict.Revoked, v1, "old then new") },
            { assertEquals(DelegationVerdict.Revoked, v2, "new then old: the old list cannot undo it") },
        )
    }

    @Test
    fun theHeardStateGoesWithThePersonsEntry() = runTest {
        // Losing it fails closed: a long-lived delegation is Unrevocable until the person is heard again.
        val cache = PersonaCache.inMemory(bound = 1, scheme)
        val w = world(cache)
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        w.hear(w.list())
        val heard = w.verify(longLived)
        val other = incept(21)
        cache.merge(other.persona, listOf(other), presenterAdmitted = true, now = NOW)
        val evicted = w.verify(longLived)
        assertAll(
            { assertEquals(w.valid, heard, "control: heard while H is cached") },
            { assertEquals(null, cache.graph(w.person), "rig: H evicted past the bound") },
            { assertEquals(DelegationVerdict.Unrevocable, evicted) },
        )
    }

    @Test
    fun theHeardStateSurvivesAReopen() = runTest {
        val store = InMemoryDurableStore()
        val w = world(PersonaCache.open(store, bound = 8, scheme))
        val untouched = assertNotNull(store.read(PersonaCache.DEFAULT_STORE_KEY))
        w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)))
        val written = assertNotNull(store.read(PersonaCache.DEFAULT_STORE_KEY))
        val reopened = DelegationTrust(PersonaCache.open(store, bound = 8, scheme), scheme)
        val v1 = reopened.verify(w.delegation(), w.asAgent, w.personStatements, w.agentStatements, setOf(write), NOW)
        val v2 = reopened.verify(w.delegation(issuedAt = ISSUED_AT + 1, notAfter = Grant.NO_EXPIRY), w.asAgent, w.personStatements, w.agentStatements, setOf(write), NOW)
        assertAll(
            { assertEquals(0x02, untouched[3].toInt(), "rig: a cache that heard nothing is written as version 2") },
            { assertEquals(0x03, written[3].toInt(), "one that heard a list, as version 3") },
            { assertEquals(DelegationVerdict.Revoked, v1, "the cutoff survives") },
            { assertEquals(w.valid, v2, "and so does the person being heard") },
        )
    }

    @Test
    fun revokedComesAfterWrongSubjectAndBeforeUnrevocable() = runTest {
        // A revoked long-lived delegation from a person never heard (the agent carried the list) is
        // Revoked: verdict 6 before 7. A revoked one shown by the wrong presenter is WrongSubject first.
        val w = world()
        w.hear(w.list(mapOf(w.agent to ISSUED_AT + 1)), carrier = w.asAgent)
        val v1 = w.verify(w.delegation(notAfter = Grant.NO_EXPIRY))
        val v2 = w.verify(w.delegation(), presenter = GrantPresenter.Key(q.id))
        assertAll(
            { assertEquals(DelegationVerdict.Revoked, v1, "revoked before unrevocable") },
            { assertEquals(DelegationVerdict.WrongSubject, v2, "subject before revoked") },
        )
    }

    private companion object {
        const val ISSUED_AT = 1_700_000_000_000L
        const val HOUR = 3_600_000L
        const val NOW = ISSUED_AT + 60_000L
    }
}
