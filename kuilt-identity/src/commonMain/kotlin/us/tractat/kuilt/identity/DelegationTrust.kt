package us.tractat.kuilt.identity

/**
 * What a verifier makes of a [Delegation] an agent presents: good here and now for the scopes asked,
 * or the first reason it is not.
 *
 * Only [Valid] lets the agent act for the person. Every other verdict refuses, and which one tells the
 * app why.
 */
public sealed interface DelegationVerdict {
    /**
     * The delegation holds: [person] signed it through a key valid for it now, to [agent], whose key
     * the presenter proved; it is in date, and it holds every scope the action asked for. [scopes] is
     * every app scope the delegation holds, not only the ones asked for. Only [DelegationTrust] makes
     * one.
     */
    public class Valid internal constructor(
        /** The person persona the agent acts for: the delegation's issuer. */
        public val person: PersonaId,
        /** The agent persona, whose key the presenter proved: the delegation's subject. */
        public val agent: PersonaId,
        /** Every app scope the delegation holds, [Delegation.scopes]. */
        public val scopes: Set<DelegatedScope>,
    ) : DelegationVerdict {
        override fun equals(other: Any?): Boolean = other is Valid && person == other.person && agent == other.agent && scopes == other.scopes

        override fun hashCode(): Int = 31 * (31 * person.hashCode() + agent.hashCode()) + scopes.hashCode()

        override fun toString(): String = "Valid(person=$person, agent=$agent, scopes=${scopes.map { it.value }})"
    }

    /**
     * Refused unread: the statements presented for one of the two personas come to more than
     * [DeviceProofGate.MAX_PRESENTED_BYTES] of wire, or one of them carries other than one signature.
     * An honest minimal proof is far under the budget and carries one signature a copy.
     */
    public data object TooLarge : DelegationVerdict

    /**
     * Its parent field is not empty: it was signed on the strength of another delegation. Only one hop
     * is honoured, a person delegating to an agent, so an agent's delegation onward is refused.
     */
    public data object Redelegated : DelegationVerdict

    /**
     * The person persona is retired: the verifier's cache holds its tombstone, or a retirement among
     * the statements presented with it stands. A retired persona leaves no key valid, so
     * [SignerNotValid] would refuse it too; this says why.
     */
    public data object Retired : DelegationVerdict

    /**
     * The key that signed is not valid for the person now: revoked, never endorsed, or the person is
     * a persona with no inception in the verifier's cache nor among the statements presented.
     */
    public data object SignerNotValid : DelegationVerdict

    /** The signature is not the signer's over these exact terms. */
    public data object BadSignature : DelegationVerdict

    /**
     * Not for this presenter: it did not present as the agent persona the delegation names
     * ([GrantPresenter.PersonaKey] of [Delegation.subject]), or the key it proved is not valid for that
     * agent now.
     */
    public data object WrongSubject : DelegationVerdict

    /**
     * Revoked by its person: [Delegation.issuedAt] is before the cutoff this verifier heard from the
     * person for the agent ([PersonaCache.hear]). A delegation to the same agent issued at or after the
     * cutoff is not revoked by it, so the person can delegate again.
     */
    public data object Revoked : DelegationVerdict

    /**
     * Long-lived, and this verifier has not heard the person: its lifetime, from [Delegation.issuedAt]
     * to [Delegation.notAfter], is more than [Delegation.MAX_UNHEARD_LIFETIME_MILLIS], and no device of
     * the person has shown this verifier the person's revocations ([PersonaCache.hear]). A revocation
     * could never reach a verifier that has not heard the person, so a delegation that outlives the
     * ceiling is not honoured there. A list the agent shows does not make its person heard. A [Delegation.notAfter] of [Grant.NO_EXPIRY] is long-lived, and so is one a millisecond
     * short of it: the lifetime decides, not the sentinel.
     */
    public data object Unrevocable : DelegationVerdict

    /** Dated in the future: [Delegation.issuedAt] is more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] past the time it was checked at. */
    public data object NotYetValid : DelegationVerdict

    /** Past its [Delegation.notAfter]. */
    public data object Expired : DelegationVerdict

    /** A scope the action asked for is not in the delegation's [scopes][Delegation.scopes]. */
    public data object NotDelegated : DelegationVerdict
}

