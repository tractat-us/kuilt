package us.tractat.kuilt.identity

private typealias SxSt = RuleStatement<Int, Int>

/**
 * One way to break [PersonaRules], for the checker's controls: each names the rule it weakens.
 * With none, the engine is the six rules #3971 adopted.
 */
internal enum class SixMutant {
    /** Rule 3: a revocation's authority over an endorsement is judged in the revocation's own context only. */
    NoJoinedContext,

    /** Rule 3: a revocation kills only while its signer is not itself revoked anywhere in the set (S1's fallback, judged in the full graph). */
    KillJudgedInFullGraph,

    /** Rule 3: a recovery method's revocation kills nothing. */
    RecoveryRevocationKillsNothing,

    /** Rule 2: an ordinary key signs as a trusted one does. */
    OrdinarySigns,

    /** Rule 2: a device may retire a persona whose inception commits a recovery method. */
    DeviceRetiresWithRecovery,

    /** Rule 1: a statement by K stops standing once a revocation of K that had not seen it stands. */
    LaterRevocationVoids,

    /** Rule 4: a killed key's own endorsements still carry the chain. */
    KilledKeysCarry,

    /** Rule 4: a key's rank is the first edge's in arrival order, not the best. */
    FirstEdgeRank,

    /** Rule 5: `keep` is ignored, so a revoked first key's endorsements all fall. */
    NoFirstKeyKeep,

    /**
     * Rule 5 read as #3971 Q5's Reading 1: `keep` has force on any revoked key, which still carries
     * the keys every revocation of it keeps. The likeliest misreading a reference could share with
     * the engine, so it is P11's independence control.
     */
    KeepOnAnyKey,

    /** Beside the rules: a fork is never reported. */
    ForksUnreported,

    /** The honest write: sign from everything held, leaving nothing out. */
    HonestWriteFromEverything,

    /** The honest write's own path takes every endorsement of the writer's key, a thief's included. */
    OwnPathFromEveryEndorsement,

    /** The honest write: each held statement checked alone beside the writer's own path, not on the union (#4006's honest write). */
    HonestWritePerStatement,
}

/**
 * The checker's [RuleSet] over [PersonaRules], the six rules #3971 adopted, with [mutant] weakening
 * one rule for a control. Cross-checked against `docs/superpowers/formal/personas.als`; where the
 * prose and that model differ, the engine follows the model. [merge] is the merge property P12
 * runs copies through (ruling B on #3971); a [MergeMutant] in it is P12's positive control.
 */
internal class SixRules(val mutant: SixMutant? = null, val merge: SignerMerge = SignerMerge()) : RuleSet {
    override fun valid(statements: List<SxSt>): Validity<Int, Int> = PersonaEngine(statements, mutant).validity()

    override fun authorityContext(statements: List<SxSt>, key: Int): List<Entry<Int, Int>> =
        PersonaEngine(statements, mutant).authorityContext(key, ownPath = null)

    /**
     * The honest write with [key]'s own pairings: [ownPath] is the endorsements [key] was paired
     * through. A device knows its own pairings; it cannot tell from the graph alone, since a thief's
     * endorsement of it looks like any other (the review of #4005, finding 3).
     */
    fun authorityContext(statements: List<SxSt>, key: Int, ownPath: Set<Int>): List<Entry<Int, Int>> =
        PersonaEngine(statements, mutant).authorityContext(key, ownPath)

    /** Rule 3's killed endorsements in the whole graph: what P4's restatement watches stay killed. */
    fun killed(statements: List<SxSt>): Set<Int> = PersonaEngine(statements, mutant).killed()

    override fun toString(): String = when {
        merge.mutant != null -> "SixRules[merge ${merge.mutant}]"
        mutant != null -> "SixRules[$mutant]"
        else -> "SixRules"
    }
}

/**
 * Why an Acts failure under [SixRules] happened, from its [detail]. Acts asks every owner key the
 * owner stands behind to be able to sign; the six rules refuse it in exactly four shapes, all
 * intended, and [ActsCauseTest] pins each:
 * - `dead first key`: the key is the inception's first, and a standing revocation of it counts. Rule 5
 *   (and the Alloy model's `- dead`) keeps it out for good, re-endorsed or not.
 * - `trusted only by the thief`: the owner never endorsed the key trusted, or what made it a key
 *   leaves it untrusted and only statements the thief signed make it trusted in the whole graph.
 *   The honest write keeps nothing more (ruling A on #3971: a join cannot grant authority the device
 *   lacked).
 * - `re-endorsed while its revoker stood`: an honest endorsement of the key saw a counted
 *   revocation of it, and rule 3 killed it, because its signer was still trusted in the two
 *   contexts joined. Removing the revoker afterwards does not revive it: the recovery method has to
 *   revoke the revoker first, then endorse.
 * - `cut itself, an ancestor re-endorsed`: the key's own revocation of a key on its chain,
 *   keeping nothing, cut that chain, and the only honest statements that make it trusted again in
 *   the whole graph are re-endorsements of those ancestors (ruling D on #4010). The re-endorsement
 *   restores the key's validity but not its ability to sign: under ruling A the device needs its
 *   own fresh endorsement first. The 2.3 writer never signs this shape, since its revocations
 *   always keep its own chain; the checker still generates it, so the cause stays pinned.
 * - `other`: anything else, a recovery method that cannot act included, and so a finding.
 *
 * Two causes the ten-rule runs needed (removed by recovery, a recovery method that cannot act) are
 * gone: no run at (4,6) or in any scenario reaches them under the six rules, so a failure of that
 * shape reds the gate instead of passing as explained.
 */
