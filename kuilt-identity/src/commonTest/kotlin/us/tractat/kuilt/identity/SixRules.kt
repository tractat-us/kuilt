package us.tractat.kuilt.identity

private typealias SxSt = RuleStatement<Int, Int>

/**
 * One way to break [SixRules], for the controls: each names the rule it weakens. With none, the
 * engine is the six rules as #3971's simplification pass words them.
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

    /** Beside the rules: a fork is never reported. */
    ForksUnreported,

    /** The honest write: sign from everything held, leaving nothing out. */
    HonestWriteFromEverything,

    /** The honest write's own path takes every endorsement of the writer's key, a thief's included. */
    OwnPathFromEveryEndorsement,
}

/**
 * The six-rule persona rules from #3971's simplification pass, as a separate engine rather than a
 * knob on the candidate's, because the structure differs: no strata, no rule 7, no amendments.
 * Each statement's standing is settled in its own context, and every verdict is a recursion on
 * contexts. Cross-checked against `simple3.als`'s `reachWorld` (`SeenEdge` + `Reach` + `NoRule7`
 * + `DeviceOnlyRevoke` + `F4OwnPath`); where the prose and that model differ, this follows the model.
 *
 * Only v1's statements exist: an inception with no witness and no grace window, endorse, revoke and
 * retire. v1 refuses an amendment, an abandon, a receipt and a witnessed or windowed inception when
 * it decodes them, so here they never enter the graph, and a statement naming one is held for ever.
 *
 * **Recovery methods** are the inception's commitments, the top rank, never valid keys themselves.
 * A key *has authority* in a context that holds the inception and no standing retirement when it is
 * one of them, or a device that context's verdict holds trusted.
 *
 * 1. *Standing.* A statement stands when its signer had authority for it in its own context.
 * 2. *Who signs what.* Endorse and revoke: any key with authority. Retire: a recovery method when
 *    the inception commits one, else any key with authority. Neither names a recovery method, and a
 *    revocation keeps only keys its context mentions (the Alloy model's `keep in appears[ctx]`).
 * 3. *Revocation.* A standing revocation of K kills an endorsement of K when it had seen it, when
 *    a recovery method signed it, or when its signer is trusted in the two contexts joined.
 * 4. *Validity.* Carriers are the roots (the first key, the recovery methods) and every key a
 *    trusted unkilled edge from a carrier reaches; a key is valid when an unkilled edge from a
 *    carrier reaches it, trusted when a trusted one does. A recovery method is never valid.
 * 5. *The first key.* Any standing revocation of it makes it never valid again, and cuts its edges
 *    except to the keys every such revocation keeps; a revoked first key still carries those.
 * 6. *Retirement.* A standing retirement leaves no key valid, and nothing stands on top of it.
 *
 * Every set is walked in hash or key order.
 */
internal class SixRules(val mutant: SixMutant? = null) : RuleSet {
    override fun valid(statements: List<SxSt>): Validity<Int, Int> = SixEngine(statements, mutant).validity()

    override fun authorityContext(statements: List<SxSt>, key: Int): List<Entry<Int, Int>> =
        SixEngine(statements, mutant).authorityContext(key, ownPath = null)

    /**
     * The honest write as the Alloy model states it (`Own.path`): [key]'s own path is the inception,
     * if it names [key] first, and the endorsements in [ownPath], the ones [key] was paired through.
     * A device knows its own pairings; it cannot tell from the graph alone, since a thief's
     * endorsement of it looks like any other and would carry the thief's statements into every
     * context it judges in (the review of #4005, finding 3).
     */
    fun authorityContext(statements: List<SxSt>, key: Int, ownPath: Set<Int>): List<Entry<Int, Int>> =
        SixEngine(statements, mutant).authorityContext(key, ownPath)

    /** Rule 3's killed endorsements in the whole graph: what P4's restatement watches stay killed. */
    fun killed(statements: List<SxSt>): Set<Int> = SixEngine(statements, mutant).killed()

    override fun toString(): String = if (mutant == null) "SixRules" else "SixRules[$mutant]"
}

private class SixJudgement(val hasInception: Boolean, val keys: Map<Int, Rank>, val retired: Boolean, val standing: Set<Int>, val killed: Set<Int>)