/**
 * Decides whether a [Delegation] an agent presents lets it act for its person, here and now.
 *
 * Ana's AI assistant reaches a board's server with a token holding Ana's delegation. The server never
 * met Ana nor her assistant. It hands the delegation to [verify], with the statements that came beside
 * it for each persona, the key the assistant proved in this exchange, and the scopes this action
 * needs. [verify] answers [DelegationVerdict.Valid] only when Ana signed it through a device that
 * speaks for her now, to the persona whose key the assistant proved, in date, holding those scopes.
 *
 * [verify] answers with the first check that fails, in this order. The numbers are the personas
 * spec's (§ *Phase 3*, *What a verifier checks*). Before any of them, before a signature is checked:
 *
 * - [DelegationVerdict.TooLarge]: either persona's presented statements come to more than
 *   [DeviceProofGate.MAX_PRESENTED_BYTES] of wire, or one of them carries other than one signature.
 *
 * Then:
 *
 * 1. [DelegationVerdict.Redelegated]: the delegation names a parent. Only one hop is honoured.
 * 2. [DelegationVerdict.Retired]: the person persona's judged graph is retired.
 * 3. [DelegationVerdict.SignerNotValid]: the signer is not [valid][PersonaGraph.isValid] now in the
 *    person persona's judged graph. Never [PersonaGraph.hasAuthorityAsDevice], which a revoked device keeps in
 *    its own context.
 * 4. [DelegationVerdict.BadSignature]: the signature is not the signer's over these terms.
 * 5. [DelegationVerdict.WrongSubject]: the presenter is not a [GrantPresenter.PersonaKey] presenting
 *    as the agent persona with a key valid now in the agent persona's judged graph.
 * 6. [DelegationVerdict.Revoked]: [Delegation.issuedAt] is before the cutoff [personas] heard from the
 *    person for the agent ([PersonaCache.hear]), whoever carried the list.
 * 7. [DelegationVerdict.Unrevocable]: the delegation lives longer than
 *    [Delegation.MAX_UNHEARD_LIFETIME_MILLIS], and [personas] has not heard the person: no device of the
 *    person has shown it a list it read. A list the agent carried does not count.
 * 8. [DelegationVerdict.NotYetValid]: [Delegation.issuedAt] is more than
 *    [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] past `now`, the allowance [GrantTrust] gives a pass.
 * 9. [DelegationVerdict.Expired]: `now` is at or past [Delegation.notAfter].
 * 10. [DelegationVerdict.NotDelegated]: a scope asked for is not in [Delegation.scopes].
 *
 * **The budget.** Each persona's statements get [DeviceProofGate.MAX_PRESENTED_BYTES], the 256 KiB
 * ceiling a room host puts on a joiner's minimal proof (personas spec, Decided 32). The person's
 * proof has that budget of its own, beside the agent's, as the spec gives it. So one call checks at
 * most what two admissions would. The signature over the delegation is still checked after the
 * person's graph is judged, since the spec's order answers [DelegationVerdict.Retired] and
 * [DelegationVerdict.SignerNotValid] before [DelegationVerdict.BadSignature]; the budget is what
 * bounds that work.
 *
 * **Judging a persona.** Each of the two personas is judged as a room host judges a joiner's: start
 * from [personas]' graph of it, or, when [personas] holds none, from the graph the inception among
 * its presented statements builds, then merge the rest of the presented statements on top. Only that
 * judged graph answers. So a first presentation, to a verifier that never met either persona, is
 * judged on what came with it; and a revocation or a retirement [personas] already holds still counts
 * when the presenter leaves it out. The judged graphs are dropped after the call.
 *
 * **It writes nothing.** Like [GrantTrust], [verify] reads no clock and keeps no state: it reads
 * [personas], and what it heard, as they are at the call, the person's entry and what was heard of
 * it in one read, so a revocation that lands between two checks refuses the second, and nothing presented is cached by judging it. After a
 * [DelegationVerdict.Valid] verdict the app acts on, pin the person in [personas] with
 * [PersonaCache.recordDelegationFrom] and the delegation's [notAfter][Delegation.notAfter], so that
 * news about the person merged later, and what was heard of it, is kept while the delegation may come
 * back. Whether the agent persona is cached is the app's call, as with [DeviceProofGate].
 *
 * @property personas The verifier's own [PersonaCache], read on every [verify] for what it already
 *   knows of either persona: a revocation, a retirement's tombstone, and what it heard of the person's
 *   published revocations.
 * @param scheme The scheme signatures are checked in, the same as [personas]'. The constructor
 *   without one checks in [personas]' own, so a cache built from a store that lists passkey origins
 *   ([PersonaCache.inMemory] with the store) judges presented statements under the same list.
 * @sample us.tractat.kuilt.identity.sampleDelegationTrust
 */
