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
 * owner stands behind to be able to sign; the six rules refuse it in exactly three shapes, all
 * intended, and [ActsCauseTest] pins each:
 * - `dead first key`: the key is the inception's first, and a standing revocation of it counts. Rule 5
 *   (and the Alloy model's `- dead`) keeps it out for good, re-endorsed or not.
 * - `trusted only by the thief`: the owner never endorsed the key trusted, or the owner's own
 *   statements cut it (a device that revoked the first key without keeping itself), so what made it
 *   a key gives it no authority and the honest write keeps nothing more (ruling A on #3971: a join
 *   cannot grant authority the device lacked). Only the thief makes it trusted.
 * - `re-endorsed while its revoker stood`: an honest endorsement of the key saw a counted
 *   revocation of it, and rule 3 killed it, because its signer was still trusted in the two
 *   contexts joined. Removing the revoker afterwards does not revive it: the recovery method has to
 *   revoke the revoker first, then endorse.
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
    val first = graph.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }?.first
    return when {
        key == first && revocations.isNotEmpty() -> "dead first key"
        trustedOnlyByTheThief(six, graph, key, cast, beforeTheft) -> "trusted only by the thief"
        reEndorsedWhileRevokerStood(six, graph, key, revocations, cast, beforeTheft) -> "re-endorsed while its revoker stood"
        else -> "other"
    }
}

/**
 * The owner never stood behind [key] as trusted: either no owner statement endorsed it trusted (and
 * it is not the first key), or what made it a key, with everything below it (the inception, the
 * owner's endorsements of [key], and every statement [key] signed: the honest write's starting
 * point), holds only the owner's statements and leaves [key] untrusted. Its trust in the whole graph
 * then comes from statements the owner did not sign, and ruling A keeps the honest write from
 * borrowing it.
 */
private fun trustedOnlyByTheThief(six: SixRules, graph: List<SxSt>, key: Int, cast: Map<Int, KeyRole>, beforeTheft: Set<Int>): Boolean {
    fun honest(s: SxSt) = s is RuleStatement.Inception || cast[s.proposer]?.honest == true || s.hash in beforeTheft
    val first = graph.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }?.first
    if (key != first && graph.none { it is RuleStatement.Endorse && it.key == key && it.rank == Rank.Trusted && honest(it) }) return true
    val closures = Closures(graph)
    val made = graph.filter { s ->
        s is RuleStatement.Inception || (s is RuleStatement.Endorse && s.key == key && honest(s)) || (s !is RuleStatement.Inception && s.proposer == key)
    }
    val base = made.flatMapTo(HashSet()) { closures.down(it.hash) }
    val inBase = graph.filter { it.hash in base }
    return inBase.all(::honest) && six.valid(inBase).keys[key] != Rank.Trusted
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
