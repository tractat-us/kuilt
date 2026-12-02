package us.tractat.kuilt.identity

private typealias MuSt = RuleStatement<Int, Int>

/**
 * Switches on a copy of the candidate engine. With every switch at its default the copy is the
 * candidate, and `configurableRulesWithNoKnobAgreeWithTheCandidate` checks that on every graph of
 * the smoke bound, so a mutant differs from the candidate in its one switch and nothing else.
 *
 * - [readingOne]: #3971-A Reading 1, validity and trust pass through a revoked non-root key along
 *   edges its revocations kept. The candidate is Reading 2: a revoked key starts a path only if it
 *   is a root, and never sits inside one.
 * - [cascade]: F2's fix. A recovery-signed statement counts in `X` only if a signer is a recovery
 *   method committed in `X` itself, not merely in its context, recomputed until it settles.
 * - [inceptionWitnesses]: F3's fix (Iain, #3971). Rule 8's witnesses are the inception's only.
 * - [noLongerTrusted]: F4's fix (Iain, #3971). The authority context drops a statement whose
 *   causal past shows the key no longer trusted, not only removed.
 * - [trustedCoSigners]: (Iain, #3971) an amendment needs every *trusted* key valid in its context,
 *   not every valid key: an ordinary key's missing co-signature voids nothing.
 * - [madeKeyTrust]: F4's fix as refined after V2: a device's authority context drops every
 *   statement that, joined with the statements that made the device a key, leaves it not trusted.
 *   [noLongerTrusted] reads only the statement's own past, which misses a revocation concurrent
 *   with the device's endorsement.
 * - [receiptedLateOnly]: rule 8's timing fix: a statement is late only once the witness has
 *   receipted it, more than the grace window after a receipted revocation of its signer. A
 *   statement the witness has not yet receipted is not late.
 * - [signerRevokes]: the P2 residue's fix. For rule 6, a recovery-signed revocation's revoker is
 *   its signer, the recovery key its 1.1 layout names; a device's co-signature on it adds no
 *   revoker. Without it, any device key in an amendment's context (an ordinary one, a revoked one)
 *   voids the amendment by co-signing a copy of the recovery method's revocation.
 * - [groundedF2]: F2's fix in causal order (Alloy, #3987 N4) in place of [cascade]: a
 *   recovery-signed statement stands only if a signer is committed by the inception and the
 *   *standing* amendments in its own context, decided in causal order, rule 6 applied in `X`.
 * - [recoveryHonestWrite]: (#3987 N5) a recovery method signs from the largest context in which it
 *   is still committed and not removed, as a device does. A writer rule: it changes
 *   [ConfigurableRules.authorityContext], which the enumerator's honest recovery moves use.
 * - [narrowRule7]: (#3987 N1) rule 7 bars only a key a recovery-signed revocation removed, and
 *   the keys it endorsed, from revoking a recovery-rooted key; the inception device may revoke a
 *   key a recovery method endorsed.
 * - [requiredSigners]: (review of #3977, item 4) rule 6's "its signers" means the amendment's
 *   *required* signers: those whose signature its row in `valid(context)` could ask for, the
 *   committed recovery methods and the device keys of the rank it must gather (every trusted key
 *   with [trustedCoSigners], every valid key without). An extra signature, such as an ordinary
 *   key's under [trustedCoSigners], gives rule 6 nothing to void the amendment through.
 * - [mutant]: rule N (1–10) disabled or weakened, as [RuleMutants] describes.
 */
internal data class Knobs(
    val readingOne: Boolean = false,
    val cascade: Boolean = false,
    val inceptionWitnesses: Boolean = false,
    val noLongerTrusted: Boolean = false,
    val trustedCoSigners: Boolean = false,
    val madeKeyTrust: Boolean = false,
    val receiptedLateOnly: Boolean = false,
    val signerRevokes: Boolean = false,
    val groundedF2: Boolean = false,
    val recoveryHonestWrite: Boolean = false,
    val narrowRule7: Boolean = false,
    val requiredSigners: Boolean = false,
    val mutant: Int? = null,
)