public class DelegationTrust internal constructor(
    public val personas: PersonaCache,
    private val scheme: KeyScheme,
    /** The most statement bytes read for one persona: [DeviceProofGate.MAX_PRESENTED_BYTES] but in a test of the boundary. */
    private val budgetBytes: Int,
) {
    /** A trust that checks signatures in [scheme]. */
    @IdentityInternalApi
    public constructor(personas: PersonaCache, scheme: KeyScheme) : this(personas, scheme, DeviceProofGate.MAX_PRESENTED_BYTES)

    /**
     * A trust that checks signatures in [personas]' scheme: [KeyScheme.P256] for a cache a server
     * outside kuilt builds, with the passkey origins its store lists when the cache was built from one.
     */
    @OptIn(IdentityInternalApi::class)
    public constructor(personas: PersonaCache) : this(personas, personas.scheme)

    /**
     * The verdict on [delegation], presented by [presenter] at [now] in epoch milliseconds, for an
     * action that needs [scopes].
     *
     * [presenter] is the key the agent *proved* it holds in this exchange, presenting as the agent
     * persona. [personStatements] are the person persona's statements that came with the delegation:
     * its path to the signing key, with any news the agent chose to bring. [agentStatements] are the
     * agent persona's, its path to [presenter]'s key. Each list counts whole against its budget, and
     * statements in it about any other persona are then ignored.
     * [scopes] is required, so no caller can skip the scope check; an empty set asks for none.
     *
     * Never throws on a bad delegation: every defect is a verdict. It throws [IllegalStateException]
     * only when this platform's cryptographic provider cannot run at all.
     */
    public suspend fun verify(
        delegation: Delegation,
        presenter: GrantPresenter,
        personStatements: Collection<PersonaStatement>,
        agentStatements: Collection<PersonaStatement>,
        scopes: Set<DelegatedScope>,
        now: Long,
    ): DelegationVerdict = verdictAgainst(
        personas.personOf(delegation.issuer.persona),
        personas.graph(delegation.subject.persona),
        delegation, presenter, personStatements, agentStatements, scopes, now,
    )

    /**
     * [verify], with what the verdict was read from kept beside it, so a caller that decides later,
     * under a lock of its own where no signature can be checked, can ask whether the verdict still
     * stands ([DelegationJudgement.stands]) and judge again when it does not. A room decides a joiner
     * this way.
     */
    @IdentityInternalApi
    public suspend fun judge(
        delegation: Delegation,
        presenter: GrantPresenter,
        personStatements: Collection<PersonaStatement>,
        agentStatements: Collection<PersonaStatement>,
        scopes: Set<DelegatedScope>,
        now: Long,
    ): DelegationJudgement {
        val person = personas.personOf(delegation.issuer.persona)
        val agent = personas.graph(delegation.subject.persona)
        val verdict = verdictAgainst(person, agent, delegation, presenter, personStatements, agentStatements, scopes, now)
        return DelegationJudgement(verdict, delegation, personas, person, agent)
    }

    /** [verify], against [cached] and [cachedAgent], what [personas] held of the person and the agent when it was read. */
    private suspend fun verdictAgainst(
        cached: CachedPerson,
        cachedAgent: PersonaGraph?,
        delegation: Delegation,
        presenter: GrantPresenter,
        personStatements: Collection<PersonaStatement>,
        agentStatements: Collection<PersonaStatement>,
        scopes: Set<DelegatedScope>,
        now: Long,
    ): DelegationVerdict {
        // Before any signature is checked: past the budget, the merges below would cost what the presenter chose.
        if (isTooLarge(personStatements, budgetBytes) || isTooLarge(agentStatements, budgetBytes)) return DelegationVerdict.TooLarge
        if (delegation.parentHash() != null) return DelegationVerdict.Redelegated
        val person = delegation.issuer.persona
        // [cached] is one read of the person: verdicts 6 and 7 must come from the same state, or a hear
        // landing between two reads could pair an old cutoff with a new heard flag.
        val personGraph = judged(cached.graph, person, personStatements)
        return when {
            personGraph?.isRetired == true -> DelegationVerdict.Retired
            personGraph?.isValid(delegation.issuer.signer) != true -> DelegationVerdict.SignerNotValid
            !delegation.isSignedByIssuer(scheme) -> DelegationVerdict.BadSignature
            !presentsAsAgent(delegation.subject.persona, cachedAgent, presenter, agentStatements) -> DelegationVerdict.WrongSubject
            delegation.isRevokedBy(cached.heard?.cutoffs?.get(delegation.subject.persona)) -> DelegationVerdict.Revoked
            delegation.isLongLived && cached.heard?.isHeard != true -> DelegationVerdict.Unrevocable
            isPostDated(delegation.issuedAt, now) -> DelegationVerdict.NotYetValid
            delegation.isExpiredAt(now) -> DelegationVerdict.Expired
            !delegation.scopes.containsAll(scopes) -> DelegationVerdict.NotDelegated
            else -> DelegationVerdict.Valid(person, delegation.subject.persona, delegation.scopes)
        }
    }

    override fun toString(): String = "DelegationTrust"

    /**
     * [persona]'s graph as this check judges it: [cached], [personas]' graph of it, or, when that is
     * `null`, the graph the inception among [presented] builds, with [presented]'s statements about
     * [persona] merged on top. `null` when there is neither. Nothing is kept.
     */
    private suspend fun judged(cached: PersonaGraph?, persona: PersonaId, presented: Collection<PersonaStatement>): PersonaGraph? {
        val own = presented.filter { (it as? PersonaScopedStatement)?.persona == persona }
        val base = cached
            ?: own.filterIsInstance<Inception>().firstNotNullOfOrNull { PersonaGraph.of(it, scheme) }
            ?: return null
        // An inception adds nothing to a graph that has one, and merging it would check it a second time.
        val rest = own.filterNot { it is Inception }
        return if (rest.isEmpty()) base else base.merge(rest, scheme).graph
    }

    /**
     * Whether [presenter] presents as [agent] with a key [valid][PersonaGraph.isValid] now in [agent]'s
     * judged graph, which starts from [cached].
     */
    private suspend fun presentsAsAgent(agent: PersonaId, cached: PersonaGraph?, presenter: GrantPresenter, presented: Collection<PersonaStatement>): Boolean =
        presenter is GrantPresenter.PersonaKey &&
            presenter.persona == agent &&
            judged(cached, agent, presented)?.isValid(presenter.key) == true

    /** Whether [cutoff], the one heard for this delegation's person and agent, voids it: issued before it. */
    private fun Delegation.isRevokedBy(cutoff: Long?): Boolean = cutoff != null && issuedAt < cutoff
}