private val NO_PERSONA = SixJudgement(false, emptyMap(), false, emptySet(), emptySet())

private class SixEngine(input: Collection<SxSt>, private val mutant: SixMutant?) {
    private val v1: List<SxSt> = v1Admissible(input.toList())

    private val inception: RuleStatement.Inception<Int, Int>? = v1.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }
    private val recovery: Set<Int> = inception?.committed?.map { it.key }?.toSet() ?: emptySet()

    private val byHash: Map<Int, SxSt> = v1.filter { it !is RuleStatement.Inception || it === inception }
        .groupBy { it.hash }.toList().sortedBy { it.first }.associate { (hash, copies) -> hash to unionSigners(copies) }

    private val arrival: Map<Int, Int> = input.withIndex().associate { (i, s) -> s.hash to i }

    private val ready: List<Int> = computeReady()
    private val readySet: Set<Int> = ready.toSet()
    private val ctxOf = HashMap<Int, Set<Int>>()
    private val downOf = HashMap<Int, Set<Int>>()
    private val memo = HashMap<Set<Int>, SixJudgement>()
    private val standsMemo = HashMap<Int, Boolean>()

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
        val j = judge(readySet)
        return Validity(j.keys, j.retired, j.standing, byHash.keys - readySet, if (mutant == SixMutant.ForksUnreported) emptySet() else forks())
    }

    fun killed(): Set<Int> = judge(readySet).killed

    /**
     * The honest write: everything held, minus each statement that, taken with the statements that
     * made [key] a key (the inception naming it first, and the endorsements of it in [ownPath], or
     * every one when there is no path), leaves [key] without authority, closed under contexts. A
     * recovery method is made by the inception.
     */
    fun authorityContext(key: Int, ownPath: Set<Int>?): List<Entry<Int, Int>> {
        val remaining = if (mutant == SixMutant.HonestWriteFromEverything) {
            readySet
        } else {
            val made: Set<Int> = ready.filter { h ->
                when (val s = statement(h)) {
                    is RuleStatement.Inception -> s.first == key
                    is RuleStatement.Endorse -> s.key == key &&
                        (ownPath == null || mutant == SixMutant.OwnPathFromEveryEndorsement || h in ownPath)
                    else -> false
                }
            }.flatMapTo(HashSet()) { down(it) }
            ready.filter { h -> hasAuthority(key, judge(down(h) + made)) }.toSet()
        }
        val closed = ready.filter { it in remaining && remaining.containsAll(down(it)) }.map(::statement)
        return closed.groupBy { it.proposer }.toList().sortedBy { it.first }.map { (replica, own) ->
            val device = own.filter { it.causal is RuleCausal.Device<Int, Int> }
            val head = if (device.isNotEmpty()) {
                device.sortedWith(compareByDescending<SxSt> { seqOf(it) }.thenBy { it.hash }).first()
            } else {
                own.sortedWith(compareByDescending<SxSt> { down(it.hash).size }.thenBy { it.hash }).first()
            }
            Entry(replica, seqOf(head), head.hash)
        }
    }

    private fun hasAuthority(key: Int, j: SixJudgement): Boolean =
        j.hasInception && !j.retired && (key in recovery || j.keys[key] == Rank.Trusted)

    // ---- judging: a recursion on contexts ----

    private fun judge(set: Set<Int>): SixJudgement = memo[set] ?: judgeUncached(set).also { memo[set] = it }

    private fun judgeUncached(set: Set<Int>): SixJudgement {
        val inc = inception
        if (inc == null || inc.hash !in set) return NO_PERSONA
        val statements = set.sorted().map(::statement).filter { it !== inc }
        var standing = statements.filter(::stands)
        if (mutant == SixMutant.LaterRevocationVoids) {
            val revs = standing.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
            standing = standing.filter { s -> revs.none { r -> r !== s && r.key == s.proposer && s.hash !in down(r.hash) } }
        }
        val retired = standing.any { it is RuleStatement.Retire }
        val endorsements = standing.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
        val revocations = standing.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
        val revokedSigners = revocations.map { it.key }.toSet()
        val killed = endorsements.filter { e ->
            revocations.any { r ->
                r.key == e.key && kills(r, e) && !(mutant == SixMutant.KillJudgedInFullGraph && r.proposer in revokedSigners)
            }
        }.map { it.hash }.toSet()
        val keys = if (retired) emptyMap() else paths(inc.first, endorsements, killed, revocations)
        return SixJudgement(true, keys, retired, setOf(inc.hash) + standing.map { it.hash }, killed)
    }

    /** Rules 1 and 2, in [s]'s own context: settled once, so memoised per statement. */
    private fun stands(s: SxSt): Boolean = standsMemo.getOrPut(s.hash) {
        val ctx = ctx(s.hash)
        val here = judge(ctx)
        if (!here.hasInception || here.retired) return@getOrPut false
        val byRecovery = s.causal is RuleCausal.Recovery && (s.coSigners + s.proposer).any { it in recovery }
        val rank = if (s.causal is RuleCausal.Device) here.keys[s.proposer] else null
        val byDevice = rank == Rank.Trusted || (mutant == SixMutant.OrdinarySigns && rank != null)
        when (s) {
            is RuleStatement.Endorse -> (byRecovery || byDevice) && s.key !in recovery
            is RuleStatement.Revoke -> (byRecovery || byDevice) && s.key !in recovery && appears(ctx).containsAll(s.keep)
            is RuleStatement.Retire -> if (recovery.isNotEmpty() && mutant != SixMutant.DeviceRetiresWithRecovery) byRecovery else byRecovery || byDevice
            else -> false
        }
    }

    /** Rule 3: whether standing revocation [r] kills endorsement [e] of the same key. */
    private fun kills(r: RuleStatement.Revoke<Int, Int>, e: RuleStatement.Endorse<Int, Int>): Boolean = when {
        r.causal is RuleCausal.Recovery -> mutant != SixMutant.RecoveryRevocationKillsNothing
        e.hash in ctx(r.hash) -> true
        mutant == SixMutant.NoJoinedContext -> true
        else -> judge(ctx(r.hash) + ctx(e.hash)).keys[r.proposer] == Rank.Trusted
    }

    /** Rules 4 and 5 over the standing endorsements, [killed] excluded. */
    private fun paths(
        first: Int,
        endorsements: List<RuleStatement.Endorse<Int, Int>>,
        killed: Set<Int>,
        revocations: List<RuleStatement.Revoke<Int, Int>>,
    ): Map<Int, Rank> {
        val ofFirst = revocations.filter { it.key == first }
        val dead = ofFirst.isNotEmpty()
        fun cut(e: RuleStatement.Endorse<Int, Int>) = e.proposer == first && ofFirst.any { mutant == SixMutant.NoFirstKeyKeep || e.key !in it.keep }
        val live = endorsements.filter { it.hash !in killed && !cut(it) }
        val carrying = if (mutant == SixMutant.KilledKeysCarry) endorsements.filter { !cut(it) } else live
        val carriers = (listOf(first) + recovery.sorted()).toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            for (e in carrying) if (e.rank == Rank.Trusted && e.proposer in carriers && carriers.add(e.key)) changed = true
        }
        val gone = buildSet {
            if (dead) add(first)
            addAll(recovery)
            if (mutant == SixMutant.KilledKeysCarry) addAll(endorsements.filter { it.hash in killed }.map { it.key } - live.map { it.key }.toSet())
        }
        val rank = HashMap<Int, Rank>()
        for (e in carrying) if (e.proposer in carriers && e.key !in gone) {
            if (e.rank == Rank.Trusted || rank[e.key] == null) rank[e.key] = e.rank
        }
        if (!dead) rank[first] = Rank.Trusted
        if (mutant == SixMutant.FirstEdgeRank) {
            for (k in rank.keys.toList().filter { it != first }) {
                rank[k] = carrying.filter { it.key == k && it.proposer in carriers }.minBy { arrival[it.hash] ?: Int.MAX_VALUE }.rank
            }
        }
        return rank.toList().sortedBy { it.first }.toMap()
    }

    /** Keys a set mentions: the first key, every committed key, every endorsed key. */
    private fun appears(set: Set<Int>): Set<Int> = set.sorted().map(::statement).flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> listOf(s.first) + s.committed.map { it.key }
            is RuleStatement.Endorse -> listOf(s.key)
            else -> emptyList()
        }
    }.toSet()

    // ---- holding and forks: unchanged from the candidate ----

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

    private fun dependenciesReady(s: SxSt, done: Set<Int>): Boolean {
        val namedReady = s.causal.context.all { entry ->
            val named = byHash[entry.hash]
            named != null && named.hash in done && names(entry, named)
        }
        val prev = prevOf(s)
        return namedReady && (prev == null || prev in done)
    }

    private fun names(entry: Entry<Int, Int>, named: SxSt): Boolean = when (val causal = named.causal) {
        is RuleCausal.Device -> named.proposer == entry.replica && causal.seq == entry.seq
        is RuleCausal.Recovery -> entry.seq == 0L && (named.proposer == entry.replica || entry.replica in named.coSigners)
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
            // With neither a predecessor nor a `prev`, the statement is its own evidence (the
            // candidate drops this case: the review of #4005's P9 finding).
            Fork(dot.replica, predecessor ?: prev ?: s.hash, s.hash)
        }
        return (sameDot + brokenPrev).sortedWith(compareBy<Fork<Int, Int>> { it.key }.thenBy { it.first }.thenBy { it.second }).toSet()
    }

    /** One statement per layout hash, signers unioned; a recovery copy whose first signer is no recovery method is dropped. */
    private fun unionSigners(copies: List<SxSt>): SxSt {
        val kept = if (copies.first().causal is RuleCausal.Recovery) {
            copies.filter { it.proposer in recovery }.ifEmpty { copies }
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

    private fun statement(hash: Int): SxSt = byHash[hash] ?: throw IllegalStateException("no statement $hash")
    private fun ctx(hash: Int): Set<Int> = ctxOf[hash] ?: throw IllegalStateException("$hash is held")
    private fun down(hash: Int): Set<Int> = downOf[hash] ?: throw IllegalStateException("$hash is held")
    private fun prevOf(s: SxSt): Int? = (s.causal as? RuleCausal.Device<Int, Int>)?.prev
    private fun seqOf(s: SxSt): Long = s.dot?.seq ?: 0L
}

/**
 * What v1 admits of [statements]: no amendment, abandon or receipt, and no inception with a witness
 * or a grace window. A fixed graph is checked on this, so the properties never read a statement v1
 * would have refused at decode.
 */
internal fun v1Admissible(statements: List<SxSt>): List<SxSt> = statements.filter { s ->
    when (s) {
        is RuleStatement.Inception -> s.graceWindowMillis == null && s.committed.all { it.role == Committed.Role.Recovery }
        is RuleStatement.Endorse, is RuleStatement.Revoke, is RuleStatement.Retire -> true
        is RuleStatement.Amend, is RuleStatement.Abandon, is RuleStatement.Receipt -> false
    }
}

/**
 * Why an Acts failure under [SixRules] happened, from its [detail]:
 * - `dead first key`: the key is the inception's first, and a standing revocation of it counts. Rule 5
 *   (and the Alloy model's `- dead`) keeps it out for good, re-endorsed or not.
 * - `trusted only by the thief`: no honest key endorsed it as trusted, so its own path gives it no
 *   authority to sign with; the owner never stood behind it as trusted.
 * - `removed by recovery`: a recovery method revoked the key, and rule 3 lets that kill every
 *   endorsement of it, later ones included.
 * - `re-endorsed while its revoker stood`: an honest endorsement of the key saw a counted
 *   revocation of it, and rule 3 killed it, because its signer was still trusted in the two
 *   contexts joined. Removing the revoker afterwards does not revive it: the recovery method has to
 *   revoke the revoker first, then endorse.
 * - `recovery method`: a recovery method's fresh endorsement does not count.
 * - `the honest write's union`: every statement in the writer's context passes the honest write
 *   alone, and their union leaves it untrusted (`SixRulesGraphs.honestWriteUnion`).
 * - `other`: none of these, and so a finding.
 */
internal fun actsCause(rules: RuleSet, six: SixRules, graph: List<SxSt>, cast: Map<Int, KeyRole>, beforeTheft: Set<Int>, detail: String): String {
    if (detail.startsWith("recovery method")) return "recovery method"
    val key = Regex("^owner key (\\d+) ").find(detail)?.groupValues?.get(1)?.toInt() ?: return "other"
    val v = rules.valid(graph)
    val revocations = graph.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { it.key == key && it.hash in v.counted }
    val first = graph.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }?.first
    return when {
        key == first && revocations.isNotEmpty() -> "dead first key"
        key != first && graph.none { it is RuleStatement.Endorse && it.key == key && it.rank == Rank.Trusted && (cast[it.proposer]?.honest == true || it.hash in beforeTheft) } ->
            "trusted only by the thief"
        revocations.any { it.causal is RuleCausal.Recovery } -> "removed by recovery"
        reEndorsedWhileRevokerStood(six, graph, key, revocations, cast, beforeTheft) -> "re-endorsed while its revoker stood"
        honestWriteUnion(six, graph, key, cast, beforeTheft) -> "the honest write's union"
        else -> "other"
    }
}