/** A rule set over [Knobs]. */
internal class ConfigurableRules(val knobs: Knobs, private val name: String) : RuleSet {
    override fun valid(statements: List<MuSt>): Validity<Int, Int> = KnobEngine(statements, knobs).validity()

    override fun authorityContext(statements: List<MuSt>, key: Int): List<Entry<Int, Int>> =
        KnobEngine(statements, knobs).authorityContext(key)

    override fun toString(): String = name
}

internal object RuleMutants {
    /** The candidate, rebuilt from switches: must agree with [CandidateRules] everywhere. */
    val Baseline = ConfigurableRules(Knobs(), "Baseline")

    /**
     * Rules 1–10, each disabled or weakened:
     * 1. no recovery method is ever a root;
     * 2. every statement is authorised, whatever its signers;
     * 3. a counted revocation removes nothing (it still cuts);
     * 4. `keep` re-roots its keys (the third draft);
     * 5. paths ignore cuts;
     * 6. an amendment never falls with its signers;
     * 7. a recovery-rooted key is revocable by anyone;
     * 8. no statement is ever late;
     * 9. a fork removes its key and both statements stop counting (the third draft);
     * 10. a retirement counts only while its signer is valid in the whole graph.
     */
    fun rule(n: Int): ConfigurableRules = ConfigurableRules(Knobs(mutant = n), "Mutant rule $n")

    /** Iain's rulings on #3971 for F3, F4 and amendment co-signers, plus the recommended F2 cascade. */
    fun candidateV2(readingOne: Boolean): ConfigurableRules = ConfigurableRules(
        Knobs(readingOne = readingOne, cascade = true, inceptionWitnesses = true, noLongerTrusted = true, trustedCoSigners = true),
        "CandidateV2 (Reading ${if (readingOne) 1 else 2})",
    )

    /**
     * V2 with Reading 1, F4 as refined ([Knobs.madeKeyTrust] in place of [Knobs.noLongerTrusted])
     * and rule 8's timing fix ([Knobs.receiptedLateOnly]). Reading 1 here is a choice, not a
     * result: P1–P10 count the same under both readings, and P11 prefers Reading 1 only because
     * [HonestReference] was written to Reading 1, so P11 cannot decide the reading (#3971, Q5).
     */
    val CandidateV3 = ConfigurableRules(
        Knobs(readingOne = true, cascade = true, inceptionWitnesses = true, madeKeyTrust = true, trustedCoSigners = true, receiptedLateOnly = true),
        "CandidateV3",
    )

    /** [CandidateV3] plus [Knobs.signerRevokes], the fix the P2 residue asks for. */
    val CandidateV3b = ConfigurableRules(CandidateV3.knobs.copy(signerRevokes = true), "CandidateV3b")

    /** [CandidateV3b] with F2 grounded in causal order in place of the cascade, and the recovery honest write (#3987 N4, N5). */
    fun candidateV3c(readingOne: Boolean = true) = ConfigurableRules(
        CandidateV3b.knobs.copy(cascade = false, groundedF2 = true, recoveryHonestWrite = true, readingOne = readingOne),
        "CandidateV3c (Reading ${if (readingOne) 1 else 2})",
    )

    /** [candidateV3c] with rule 7 narrowed (#3987 N1): every fix proposed so far. */
    fun candidateV3d(readingOne: Boolean = true) = ConfigurableRules(
        candidateV3c(readingOne).knobs.copy(narrowRule7 = true),
        "CandidateV3d (Reading ${if (readingOne) 1 else 2})",
    )

    /** [candidateV3d] with rule 6 reading only the required signers ([Knobs.requiredSigners]). */
    fun candidateV3e(readingOne: Boolean = true) = ConfigurableRules(
        candidateV3d(readingOne).knobs.copy(requiredSigners = true),
        "CandidateV3e (Reading ${if (readingOne) 1 else 2})",
    )

    /** The candidate as merged, but with #3971-A Reading 1. */
    val CandidateReadingOne = ConfigurableRules(Knobs(readingOne = true), "Candidate (Reading 1)")
}

private class KnobJudgement(
    val keys: Map<Int, Rank>,
    val retired: Boolean,
    val counted: Set<Int>,
    val removed: Set<Int>,
    val recoveryCommitted: Set<Int>,
)

