@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.relisted
import us.tractat.kuilt.identity.Graphs.retire
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DelegationTrust], one hop (personas spec § *Phase 3*, *What a verifier checks*). Every refusal is
 * the one good delegation with one thing changed, and every arm asserts the good one's [Valid] verdict
 * in the same fixture, so a refusal cannot come from some defect riding along.
 *
 * Two personas, each with its first key and endorsed devices: the person H (O, A, B), who delegates,
 * and the agent G (P, Q), who presents. A signs the delegation in H's name to G; Q presents it. The
 * verifier's cache starts empty: a token-carried verifier that never met either persona.
 */
class DelegationTrustTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)
    private val stranger = key(4)
    private val p = key(11)
    private val q = key(12)

    private val write = DelegatedScope("board:write")
    private val read = DelegatedScope("board:read")

    private inner class World(
        val hInception: Inception,
        val oa: Endorsement,
        val ob: Endorsement,
        val gInception: Inception,
        val pq: Endorsement,
    ) {
        val person: PersonaId get() = hInception.persona
        val agent: PersonaId get() = gInception.persona
        val personStatements: List<PersonaStatement> get() = listOf(hInception, oa, ob)
        val agentStatements: List<PersonaStatement> get() = listOf(gInception, pq)
        val cache = PersonaCache.inMemory(bound = 8, scheme)
        val trust = DelegationTrust(cache, scheme)

        /** Q presenting as the agent G. */
        val asAgent: GrantPresenter get() = GrantPresenter.PersonaKey(q.id, agent)

        suspend fun delegation(
            signer: DeviceKey = a,
            scopes: Set<DelegatedScope> = setOf(read, write),
            issuedAt: Long = ISSUED_AT,
            notAfter: Long = NOT_AFTER,
        ): Delegation = Delegation.issue(signer, GrantAuthority.Persona(person, signer.id), GrantSubject.Persona(agent), scopes, issuedAt, notAfter)

        suspend fun verify(
            delegation: Delegation,
            presenter: GrantPresenter = asAgent,
            personStatements: Collection<PersonaStatement> = this.personStatements,
            agentStatements: Collection<PersonaStatement> = this.agentStatements,
            scopes: Set<DelegatedScope> = setOf(write),
            now: Long = NOW,
            trust: DelegationTrust = this.trust,
        ): DelegationVerdict = trust.verify(delegation, presenter, personStatements, agentStatements, scopes, now)

        val valid: DelegationVerdict get() = DelegationVerdict.Valid(person, agent, setOf(read, write))
    }

    private suspend fun world(): World {
        val h = incept(1)
        val oa = endorse(h.persona, o, device(o, h), a.id)
        val ob = endorse(h.persona, o, device(o, oa), b.id)
        val g = incept(11)
        val pq = endorse(g.persona, p, device(p, g), q.id)
        return World(h, oa, ob, g, pq)
    }

    @Test
    fun firstPresentationToAnEmptyCacheIsValid() = runTest {
        // The review of #4244 found an earlier design refused every first presentation. The verifier
        // has never met either persona: what came with the delegation is all it judges.
        val w = world()
        val verdict = w.verify(w.delegation())
        assertAll(
            { assertEquals(w.valid, verdict, "a first presentation, judged on what came with it") },
            { assertNull(w.cache.graph(w.person), "nothing presented about the person is cached by judging it") },
            { assertNull(w.cache.graph(w.agent), "nor about the agent") },
        )
    }

    @Test
    fun validCarriesThePersonTheAgentAndEveryScope() = runTest {
        val w = world()
        val verdict = assertIsValid(w.verify(w.delegation(), scopes = setOf(read)))
        assertAll(
            { assertEquals(w.person, verdict.person) },
            { assertEquals(w.agent, verdict.agent) },
            { assertEquals(setOf(read, write), verdict.scopes, "every scope the delegation holds, not only those asked") },
        )
    }

    @Test
    fun aParentPresentIsRedelegated() = runTest {
        // Depth 1 (Decided 36, ruling 2 on #4241): a delegation signed on the strength of another is refused.
        val w = world()
        val plain = w.delegation()
        val withParent = withParent(a, plain, ByteArray(StatementHash.SIZE) { 7 })
        val v1 = withParent.isSignedByIssuer(scheme)
        val v2 = w.verify(plain)
        val v3 = w.verify(withParent)
        assertAll(
            { assertNotNull(withParent.parentHash(), "rig: the parent field is filled") },
            { assertEquals(true, v1, "rig: and signed, so only the parent can refuse it") },
            { assertEquals(w.valid, v2, "control: the same terms with no parent") },
            { assertEquals(DelegationVerdict.Redelegated, v3) },
        )
    }

    @Test
    fun aRevokedSignerIsRefusedWhetherTheCacheOrThePresenterHoldsTheRevocation() = runTest {
        // B signed, then O revoked B. The agent leaves the revocation out; the cache heard it.
        val w = world()
        val byB = w.delegation(signer = b)
        val before = w.verify(byB)
        val revocation = revoke(w.person, o, device(o, w.ob), b.id)
        val presented = w.verify(byB, personStatements = w.personStatements + revocation)
        assertNotNull(w.cache.merge(w.person, w.personStatements + revocation, presenterAdmitted = true, now = 0), "rig: the cache holds H")
        val graph = assertNotNull(w.cache.graph(w.person))
        val omitted = w.verify(byB)
        val sibling = w.verify(w.delegation(signer = a))
        assertAll(
            { assertEquals(w.valid, before, "rig: good while B spoke for H") },
            { assertTrue(graph.hasAuthorityAsDevice(b.id), "rig: B keeps authority in its own context, so only isValid can refuse it") },
            { assertFalse(graph.isValid(b.id), "rig: the revocation counts") },
            { assertEquals(DelegationVerdict.SignerNotValid, presented, "the revocation came with the delegation") },
            { assertEquals(DelegationVerdict.SignerNotValid, omitted, "the agent left it out, and the cache held it") },
            { assertEquals(w.valid, sibling, "control: A's delegation is still good") },
        )
    }

    @Test
    fun aKeyThePersonNeverEndorsedIsNotAValidSigner() = runTest {
        val w = world()
        val v1 = w.verify(w.delegation())
        val v2 = w.verify(w.delegation(signer = stranger))
        assertAll(
            { assertEquals(w.valid, v1) },
            { assertEquals(DelegationVerdict.SignerNotValid, v2) },
        )
    }

    @Test
    fun aPersonWithNoInceptionAnywhereIsSignerNotValid() = runTest {
        val w = world()
        val delegation = w.delegation()
        val v1 = w.verify(delegation)
        val v2 = w.verify(delegation, personStatements = listOf(w.oa, w.ob))
        val v3 = w.verify(delegation, personStatements = emptyList())
        assertAll(
            { assertEquals(w.valid, v1) },
            { assertEquals(DelegationVerdict.SignerNotValid, v2) },
            { assertEquals(DelegationVerdict.SignerNotValid, v3) },
        )
    }

    @Test
    fun aRetiredPersonIsRetiredWhetherTheCacheOrThePresenterHoldsTheRetirement() = runTest {
        val w = world()
        val delegation = w.delegation()
        val before = w.verify(delegation)
        val retirement = retire(w.person, o, device(o, w.ob))
        val presented = w.verify(delegation, personStatements = w.personStatements + retirement)
        w.cache.merge(w.person, w.personStatements + retirement, presenterAdmitted = true, now = 0)
        val omitted = w.verify(delegation)
        assertAll(
            { assertEquals(w.valid, before, "rig: good before H retired") },
            { assertTrue(w.cache.isRetired(w.person), "rig: the cache holds H's tombstone") },
            { assertEquals(DelegationVerdict.Retired, presented, "the retirement came with the delegation") },
            { assertEquals(DelegationVerdict.Retired, omitted, "the agent left it out, and the cache held it") },
        )
    }

    @Test
    fun aChangedSignatureIsBadSignature() = runTest {
        val w = world()
        val good = w.delegation()
        val wire = good.wire.also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val damaged = assertNotNull(Delegation.decode(wire), "rig: the damaged copy still decodes")
        val v1 = w.verify(good)
        val v2 = w.verify(damaged)
        assertAll(
            { assertEquals(w.valid, v1) },
            { assertEquals(DelegationVerdict.BadSignature, v2) },
        )
    }

    @Test
    fun aPresenterThatIsNotTheAgentIsWrongSubject() = runTest {
        val w = world()
        val delegation = w.delegation()
        val asKey = w.verify(delegation, presenter = GrantPresenter.Key(q.id))
        val asPerson = w.verify(delegation, presenter = GrantPresenter.PersonaKey(a.id, w.person))
        // O is H's key, not G's: presenting as G does not make it G's.
        val foreignKey = w.verify(delegation, presenter = GrantPresenter.PersonaKey(o.id, w.agent))
        val noAgentInception = w.verify(delegation, agentStatements = listOf(w.pq))
        val v1 = w.verify(delegation)
        val v2 = w.verify(delegation, presenter = GrantPresenter.PersonaKey(p.id, w.agent))
        assertAll(
            { assertEquals(w.valid, v1, "control: Q as G") },
            { assertEquals(w.valid, v2, "control: P, G's first key") },
            { assertEquals(DelegationVerdict.WrongSubject, asKey, "Q presenting as its key alone") },
            { assertEquals(DelegationVerdict.WrongSubject, asPerson, "a key of the person, presenting as the person") },
            { assertEquals(DelegationVerdict.WrongSubject, foreignKey, "a key G never endorsed, presenting as G") },
            { assertEquals(DelegationVerdict.WrongSubject, noAgentInception, "G's statements without its inception, and G unknown here") },
        )
    }

    @Test
    fun aRevokedAgentKeyIsWrongSubjectEvenWhenThePresenterLeavesTheRevocationOut() = runTest {
        val w = world()
        val delegation = w.delegation()
        val before = w.verify(delegation)
        val revocation = revoke(w.agent, p, device(p, w.pq), q.id)
        w.cache.merge(w.agent, w.agentStatements + revocation, presenterAdmitted = true, now = 0)
        val v1 = w.verify(delegation)
        val v2 = w.verify(delegation, presenter = GrantPresenter.PersonaKey(p.id, w.agent))
        assertAll(
            { assertEquals(w.valid, before, "rig: good while Q spoke for G") },
            { assertEquals(DelegationVerdict.WrongSubject, v1, "the cache's revocation counts") },
            { assertEquals(w.valid, v2, "control: P still speaks for G") },
        )
    }

    @Test
    fun aNotAfterOneMillisecondShortOfNoExpiryIsUnrevocable() = runTest {
        // The person is not heard here, so every long-lived delegation is refused. The lifetime decides, not the sentinel.
        val w = world()
        val atCeiling = w.delegation(notAfter = ISSUED_AT + Delegation.MAX_UNHEARD_LIFETIME_MILLIS)
        val pastCeiling = w.delegation(notAfter = ISSUED_AT + Delegation.MAX_UNHEARD_LIFETIME_MILLIS + 1)
        val shortOfNoExpiry = w.delegation(notAfter = Grant.NO_EXPIRY - 1)
        val noExpiry = w.delegation(notAfter = Grant.NO_EXPIRY)
        val v1 = w.verify(atCeiling)
        val v2 = w.verify(pastCeiling)
        val v3 = w.verify(shortOfNoExpiry)
        val v4 = w.verify(noExpiry)
        assertAll(
            { assertEquals(w.valid, v1, "control: a lifetime of exactly the ceiling is short") },
            { assertEquals(DelegationVerdict.Unrevocable, v2, "a millisecond past the ceiling") },
            { assertEquals(DelegationVerdict.Unrevocable, v3, "a millisecond short of NO_EXPIRY") },
            { assertEquals(DelegationVerdict.Unrevocable, v4, "NO_EXPIRY") },
        )
    }

    @Test
    fun aDelegationDatedPastTheSkewAllowanceIsNotYetValid() = runTest {
        val w = world()
        val atIt = w.delegation(issuedAt = NOW + SKEW, notAfter = NOW + SKEW + 3_600_000)
        val pastIt = w.delegation(issuedAt = NOW + SKEW + 1, notAfter = NOW + SKEW + 3_600_000)
        val nearTheEnd = w.delegation(issuedAt = Long.MAX_VALUE - 10, notAfter = Long.MAX_VALUE - 1)
        val v1 = w.verify(atIt)
        val v2 = w.verify(pastIt)
        val v3 = w.verify(nearTheEnd, now = Long.MAX_VALUE - 5)
        assertAll(
            { assertEquals(w.valid, v1, "control: dated exactly the allowance ahead") },
            { assertEquals(DelegationVerdict.NotYetValid, v2, "one millisecond past it") },
            { assertEquals(w.valid, v3, "control: the allowance saturates rather than wraps") },
        )
    }

    @Test
    fun aDelegationIsExpiredFromItsNotAfter() = runTest {
        val w = world()
        val delegation = w.delegation()
        val v1 = w.verify(delegation, now = NOT_AFTER - 1)
        val v2 = w.verify(delegation, now = NOT_AFTER)
        assertAll(
            { assertEquals(w.valid, v1, "control: the last millisecond") },
            { assertEquals(DelegationVerdict.Expired, v2, "at notAfter") },
        )
    }

    @Test
    fun aScopeNotDelegatedIsNotDelegated() = runTest {
        // Ruling 3 on #4241: kuilt checks only that the scopes asked for are among the delegation's.
        val w = world()
        val delegation = w.delegation()
        val admin = DelegatedScope("board:admin")
        val v1 = w.verify(delegation, scopes = setOf(write))
        val v2 = w.verify(delegation, scopes = setOf(read, write))
        val v3 = w.verify(delegation, scopes = emptySet())
        val v4 = w.verify(delegation, scopes = setOf(admin))
        val v5 = w.verify(delegation, scopes = setOf(write, admin))
        assertAll(
            { assertEquals(w.valid, v1, "control: a scope it holds") },
            { assertEquals(w.valid, v2, "control: both it holds") },
            { assertEquals(w.valid, v3, "control: none asked") },
            { assertEquals(DelegationVerdict.NotDelegated, v4, "a scope it does not hold") },
            { assertEquals(DelegationVerdict.NotDelegated, v5, "one held, one not") },
        )
    }

    @Test
    fun theFirstCheckThatFailsAnswers() = runTest {
        // Each pair fails two checks; the earlier one in the spec's order is the answer.
        val w = world()
        val retirement = retire(w.person, o, device(o, w.ob))
        val retiredStatements = w.personStatements + retirement
        val parented = withParent(a, w.delegation(), ByteArray(StatementHash.SIZE))
        val byStranger = w.delegation(signer = stranger)
        val longLived = w.delegation(notAfter = Grant.NO_EXPIRY)
        val v1 = w.verify(parented, personStatements = retiredStatements)
        val v2 = w.verify(byStranger, personStatements = retiredStatements)
        val v3 = w.verify(byStranger, presenter = GrantPresenter.Key(q.id))
        val v4 = w.verify(longLived, presenter = GrantPresenter.Key(q.id))
        val v5 = w.verify(longLived, scopes = setOf(DelegatedScope("board:admin")))
        val v6 = w.verify(w.delegation(scopes = setOf(read)), now = NOT_AFTER)
        val damagedWire = w.delegation().wire.also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val badSignatureWrongSubject = w.verify(assertNotNull(Delegation.decode(damagedWire)), presenter = GrantPresenter.Key(q.id))
        val postDatedLongLived = w.verify(w.delegation(issuedAt = NOW + SKEW + 1, notAfter = Grant.NO_EXPIRY))
        val tooLargeParented = w.verify(parented, personStatements = listOf(w.hInception, relisted(w.oa, w.oa.signatures + w.oa.signatures), w.ob))
        assertAll(
            { assertEquals(DelegationVerdict.TooLarge, tooLargeParented, "the budget before the parent, before anything else") },
            { assertEquals(DelegationVerdict.BadSignature, badSignatureWrongSubject, "signature before subject") },
            { assertEquals(DelegationVerdict.Unrevocable, postDatedLongLived, "unrevocable before not yet valid") },
            { assertEquals(DelegationVerdict.Redelegated, v1, "parent before retired") },
            { assertEquals(DelegationVerdict.Retired, v2, "retired before the signer") },
            { assertEquals(DelegationVerdict.SignerNotValid, v3, "signer before subject") },
            { assertEquals(DelegationVerdict.WrongSubject, v4, "subject before unrevocable") },
            { assertEquals(DelegationVerdict.Unrevocable, v5, "unrevocable before the scopes") },
            { assertEquals(DelegationVerdict.Expired, v6, "expired before the scopes") },
        )
    }

    @Test
    fun theCacheIsReadAtTheCall() = runTest {
        // One trust, two checks: a revocation that reaches the cache between them refuses the second.
        val w = world()
        val byB = w.delegation(signer = b)
        val first = w.verify(byB)
        w.cache.merge(w.person, w.personStatements + revoke(w.person, o, device(o, w.ob), b.id), presenterAdmitted = true, now = 0)
        val v1 = w.verify(byB)
        assertAll(
            { assertEquals(w.valid, first) },
            { assertEquals(DelegationVerdict.SignerNotValid, v1) },
        )
    }

    @Test
    fun eachPersonasStatementsAreValidAtTheBudgetAndTooLargeOneByteOver() = runTest {
        // The budget is per persona, so it is set at the person's honest proof, the larger of the two.
        val w = world()
        val delegation = w.delegation()
        val personBytes = w.personStatements.sumOf { it.wire.size }
        val agentBytes = w.agentStatements.sumOf { it.wire.size }
        val atIt = DelegationTrust(w.cache, scheme, budgetBytes = personBytes)
        val oneUnder = DelegationTrust(w.cache, scheme, budgetBytes = personBytes - 1)
        // The agent's list alone past the budget: its inception again until it is.
        val paddedAgent = w.agentStatements + List(personBytes / w.gInception.wire.size + 1) { w.gInception }
        val atTheBudget = w.verify(delegation, trust = atIt)
        val personOver = w.verify(delegation, trust = oneUnder)
        val agentOver = w.verify(delegation, agentStatements = paddedAgent, trust = atIt)
        assertAll(
            { assertTrue(agentBytes < personBytes, "rig: the person's proof is the larger, $agentBytes < $personBytes") },
            { assertTrue(paddedAgent.sumOf { it.wire.size } > personBytes, "rig: the padded agent list is past the budget") },
            { assertEquals(w.valid, atTheBudget, "control: the person's proof exactly at the budget") },
            { assertEquals(DelegationVerdict.TooLarge, personOver, "the person's proof one byte over") },
            { assertEquals(DelegationVerdict.TooLarge, agentOver, "the agent's statements over, the person's under") },
        )
    }

    @Test
    fun statementsPastTheProductionBudgetAreTooLarge() = runTest {
        // The budget a server outside kuilt gets: DeviceProofGate.MAX_PRESENTED_BYTES, 256 KiB.
        val w = world()
        val delegation = w.delegation()
        val padded = w.personStatements + List(DeviceProofGate.MAX_PRESENTED_BYTES / w.hInception.wire.size + 1) { w.hInception }
        val honest = w.verify(delegation)
        val flooded = w.verify(delegation, personStatements = padded)
        assertAll(
            { assertTrue(padded.sumOf { it.wire.size } > DeviceProofGate.MAX_PRESENTED_BYTES, "rig: past 256 KiB") },
            { assertEquals(w.valid, honest, "control: the honest proof") },
            { assertEquals(DelegationVerdict.TooLarge, flooded, "the same proof padded past the budget") },
        )
    }

    @Test
    fun aCopyCarryingMoreThanOneSignatureIsTooLarge() = runTest {
        // Each extra signature is one more a merge may check, up to 65,535 a copy: refused unread.
        val w = world()
        val delegation = w.delegation()
        val doubledOa = relisted(w.oa, w.oa.signatures + w.oa.signatures)
        val doubledPq = relisted(w.pq, w.pq.signatures + w.pq.signatures)
        val single = w.verify(delegation)
        val personDoubled = w.verify(delegation, personStatements = listOf(w.hInception, doubledOa, w.ob))
        val agentDoubled = w.verify(delegation, agentStatements = listOf(w.gInception, doubledPq))
        assertAll(
            { assertEquals(2, doubledOa.signatures.size, "rig: the person's copy carries two signatures") },
            { assertEquals(2, doubledPq.signatures.size, "rig: so does the agent's") },
            { assertEquals(w.valid, single, "control: one signature a copy") },
            { assertEquals(DelegationVerdict.TooLarge, personDoubled, "a person's copy with two") },
            { assertEquals(DelegationVerdict.TooLarge, agentDoubled, "an agent's copy with two") },
        )
    }

    private fun assertIsValid(verdict: DelegationVerdict): DelegationVerdict.Valid =
        assertNotNull(verdict as? DelegationVerdict.Valid, "expected Valid, was $verdict")

    /** [delegation]'s terms with [parentHash] in its parent field, signed again by [signer]. */
    private suspend fun withParent(signer: DeviceKey, delegation: Delegation, parentHash: ByteArray): Delegation {
        val (layout, _) = assertNotNull(Layout.split(delegation.wire))
        val fields = assertNotNull(Layout.decode(layout, Grant.TAG, Grant.VERSION, Grant.FIELD_COUNT)).toMutableList()
        fields[6] = byteArrayOf(0x01) + parentHash
        val wire = StatementCodec.signed(signer, Layout.encode(Grant.TAG, Grant.VERSION, fields))
        return assertNotNull(Delegation.decode(wire), "rig: a delegation with a parent decodes")
    }

    private companion object {
        const val ISSUED_AT = 1_700_000_000_000L
        const val NOT_AFTER = ISSUED_AT + 3_600_000L
        const val NOW = ISSUED_AT + 60_000L
        const val SKEW = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
    }
}