/**
 * The honest write keeps each statement the writer is trusted beside, one at a time, as the Alloy
 * model's `wp = t.ctx + t + Own.path` does. Two statements can each pass alone and, together, leave
 * the writer with no live path: its context is not empty, yet the writer is not trusted in it.
 */
private fun honestWriteUnion(six: SixRules, graph: List<SxSt>, key: Int, cast: Map<Int, KeyRole>, beforeTheft: Set<Int>): Boolean {
    val own = graph.filter { it is RuleStatement.Endorse && it.key == key && (cast[it.proposer]?.honest == true || it.hash in beforeTheft) }.map { it.hash }.toSet()
    val cl = Closures(graph).ofEntries(six.authorityContext(graph, key, own))
    return cl.isNotEmpty() && six.valid(graph.filter { it.hash in cl }).keys[key] != Rank.Trusted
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

/**
 * Why a P5 failure under [SixRules] happened:
 * - `a later theft`: a stolen key the recovery method never revoked, a second device the thief
 *   took after recovery, revoked N. The Alloy model's `recoveryK` leaves this out (every statement
 *   but the recovery's is the thief's), and the six rules let a trusted key revoke N here, where
 *   V3e's narrowed rule 7 bars a revocation of a key recovery restored.
 * - `other`: recovery answered every theft and N still fell, and so a finding.
 */
internal fun p5Cause(graph: List<SxSt>, cast: Map<Int, KeyRole>): String {
    val stolen = cast.filterValues { it == KeyRole.Stolen }.keys
    val revokedByRecovery = graph.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { it.causal is RuleCausal.Recovery }.map { it.key }.toSet()
    return if (stolen.any { it !in revokedByRecovery }) "a later theft" else "other"
}

/**
 * Why a P11 divergence under [SixRules] happened, given that [HonestReference] still embeds rule 7,
 * Reading 1 and "removal is permanent": `rule 7` (the reference refuses a revocation of a
 * recovery-rooted key), `re-endorsement` (it refuses endorsing a revoked key, which rule 3 now
 * allows afresh), `Reading 1` (the reference agrees once every revocation of a non-first key keeps
 * nothing), or `other`, a real disagreement.
 */
internal fun p11Cause(rules: RuleSet, graph: List<SxSt>, run: HonestRun): String {
    val refusal = try {
        HonestReference.valid(run)
        null
    } catch (refused: IllegalArgumentException) {
        refused.message.orEmpty()
    }
    if (refusal != null) {
        return when {
            "rule 7" in refusal -> "rule 7"
            "removal is permanent" in refusal -> "re-endorsement"
            else -> "other (refused: $refusal)"
        }
    }
    val first = (run.actions.first() as HonestAction.Incept).key
    val readingTwo = HonestRun(run.actions.map { if (it is HonestAction.Revoke && it.key != first) it.copy(keep = emptySet()) else it })
    val want = try {
        HonestReference.valid(readingTwo)
    } catch (_: IllegalArgumentException) {
        return "other"
    }.filterValues { it != ReferenceRank.RECOVERY }.mapValues { if (it.value == ReferenceRank.TRUSTED) Rank.Trusted else Rank.Ordinary }
    return if (rules.valid(graph).keys == want) "Reading 1" else "other"
}