/** [PersonaRules]'s engine, copied line for line over `Int`, with [Knobs] at the points they name. */
private class KnobEngine(input: Collection<MuSt>, private val knobs: Knobs) {
    private val m = knobs.mutant

    private val receipts: List<RuleStatement.Receipt<Int, Int>> =
        input.filterIsInstance<RuleStatement.Receipt<Int, Int>>().sortedBy { it.hash }

    private val namedRecovery: Set<Int> = input.flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> s.committed
            is RuleStatement.Amend -> s.added
            else -> emptySet()
        }.filter { it.role == Committed.Role.Recovery }.map { it.key }
    }.toSet()

    private val byHash: Map<Int, MuSt> = input
        .filter { it !is RuleStatement.Receipt<Int, Int> }
        .groupBy { it.hash }
        .toList()
        .sortedBy { it.first }
        .associate { (hash, copies) -> hash to unionSigners(copies, namedRecovery) }

    private val inception: RuleStatement.Inception<Int, Int>? =
        byHash.values.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }

    private val ready: List<Int> = computeReady()
    private val readySet: Set<Int> = ready.toSet()
    private val ctxOf = HashMap<Int, Set<Int>>()
    private val downOf = HashMap<Int, Set<Int>>()
    private val memo = HashMap<Set<Int>, KnobJudgement>()

    init {
        for (hash in ready) {
            val s = statement(hash)
            val ctx = LinkedHashSet<Int>()
            for (entry in s.causal.context) ctx += down(entry.hash)
            ctxOf[hash] = ctx
            val down = LinkedHashSet<Int>(ctx)
            prevOf(s)?.let { down += down(it) }
            down += hash
            downOf[hash] = down
        }
    }

    fun validity(): Validity<Int, Int> {
        val verdict = judge(readySet)
        return Validity(verdict.keys, verdict.retired, verdict.counted, byHash.keys - readySet, forks())
    }

    fun authorityContext(key: Int): List<Entry<Int, Int>> {
        // The statements that made [key] a key: the inception that names it first, every endorsement of it.
        val made: Set<Int> = if (!knobs.madeKeyTrust) emptySet() else ready.filter { h ->
            when (val s = statement(h)) {
                is RuleStatement.Inception -> s.first == key
                is RuleStatement.Endorse -> s.key == key
                else -> false
            }
        }.flatMapTo(HashSet()) { down(it) }
        val commits: Set<Int> = if (!knobs.recoveryHonestWrite || key !in namedRecovery) emptySet() else ready.filter { h ->
            when (val s = statement(h)) {
                is RuleStatement.Inception -> s.committed.any { it.key == key && it.role == Committed.Role.Recovery }
                is RuleStatement.Amend -> s.added.any { it.key == key && it.role == Committed.Role.Recovery }
                else -> false
            }
        }.flatMapTo(HashSet()) { down(it) }
        val remaining = ready.filter { h ->
            val j = judge(down(h))
            if (commits.isNotEmpty() && key !in judge(down(h) + commits).recoveryCommitted) return@filter false
            if (knobs.madeKeyTrust && made.isNotEmpty() && judge(down(h) + made).keys[key] != Rank.Trusted) return@filter false
            if (knobs.noLongerTrusted) {
                key !in j.removed && !(key in appears(down(h)) && j.keys[key] != Rank.Trusted && key !in j.recoveryCommitted)
            } else {
                key !in j.removed
            }
        }.toSet()
        val closed = remaining.filter { remaining.containsAll(down(it)) }.map(::statement)
        return closed.groupBy { it.proposer }.toList().sortedBy { it.first }.map { (replica, own) ->
            val device = own.filter { it.causal is RuleCausal.Device<Int, Int> }
            val head = if (device.isNotEmpty()) {
                device.sortedWith(compareByDescending<MuSt> { seqOf(it) }.thenBy { it.hash }).first()
            } else {
                own.sortedWith(compareByDescending<MuSt> { down(it.hash).size }.thenBy { it.hash }).first()
            }
            Entry(replica, seqOf(head), head.hash)
        }
    }

    private fun computeReady(): List<Int> {
        val order = ArrayList<Int>()
        val done = HashSet<Int>()
        var changed = true
        while (changed) {
            changed = false
            for (s in byHash.values) {
                if (s.hash in done || !dependenciesReady(s, done)) continue
                done += s.hash
                order += s.hash
                changed = true
            }
        }
        return order
    }

    private fun dependenciesReady(s: MuSt, done: Set<Int>): Boolean {
        val namedReady = s.causal.context.all { entry ->
            val named = byHash[entry.hash]
            named != null && named.hash in done && names(entry, named)
        }
        val prev = prevOf(s)
        return namedReady && (prev == null || prev in done)
    }

    private fun names(entry: Entry<Int, Int>, named: MuSt): Boolean = when (val causal = named.causal) {
        is RuleCausal.Device -> named.proposer == entry.replica && causal.seq == entry.seq
        is RuleCausal.Recovery -> entry.seq == 0L && (named.proposer == entry.replica || entry.replica in named.coSigners)
    }

    private fun judge(set: Set<Int>): KnobJudgement = memo[set] ?: judgeUncached(set).also { memo[set] = it }

    private fun judgeUncached(set: Set<Int>): KnobJudgement {
        val inc = inception
        if (inc == null || inc.hash !in set) return KnobJudgement(emptyMap(), false, emptySet(), emptySet(), emptySet())
        val statements = set.sorted().map(::statement).filter { it !== inc }

        val authorised = statements.filter { authorise(it) }.map { it.hash }.toSet()
        val abandoned = statements.filter { it.hash in authorised }.filterIsInstance<RuleStatement.Abandon<Int, Int>>().map { it.abandoned }.toSet()
        val authorisedAmends = statements.filter { it.hash in authorised }.filterIsInstance<RuleStatement.Amend<Int, Int>>().filter { it.hash !in abandoned }
        val authorisedRevokes = statements.filter { it.hash in authorised }.filterIsInstance<RuleStatement.Revoke<Int, Int>>()

        val witnesses = (if (knobs.inceptionWitnesses) inc.committed else commitments(inc, authorisedAmends))
            .filter { it.role == Committed.Role.Witness }.map { it.key }.sorted()
        val late = if (m == 8) emptySet() else statements.filter { isLate(it, inc.graceWindowMillis, witnesses, authorisedRevokes) }.map { it.hash }.toSet()
        var live = authorised - late
        var liveRevokes = authorisedRevokes.filter { it.hash in live }

        var amends: List<RuleStatement.Amend<Int, Int>>
        var recoveryCommitted: Set<Int>
        // F2's cascade: drop recovery-signed statements with no signer committed in the whole set,
        // then recompute, until nothing more falls (monotone, so it ends).
        while (true) {
            amends = authorisedAmends.filter { it.hash in live && (m == 6 || !fallsWithItsSigners(it, liveRevokes)) }
            recoveryCommitted = commitments(inc, amends).filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
            if (!knobs.cascade && !knobs.groundedF2) break
            val orphaned = if (knobs.groundedF2) ungrounded(set, live, amends, inc) else statements.filter { s ->
                s.hash in live && s.causal is RuleCausal.Recovery && (s.coSigners + s.proposer).none { it in recoveryCommitted }
            }.map { it.hash }.toSet()
            if (orphaned.isEmpty()) break
            live = live - orphaned
            liveRevokes = liveRevokes.filter { it.hash in live }
        }

        val revealed = statements.flatMap { it.coSigners + it.proposer }.toSet()
        val recoveryRoots = if (m == 1) emptySet() else recoveryCommitted.filter { it in revealed }.toSet()

        val endorsements = statements.filter { it.hash in live }.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
        val recoveryRooted = reachable(recoveryRoots, endorsements)
        val barred = if (knobs.narrowRule7) {
            reachable(liveRevokes.filter { it.causal is RuleCausal.Recovery }.map { it.key }.toSet(), endorsements)
        } else {
            emptySet()
        }
        val revokes = liveRevokes.filter { revocation ->
            m == 7 || revocation.key !in recoveryRooted || revocation.causal is RuleCausal.Recovery ||
                (if (knobs.narrowRule7) revocation.proposer !in barred else revocation.proposer in recoveryRooted)
        }.let { rs -> if (m == 9) rs.filter { it.hash !in forkedHashes(set) } else rs }

        val forkedKeys = if (m == 9) forkedKeys(set) else emptySet()
        var retirements = statements.filter { it.hash in live }.filterIsInstance<RuleStatement.Retire<Int, Int>>()
        val removed = revokes.map { it.key }.toSet() + forkedKeys
        if (m == 10) retirements = retirements.filter { it.causal is RuleCausal.Recovery || it.proposer !in removed }
        val retired = retirements.isNotEmpty()
        val effectiveRemoved = if (m == 3) forkedKeys else removed
        val endorsementsHere = if (m == 9) endorsements.filter { it.hash !in forkedHashes(set) } else endorsements
        val keepRoots = if (m == 4) revokes.flatMap { it.keep }.filter { it !in removed }.toSet() else emptySet()
        val keys = if (retired) emptyMap() else paths(setOf(inc.first) + recoveryRoots + keepRoots, endorsementsHere, revokes, effectiveRemoved)
            .filterKeys { it !in recoveryCommitted }

        val abandons = statements.filter { it.hash in live }.filterIsInstance<RuleStatement.Abandon<Int, Int>>()
        val counted = buildSet {
            add(inc.hash)
            endorsementsHere.forEach { add(it.hash) }
            revokes.forEach { add(it.hash) }
            amends.forEach { add(it.hash) }
            retirements.forEach { add(it.hash) }
            abandons.forEach { add(it.hash) }
        }
        return KnobJudgement(keys, retired, counted, removed, if (retired) emptySet() else recoveryCommitted)
    }

    /** [Knobs.groundedF2]: the live recovery-signed statements no standing amendment in their own context grounds, in causal order. */
    private fun ungrounded(set: Set<Int>, live: Set<Int>, amends: List<RuleStatement.Amend<Int, Int>>, inc: RuleStatement.Inception<Int, Int>): Set<Int> {
        val amendHashes = amends.map { it.hash }.toSet()
        val standing = HashSet<Int>()
        val dropped = LinkedHashSet<Int>()
        for (h in ready) {
            if (h !in set || h !in live) continue
            val s = statement(h)
            val grounded = if (s.causal is RuleCausal.Recovery) {
                val ctx = ctx(h)
                val inCtx = amends.filter { it.hash in standing && it.hash in ctx }
                val committed = commitments(inc, inCtx).filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
                (s.coSigners + s.proposer).any { it in committed }
            } else {
                true
            }
            if (!grounded) dropped += h else if (h in amendHashes) standing += h
        }
        return dropped
    }

    private fun forkedHashes(set: Set<Int>): Set<Int> {
        val device = set.map(::statement).filter { it.causal is RuleCausal.Device }
        return device.groupBy { it.proposer to seqOf(it) }.values.filter { it.size > 1 }.flatten().map { it.hash }.toSet()
    }

    private fun forkedKeys(set: Set<Int>): Set<Int> {
        val device = set.map(::statement).filter { it.causal is RuleCausal.Device }
        return device.groupBy { it.proposer to seqOf(it) }.filter { it.value.size > 1 }.keys.map { it.first }.toSet()
    }

    private fun authorise(s: MuSt): Boolean {
        if (s is RuleStatement.Inception<Int, Int>) return false
        val ctx = ctx(s.hash)
        val verdict = judge(ctx)
        if (verdict.retired) return false
        if (m == 2 && s !is RuleStatement.Receipt) return true
        val recoverySigned = s.causal is RuleCausal.Recovery
        val device = s.causal as? RuleCausal.Device<Int, Int>
        val byRecovery = recoverySigned && (s.coSigners + s.proposer).any { it in verdict.recoveryCommitted }
        val byTrusted = device != null && verdict.keys[s.proposer] == Rank.Trusted
        return when (s) {
            is RuleStatement.Endorse -> byRecovery || byTrusted
            is RuleStatement.Revoke -> {
                val appearing = appears(ctx)
                val signerMayRevoke = byRecovery || (byTrusted && s.key !in everRecovery(ctx))
                signerMayRevoke && s.key in appearing && appearing.containsAll(s.keep)
            }
            is RuleStatement.Amend -> {
                val signers = s.coSigners + s.proposer
                val recoveryAmong = if (recoverySigned) byRecovery else signers.any { it in verdict.recoveryCommitted }
                val required = if (knobs.trustedCoSigners) verdict.keys.filterValues { it == Rank.Trusted }.keys else verdict.keys.keys
                val everyValidKey = device != null && required.isNotEmpty() && signers.containsAll(required)
                val removesRecovery = s.removed.any { it.role == Committed.Role.Recovery }
                if (removesRecovery) recoveryAmong else recoveryAmong || everyValidKey
            }
            is RuleStatement.Retire -> if (verdict.recoveryCommitted.isNotEmpty()) byRecovery else byTrusted
            is RuleStatement.Abandon -> {
                val amendment = byHash[s.abandoned] as? RuleStatement.Amend<Int, Int>
                device != null && amendment != null && amendment.proposer == s.proposer &&
                    amendment.hash in ctx && amendment.hash !in verdict.counted && s.proposer in verdict.keys
            }
            is RuleStatement.Inception, is RuleStatement.Receipt -> false
        }
    }

    private fun isLate(s: MuSt, grace: Long?, witnesses: List<Int>, revocations: List<RuleStatement.Revoke<Int, Int>>): Boolean {
        if (grace == null) return false
        val against = revocations.filter { it.key == s.proposer && it.hash != s.hash && s.hash !in down(it.hash) }
        return witnesses.any { witness ->
            val own = receiptOf(witness, s.hash)
            against.any { revocation ->
                val ofRevocation = receiptOf(witness, revocation.hash) ?: return@any false
                if (own == null) !knobs.receiptedLateOnly else own.seq > ofRevocation.seq && own.time - ofRevocation.time > grace
            }
        }
    }

    private fun receiptOf(witness: Int, of: Int): RuleStatement.Receipt<Int, Int>? =
        receipts.filter { it.witness == witness && it.of == of }.minWithOrNull(compareBy<RuleStatement.Receipt<Int, Int>> { it.seq }.thenBy { it.hash })

    private fun fallsWithItsSigners(amendment: RuleStatement.Amend<Int, Int>, revocations: List<RuleStatement.Revoke<Int, Int>>): Boolean {
        val ctx = ctx(amendment.hash)
        val signers = if (knobs.requiredSigners) requiredSignersOf(amendment, judge(ctx)) else amendment.coSigners + amendment.proposer
        val appearing = appears(ctx)
        return revocations.any { revocation ->
            val revokers = if (revocation.causal is RuleCausal.Recovery && !knobs.signerRevokes) revocation.coSigners + revocation.proposer else setOf(revocation.proposer)
            revocation.key in signers && revocation.hash !in ctx && revokers.any { it in appearing && it !in signers }
        }
    }

    /** [Knobs.requiredSigners]: the signers [authorise]'s amendment row could ask for in [verdict], its context's. */
    private fun requiredSignersOf(amendment: RuleStatement.Amend<Int, Int>, verdict: KnobJudgement): Set<Int> {
        val devices = if (amendment.causal !is RuleCausal.Device) {
            emptySet()
        } else if (knobs.trustedCoSigners) {
            verdict.keys.filterValues { it == Rank.Trusted }.keys
        } else {
            verdict.keys.keys
        }
        return (amendment.coSigners + amendment.proposer).filter { it in verdict.recoveryCommitted || it in devices }.toSet()
    }

    private fun commitments(inc: RuleStatement.Inception<Int, Int>, amends: List<RuleStatement.Amend<Int, Int>>): Set<Committed<Int>> =
        (inc.committed + amends.flatMap { it.added }) - amends.flatMap { it.removed }.toSet()

    private fun appears(set: Set<Int>): Set<Int> = set.map(::statement).flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> listOf(s.first) + s.committed.map { it.key }
            is RuleStatement.Endorse -> listOf(s.key)
            is RuleStatement.Amend -> s.added.map { it.key }
            else -> emptyList()
        }
    }.toSet()

    private fun everRecovery(set: Set<Int>): Set<Int> = set.map(::statement).flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> s.committed
            is RuleStatement.Amend -> s.added
            else -> emptySet()
        }.filter { it.role == Committed.Role.Recovery }.map { it.key }
    }.toSet()

    private fun reachable(from: Set<Int>, endorsements: List<RuleStatement.Endorse<Int, Int>>): Set<Int> {
        val reached = from.toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) if (e.proposer in reached && reached.add(e.key)) changed = true
        }
        return reached
    }

    private fun paths(roots: Set<Int>, endorsements: List<RuleStatement.Endorse<Int, Int>>, revokes: List<RuleStatement.Revoke<Int, Int>>, removed: Set<Int>): Map<Int, Rank> {
        val revocationsOf = revokes.groupBy { it.key }
        fun cut(from: Int, to: Int): Boolean = m != 5 && revocationsOf[from].orEmpty().any { to !in it.keep }
        val rank = HashMap<Int, Rank>()
        roots.filter { knobs.readingOne || it !in removed }.forEach { rank[it] = Rank.Trusted }
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) {
                // Reading 2 (the candidate): a removed key is never reached, so never carries.
                // Reading 1: it is reached along kept edges and carries; it is dropped from the answer below.
                if ((!knobs.readingOne && e.key in removed) || cut(e.proposer, e.key)) continue
                val carries = e.proposer in roots || rank[e.proposer] == Rank.Trusted
                if (!carries) continue
                val now = rank[e.key]
                if (now == null || (now == Rank.Ordinary && e.rank == Rank.Trusted)) {
                    rank[e.key] = e.rank
                    changed = true
                }
            }
        }
        return rank.filterKeys { it !in removed }.toList().sortedBy { it.first }.toMap()
    }

    private fun forks(): Set<Fork<Int, Int>> {
        val device = ready.map(::statement).mapNotNull { s -> s.dot?.let { s to it } }
        val byDot = device.groupBy({ it.second }, { it.first.hash })
        val sameDot = byDot.flatMap { (dot, hashes) ->
            val sorted = hashes.sorted()
            sorted.flatMapIndexed { i, a -> sorted.drop(i + 1).map { b -> Fork(dot.replica, a, b) } }
        }
        val brokenPrev = device.mapNotNull { (s, dot) ->
            val prev = prevOf(s)
            val intact = if (dot.seq == 1L) prev == null else prev?.let { byHash[it] }?.dot == RuleDot(dot.replica, dot.seq - 1)
            if (intact) return@mapNotNull null
            val predecessor = byDot[RuleDot(dot.replica, dot.seq - 1)]?.minOrNull()
            (predecessor ?: prev)?.let { Fork(dot.replica, it, s.hash) }
        }
        return (sameDot + brokenPrev).sortedWith(compareBy<Fork<Int, Int>> { it.key }.thenBy { it.first }.thenBy { it.second }).toSet()
    }

    private fun statement(hash: Int): MuSt = byHash[hash] ?: throw IllegalStateException("no statement $hash")
    private fun ctx(hash: Int): Set<Int> = ctxOf[hash] ?: throw IllegalStateException("$hash is held")
    private fun down(hash: Int): Set<Int> = downOf[hash] ?: throw IllegalStateException("$hash is held")
    private fun prevOf(s: MuSt): Int? = (s.causal as? RuleCausal.Device<Int, Int>)?.prev
    private fun seqOf(s: MuSt): Long = s.dot?.seq ?: 0L

    private fun unionSigners(copies: List<MuSt>, everRecovery: Set<Int>): MuSt {
        val kept = if (copies.first().causal is RuleCausal.Recovery) {
            copies.filter { it.proposer in everRecovery }.ifEmpty { copies }
        } else {
            val signer = copies.minOf { it.proposer }
            copies.filter { it.proposer == signer }
        }
        val proposer = kept.minOf { it.proposer }
        val coSigners = kept.flatMap { it.coSigners + it.proposer }.toSet() - proposer
        val merged = withSigners(kept.first { it.proposer == proposer }, proposer, coSigners)
        require(kept.all { withSigners(it, proposer, coSigners) == merged }) { "two layouts share hash ${merged.hash}" }
        return merged
    }
}