/** Whether [now] is at or past this delegation's end. */
private fun Delegation.isExpiredAt(now: Long): Boolean = notAfter != Grant.NO_EXPIRY && now >= notAfter

/**
 * A [verdict] on [delegation], and what the verifier's cache held when [DelegationTrust.judge] read it.
 *
 * Judging checks signatures, so a caller that decides under a lock judges first and decides after. In
 * between, a revocation can reach the cache or the delegation can run out. [stands] is the check for
 * under the lock: it reads memory, never suspends, and checks no signature.
 */
@IdentityInternalApi
public class DelegationJudgement internal constructor(
    /** What [DelegationTrust.verify] would have answered. */
    public val verdict: DelegationVerdict,
    /** The delegation judged. */
    public val delegation: Delegation,
    private val personas: PersonaCache,
    private val person: CachedPerson,
    private val agent: PersonaGraph?,
) {
    /**
     * Whether nothing [verdict] was read from has changed by [now], in epoch milliseconds: the cache
     * holds the same entry for the person and for the agent, and has heard the same of the person, and
     * a [DelegationVerdict.Valid] delegation has not run out. `false` means judge again, not that the
     * delegation is bad.
     */
    public fun stands(now: Long): Boolean {
        val held = personas.personOf(delegation.issuer.persona)
        return held.graph === person.graph &&
            held.heard == person.heard &&
            personas.graph(delegation.subject.persona) === agent &&
            (verdict !is DelegationVerdict.Valid || !delegation.isExpiredAt(now))
    }
}

/**
 * Whether [presented] is past what [DelegationTrust.verify] reads for one persona: more than
 * [budgetBytes] of statement wires, or a copy that does not [list one signature][listsOneSignature].
 */
internal fun isTooLarge(presented: Collection<PersonaStatement>, budgetBytes: Int): Boolean =
    presented.sumOf { it.wire.size.toLong() } > budgetBytes ||
        !presented.all { it.listsOneSignature }