internal fun actsCause(rules: RuleSet, six: SixRules, graph: List<SxSt>, cast: Map<Int, KeyRole>, beforeTheft: Set<Int>, detail: String): String {
    val key = Regex("^owner key (\\d+) ").find(detail)?.groupValues?.get(1)?.toInt() ?: return "other"
    val v = rules.valid(graph)
    val revocations = graph.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { it.key == key && it.hash in v.counted }
    val writer = StalledWriter(six, graph, key, cast, beforeTheft)
    return when {
        key == writer.first && revocations.isNotEmpty() -> "dead first key"
        writer.trustedOnlyByTheThief() -> "trusted only by the thief"
        reEndorsedWhileRevokerStood(six, graph, key, revocations, cast, beforeTheft) -> "re-endorsed while its revoker stood"
        writer.cutItselfAndAnAncestorReEndorsed() -> "cut itself, an ancestor re-endorsed"
        else -> "other"
    }
}

/**
 * Owner key [key], which cannot act in [graph], seen from the honest write's starting point: what
 * made it a key, with everything below it (the inception, the owner's endorsements of [key], and
 * every statement [key] signed). Under ruling A the write keeps nothing more when [key] is untrusted
 * there, so each cause asks which statements outside that base make [key] trusted in the whole
 * graph: removing a statement removes everything above it too, so what is left is still a graph.
 */
private class StalledWriter(
    private val six: SixRules,
    private val graph: List<SxSt>,
    private val key: Int,
    private val cast: Map<Int, KeyRole>,
    private val beforeTheft: Set<Int>,
) {
    val first: Int? = graph.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }?.first
    private val closures = Closures(graph)
    private val base: Set<Int> = graph.filter { s ->
        s is RuleStatement.Inception || (s is RuleStatement.Endorse && s.key == key && honest(s)) || (s !is RuleStatement.Inception && s.proposer == key)
    }.flatMapTo(HashSet()) { closures.down(it.hash) }
    private val outside = graph.filter { it.hash !in base }

    private fun honest(s: SxSt) = s is RuleStatement.Inception || cast[s.proposer]?.honest == true || s.hash in beforeTheft

    private fun trusted(statements: List<SxSt>) = six.valid(statements).keys[key] == Rank.Trusted

    private fun without(removed: Set<Int>): List<SxSt> = graph.filter { s -> closures.down(s.hash).none { it in removed } }

    /** The base leaves [key] untrusted, and the whole graph trusts it: the shape every cause below shares. */
    private val restoredOutsideTheBase: Boolean by lazy { !trusted(graph.filter { it.hash in base }) && trusted(graph) }

    /**
     * The owner never stood behind [key] as trusted: no owner statement endorsed it trusted (and it
     * is not the first key), or the base leaves it untrusted and it is trusted in the whole graph
     * only through statements outside the base that the owner did not sign. The test is the
     * mechanism, not the base's contents: a base may hold a thief's statement (an InceptionStolen
     * device's context holds the thief's endorsements) and the cause is still the thief's.
     */
    fun trustedOnlyByTheThief(): Boolean {
        if (key != first && graph.none { it is RuleStatement.Endorse && it.key == key && it.rank == Rank.Trusted && honest(it) }) return true
        return restoredOutsideTheBase && !trusted(without(outside.filterNot(::honest).mapTo(HashSet()) { it.hash }))
    }

    /**
     * Ruling D on #4010: [key]'s own revocation, in its base, cut its chain (without that revocation
     * and what sits on it, the base trusts [key]), and with the thief's statements outside the base
     * set aside, the whole graph trusts it again only through honest re-endorsements of its
     * ancestors (the keys that base trusted) signed outside the base: with them [key] is trusted,
     * without them it is not. The thief may restore it as well, by endorsing it or re-endorsing an
     * ancestor; that changes nothing, since ruling A keeps the honest write from borrowing either.
     * Honest endorsements of [key] itself are in its base, so none restores it from outside.
     */
    fun cutItselfAndAnAncestorReEndorsed(): Boolean {
        if (!restoredOutsideTheBase) return false
        val own = graph.filter { it is RuleStatement.Revoke && it.proposer == key && it.hash in base }.mapTo(HashSet()) { it.hash }
        if (own.isEmpty()) return false
        val beforeTheCut = graph.filter { s -> s.hash in base && closures.down(s.hash).none { it in own } }
        val chain = six.valid(beforeTheCut).keys
        if (chain[key] != Rank.Trusted) return false
        val thief = outside.filterNot(::honest).mapTo(HashSet()) { it.hash }
        val reEndorsed = outside.filter { it is RuleStatement.Endorse && it.key != key && it.key in chain && honest(it) }.mapTo(HashSet()) { it.hash }
        return reEndorsed.isNotEmpty() && trusted(without(thief)) && !trusted(without(thief + reEndorsed))
    }
}


private fun reEndorsedWhileRevokerStood(
    six: SixRules,
    graph: List<SxSt>,
    key: Int,
    revocations: List<RuleStatement.Revoke<Int, Int>>,
    cast: Map<Int, KeyRole>,
    beforeTheft: Set<Int>,
): Boolean {
    val killed = six.killed(graph)
    val closures = Closures(graph)
    return graph.any { e ->
        e is RuleStatement.Endorse && e.key == key && e.hash in killed && (cast[e.proposer]?.honest == true || e.hash in beforeTheft) &&
            revocations.any { it.hash in closures.down(e.hash) }
    }
}
