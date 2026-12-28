package us.tractat.kuilt.identity

/**
 * The rank of a persona device key (spec Decided 19). Only a trusted key may endorse or revoke; an
 * ordinary key can only act in rooms. Trusted outranks ordinary wherever two paths disagree.
 */
internal enum class Rank { Trusted, Ordinary }

/** A key a persona has committed to: a recovery method or a witness (spec § Statements). */
internal data class Committed<K>(val key: K, val role: Role) {
    enum class Role { Recovery, Witness }
}

/**
 * A signing key's `seq`-th statement: the dot of spec Decided 27. Device keys count from 1. A
 * statement never carries one: its dot is its proposer and its [RuleCausal.Device.seq], read
 * through [RuleStatement.dot], so a key cannot sign at another key's dot.
 */
internal data class RuleDot<K>(val replica: K, val seq: Long)

/** The dot of a device-signed statement, whose replica is always its proposer; null if recovery-signed. */
internal val <K, H> RuleStatement<K, H>.dot: RuleDot<K>?
    get() = (causal as? RuleCausal.Device<K, H>)?.let { RuleDot(proposer, it.seq) }

/**
 * One context entry: `replica`'s statements 1 to [seq], where the statement at [seq] hashes to
 * [hash]. A recovery-signed statement has no dot, so an entry naming one carries `seq` 0.
 */
internal data class Entry<K, H>(val replica: K, val seq: Long, val hash: H)

/** What a statement had seen when it was signed (spec Decided 27). */
internal sealed interface RuleCausal<K, H> {
    val context: List<Entry<K, H>>

    /**
     * A device-signed statement: its proposer's `seq`, the hash of the proposer's statement at
     * `seq - 1`, and a context. The replica is the proposer by construction (no field to disagree).
     */
    data class Device<K, H>(
        val seq: Long,
        val prev: H?,
        override val context: List<Entry<K, H>>,
    ) : RuleCausal<K, H>

    /**
     * A recovery-signed statement: a context only, no dot, so it never forks. [reveals] is the device
     * key behind the recovery method that signed it: the key a passkey's assertion names, which the
     * statement reveals (#4066). It is null for a P-256 recovery method, whose key is the method
     * itself and never a device.
     */
    data class Recovery<K, H>(override val context: List<Entry<K, H>>, val reveals: K?) : RuleCausal<K, H>
}

/**
 * One statement of a persona's graph, reduced to what the rules read. [hash] is the hash of the
 * statement's layout, [proposer] its first signer and [coSigners] every other signer.
 */
internal sealed interface RuleStatement<K, H> {
    val hash: H
    val causal: RuleCausal<K, H>
    val proposer: K
    val coSigners: Set<K>

    /**
     * The persona's first statement: its first key's dot `(first, 1)`, with no `prev` and no context.
     * [coSigners] is what a copy carries beside the first key's signature; it never means anything
     * (ruling B on #3971), and the checker sets it only to show that.
     */
    data class Inception<K, H>(
        override val hash: H,
        val first: K,
        val committed: Set<Committed<K>>,
        val graceWindowMillis: Long?,
        override val coSigners: Set<K> = emptySet(),
    ) : RuleStatement<K, H> {
        override val causal: RuleCausal<K, H> get() = RuleCausal.Device(1, null, emptyList())
        override val proposer: K get() = first
    }

    data class Endorse<K, H>(
        override val hash: H,
        override val causal: RuleCausal<K, H>,
        override val proposer: K,
        override val coSigners: Set<K>,
        val key: K,
        val rank: Rank,
    ) : RuleStatement<K, H>

    data class Revoke<K, H>(
        override val hash: H,
        override val causal: RuleCausal<K, H>,
        override val proposer: K,
        override val coSigners: Set<K>,
        val key: K,
        val keep: Set<K>,
    ) : RuleStatement<K, H>

    data class Amend<K, H>(
        override val hash: H,
        override val causal: RuleCausal<K, H>,
        override val proposer: K,
        override val coSigners: Set<K>,
        val added: Set<Committed<K>>,
        val removed: Set<Committed<K>>,
    ) : RuleStatement<K, H>

    data class Retire<K, H>(
        override val hash: H,
        override val causal: RuleCausal<K, H>,
        override val proposer: K,
        override val coSigners: Set<K>,
    ) : RuleStatement<K, H>

    /**
     * An amendment's proposer giving it up. It voids [abandoned] only if that amendment does not count
     * where the abandon was signed and the proposer is still valid there; either way it spends its own dot.
     */
    data class Abandon<K, H>(
        override val hash: H,
        override val causal: RuleCausal<K, H>,
        override val proposer: K,
        override val coSigners: Set<K>,
        val abandoned: H,
    ) : RuleStatement<K, H>

    /**
     * A witness's receipt for statement [of], with the witness's own sequence number and clock. It
     * sits outside the causal order: never held, never named by a context, never counted.
     */
    data class Receipt<K, H>(
        override val hash: H,
        val witness: K,
        val of: H,
        val seq: Long,
        val time: Long,
    ) : RuleStatement<K, H> {
        override val causal: RuleCausal<K, H> get() = RuleCausal.Recovery(emptyList(), reveals = null)
        override val proposer: K get() = witness
        override val coSigners: Set<K> get() = emptySet()
    }
}

/**
 * Evidence of equivocation (spec Decided 28): one key, one dot, two layouts; or a statement whose
 * `prev` does not name its signer's statement at `seq - 1`, where [first] is that statement and
 * [second] the statement that broke the chain. When the signer has no statement at `seq - 1`,
 * [first] is whatever `prev` named, and null when `prev` is empty: a statement at `seq` 2 or later
 * with no `prev` is its own evidence (rule 9; the review of #4005).
 */
internal data class Fork<K, H>(val key: K, val first: H?, val second: H)

/**
 * The verdict on a set of statements. [keys] are the valid device keys with their ranks (recovery
 * methods are roots, not devices, and are not listed). [counted] are the statements that count,
 * [held] those still waiting on their context, [forks] the equivocation evidence among the rest,
 * and [killed] the standing endorsements that carry nothing, with [killedBy] the standing statements
 * that kill each, in hash order: a revocation (rule 3), or a reveal of the endorsed key (#4066). Only
 * the shipped engine fills [killed] and [killedBy]; the rejected rule sets the checker keeps leave
 * them empty, and nothing reads them from them.
 */
internal data class Validity<K, H>(
    val keys: Map<K, Rank>,
    val retired: Boolean,
    val counted: Set<H>,
    val held: Set<H>,
    val forks: Set<Fork<K, H>>,
    val killed: Set<H> = emptySet(),
    val killedBy: Map<H, List<H>> = emptyMap(),
)

/**
 * The persona rules: the six rules #3971 adopted (S1), over any key type [K] and hash type [H].
 * One engine, shipped and checked: [PersonaGraph] judges real statements with it, and the model
 * checker in this module's tests runs the same code. A [SixMutant] only weakens a rule for one of
 * the checker's controls; shipped code never passes one.
 *
 * **What v1 admits** ([v1Admissible]). An inception with no witness and no grace window, and
 * endorsements, revocations and retirements. The format also carries amendments, abandons, receipts,
 * witnesses and a grace window, and v1 refuses all of them, so here they never enter the graph
 * (#3971 S2–S4). A statement whose context names a refused one is held for ever. Each kind v1 judges
 * has one signer, its proposer: copies collapse by hash and any other signature on them is
 * discarded, never a reason to refuse ([Layouts], ruling B on #3971).
 *
 * **Holding.** A context entry `(r, n, h)` names the statement `h`, which must be `r`'s statement
 * at `n` (a recovery-signed statement is named with `n = 0`), and everything below it: its own
 * context and its `prev` chain. A statement is held until every statement its context names, and
 * its `prev`, has arrived and is itself not held. A held statement is never judged.
 *
 * **Judging.** A statement's *context* is what its signer had seen. A key *has authority* in a
 * context that holds the inception and no standing retirement when it is one of the inception's
 * recovery methods, or a device that context's verdict holds trusted. Every verdict is a recursion
 * on contexts, which are strict prefixes, so it ends; it is memoised per set.
 *
 * 1. *Standing.* A statement stands when its signer had authority for it in its own context.
 *    Nothing that arrives later changes that.
 * 2. *Who signs what.* Endorse and revoke: any key with authority. Retire: a recovery method when
 *    the inception commits one, else any key with authority. Neither endorses nor revokes a
 *    recovery method, and a revocation keeps only keys its context mentions. An ordinary key signs
 *    nothing.
 * 3. *Revocation.* A standing revocation of `K` kills an endorsement of `K` when it had seen it, when
 *    a recovery method signed it, or when its signer is trusted in the two statements' contexts
 *    joined. A killed endorsement stays killed.
 * 4. *Validity.* Carriers are the roots (the first key and the recovery methods) and every key a
 *    trusted, standing, unkilled endorsement from a carrier reaches. A key is valid when such an
 *    endorsement from a carrier reaches it, and trusted when a trusted one does. A recovery method
 *    is never itself a valid key.
 * 5. *Replacing the first key.* A standing revocation of the first key makes it never valid again
 *    and cuts its endorsements, except of the keys every such revocation keeps, which it still
 *    carries. `keep` has no other effect (#3971 Q5, Reading 2).
 * 6. *Retirement.* A standing retirement leaves no key valid, and nothing stands on top of it.
 *
 * **Reveals (#4066).** A recovery method committed as a passkey has a device key behind it, which
 * each statement it signs reveals ([RuleCausal.Recovery.reveals]). The device and recovery roles are
 * disjoint, by three refusals and a kill. A reveal of the first key never stands (#4025). A reveal
 * does not stand when a standing endorsement of the key it reveals is in its context, and an
 * endorsement does not stand when a standing reveal of its key is in its context. A standing reveal
 * kills every endorsement of its key, in any set that holds it; that is how an endorsement and a
 * reveal that never saw each other resolve, in either arrival order.
 *
 * **Beside the rules.** The honest write is [authorityContext], and a recovery method's is
 * [recoveryContext]. Equivocation is reported as a [Fork] and never judged: each fork stands or
 * falls in its own context like any other statement.
 *
 * Every set is walked in hash or key order.
 */
internal object PersonaRules {
    fun <K : Comparable<K>, H : Comparable<H>> valid(statements: Collection<RuleStatement<K, H>>): Validity<K, H> =
        PersonaEngine(statements, null).validity()

    /**
     * The honest write: the context [key] signs its next statement from. It is a check on the union
     * of what the device has seen and signed (#3971 S1). It starts from what made [key] a key (the
     * inception, and the endorsements of [key] in [ownPath], or every endorsement of [key] when
     * [ownPath] is null) and every statement [key] has signed. If [key] has no authority there, it
     * keeps nothing more: a join cannot grant authority it lacked (ruling A on #3971). Otherwise it
     * adds each other statement it holds, in causal order, with everything below it, only when
     * [key] still has authority in the union of what it has kept so far and that statement. One
     * entry per kept statement that nothing else kept lies above: usually one per replica, its
     * head, but both sides of a fork, or two recovery-signed statements by one key, when the writer
     * kept both.
     *
     * [ownPath] is the device's own pairings: it knows which endorsements made it a key, and a
     * thief's endorsement of it looks like any other (the review of #4005, finding 3).
     */
    fun <K : Comparable<K>, H : Comparable<H>> authorityContext(
        statements: Collection<RuleStatement<K, H>>,
        key: K,
        ownPath: Set<H>? = null,
    ): List<Entry<K, H>> = PersonaEngine(statements, null).authorityContext(key, ownPath)

    /**
     * A recovery method's honest write (option B, ruled on #4066): [authorityContext] for a writer
     * that has authority as a recovery method until the persona retires, leaving out every statement
     * that gives [reveals], the device key behind it, a device role. That is every standing
     * endorsement of [reveals], and everything that saw one, as a revoked device's write leaves out
     * its revoker: otherwise the reveal its statement makes would not stand. [reveals] is null for a
     * P-256 method, which writes all it holds. [method] is null for a passkey nothing has revealed,
     * which is known by its commitment only once it signs, and so has signed nothing here.
     */
    fun <K : Comparable<K>, H : Comparable<H>> recoveryContext(
        statements: Collection<RuleStatement<K, H>>,
        method: K?,
        reveals: K?,
    ): List<Entry<K, H>> = PersonaEngine(statements, null).recoveryContext(method, reveals)

    /** The endorsements that carry nothing in the whole set: rule 3's kills, and #4066's. */
    fun <K : Comparable<K>, H : Comparable<H>> killed(statements: Collection<RuleStatement<K, H>>): Set<H> =
        PersonaEngine(statements, null).killed()
}

/** [this] as its layout fixes it: the statement with no signer but its proposer. */
internal fun <K, H> RuleStatement<K, H>.layout(): RuleStatement<K, H> = when (this) {
    is RuleStatement.Inception -> copy(coSigners = emptySet())
    is RuleStatement.Endorse -> copy(coSigners = emptySet())
    is RuleStatement.Revoke -> copy(coSigners = emptySet())
    is RuleStatement.Amend -> copy(coSigners = emptySet())
    is RuleStatement.Retire -> copy(coSigners = emptySet())
    is RuleStatement.Abandon -> copy(coSigners = emptySet())
    is RuleStatement.Receipt -> this
}

/**
 * A persona graph as the v1 engine reads it: one layout per hash, in hash order, and no signer list.
 * Signer arity is a property of the kind (ruling B on #3971): every kind v1 judges has one signer,
 * its proposer, and a co-signature on it never means anything, in any version. So copies collapse
 * by hash first and lose their co-signers as they do, and the only way to build one is [of]: the
 * engine has no field a stranger's signature could reach.
 *
 * [arrival] is each hash's first position in the input, for [SixMutant.FirstEdgeRank] alone.
 */
internal class Layouts<K, H> private constructor(val byHash: Map<H, RuleStatement<K, H>>, val arrival: Map<H, Int>) {
    companion object {
        /** Collapses [copies] by hash. Two copies of one hash with different layouts are a hash collision, and throw. */
        fun <K, H : Comparable<H>> of(copies: Collection<RuleStatement<K, H>>): Layouts<K, H> {
            val arrival = LinkedHashMap<H, Int>()
            copies.forEachIndexed { i, s -> arrival.getOrPut(s.hash) { i } }
            val byHash = copies.groupBy { it.hash }.toList().sortedBy { it.first }.associate { (hash, same) ->
                val layouts = same.map { it.layout() }
                require(layouts.all { it == layouts.first() }) { "two layouts share hash $hash" }
                hash to layouts.first()
            }
            return Layouts(byHash, arrival)
        }
    }
}

/**
 * What v1 admits of [layouts]: no amendment, abandon or receipt, and no inception with a witness or
 * a grace window (#3971 S2–S4). It reads the layout only, never a signer list: a co-signed copy of a
 * statement is that statement (ruling B on #3971).
 */
internal fun <K, H> v1Admissible(layouts: Collection<RuleStatement<K, H>>): List<RuleStatement<K, H>> = layouts.filter { s ->
    when (s) {
        is RuleStatement.Inception -> s.graceWindowMillis == null && s.committed.all { it.role == Committed.Role.Recovery }
        is RuleStatement.Endorse, is RuleStatement.Revoke, is RuleStatement.Retire -> true
        is RuleStatement.Amend, is RuleStatement.Abandon, is RuleStatement.Receipt -> false
    }
}

/** One set's verdict. [revealed] is each key a standing statement here reveals, with those statements' hashes. */
private class PersonaJudgement<K, H>(
    val hasInception: Boolean,
    val keys: Map<K, Rank>,
    val retired: Boolean,
    val standing: Set<H>,
    val killed: Set<H>,
    val revealed: Map<K, List<H>>,
)

/**
 * The engine behind [PersonaRules], over [Layouts]: copies collapse by hash, and lose every signer
 * but the proposer, before admissibility or any rule reads them. [mutant], for the checker's
 * controls only, weakens one rule.
 */
internal class PersonaEngine<K : Comparable<K>, H : Comparable<H>>(layouts: Layouts<K, H>, private val mutant: SixMutant?) {
    constructor(copies: Collection<RuleStatement<K, H>>, mutant: SixMutant?) : this(Layouts.of(copies), mutant)

    private val v1: List<RuleStatement<K, H>> = v1Admissible(layouts.byHash.values)

    private val inception: RuleStatement.Inception<K, H>? =
        v1.filterIsInstance<RuleStatement.Inception<K, H>>().minByOrNull { it.hash }

    private val recovery: Set<K> = inception?.committed?.map { it.key }?.toSet() ?: emptySet()

    /** One layout per hash, in hash order. A second inception is another persona. */
    private val byHash: Map<H, RuleStatement<K, H>> = v1
        .filter { it !is RuleStatement.Inception || it.hash == inception?.hash }
        .associateBy { it.hash }

    private val arrival: Map<H, Int> = layouts.arrival

    private val ready: List<H> = computeReady()
    private val readySet: Set<H> = ready.toSet()
    private val ctxOf = HashMap<H, Set<H>>()
    private val downOf = HashMap<H, Set<H>>()
    private val memo = HashMap<Set<H>, PersonaJudgement<K, H>>()
    private val standsMemo = HashMap<H, Boolean>()

    init {
        for (hash in ready) {
            val s = statement(hash)
            val ctx = LinkedHashSet<H>()
            for (entry in s.causal.context) ctx += down(entry.hash)
            ctxOf[hash] = ctx
            val down = LinkedHashSet<H>(ctx)
            prevOf(s)?.let { down += down(it) }
            down += hash
            downOf[hash] = down
        }
    }

    fun validity(): Validity<K, H> {
        val j = judge(readySet)
        val forks = if (mutant == SixMutant.ForksUnreported) emptySet() else forks()
        return Validity(j.keys, j.retired, j.standing, byHash.keys - readySet, forks, j.killed, killedBy(j))
    }

    /**
     * For each endorsement [j] holds killed, every standing statement that kills it, in hash order:
     * each revocation that kills it (rule 3), and each reveal of its key (#4066). Each reads only the
     * two statements and their contexts, so a statement listed here kills the endorsement in every
     * set holding both, which is what a proof needs to know; it is read once, on the whole set, and
     * the judgements it asks for are mostly memoised already.
     */
    private fun killedBy(j: PersonaJudgement<K, H>): Map<H, List<H>> {
        val revocations = j.standing.sorted().map(::statement).filterIsInstance<RuleStatement.Revoke<K, H>>()
        val revokedSigners = revocations.map { it.key }.toSet()
        val byKey = revocations.groupBy { it.key }
        return j.killed.sorted().associateWith { hash ->
            val e = statement(hash) as RuleStatement.Endorse<K, H>
            val revokedBy = byKey[e.key].orEmpty()
                .filter { r -> kills(r, e) && !(mutant == SixMutant.KillJudgedInFullGraph && r.proposer in revokedSigners) }
                .map { it.hash }
            (revokedBy + j.revealed[e.key].orEmpty()).sorted()
        }
    }

    fun killed(): Set<H> = judge(readySet).killed

    /**
     * Whether [key] has authority in the context [authorityContext] gives it: whether an
     * endorsement or revocation it signs from there stands (rule 1). That context always holds the
     * inception, so its being non-empty says nothing about authority.
     */
    fun writesWithAuthority(key: K, ownPath: Set<H>?): Boolean = hasAuthority(key, judge(kept(Writer.Keyed(key, ownPath))))

    /** Whether the recovery method [method] has authority in the context [recoveryContext] gives it: not once it has retired the persona. */
    fun recoveryWritesWithAuthority(method: K, reveals: K?): Boolean {
        val writer: Writer<K, H> = Writer.Recovery(method, reveals)
        return authority(writer, judge(kept(writer)))
    }

    private fun kept(writer: Writer<K, H>): Set<H> = when (mutant) {
        SixMutant.HonestWriteFromEverything -> readySet
        SixMutant.HonestWritePerStatement -> perStatement(writer)
        else -> union(writer)
    }

    fun authorityContext(key: K, ownPath: Set<H>?): List<Entry<K, H>> = entriesOf(kept(Writer.Keyed(key, ownPath)))

    fun recoveryContext(method: K?, reveals: K?): List<Entry<K, H>> = entriesOf(kept(Writer.Recovery(method, reveals)))

    private fun entriesOf(kept: Set<H>): List<Entry<K, H>> {
        val closed = ready.filter { it in kept && kept.containsAll(down(it)) }
        // One entry per kept statement nothing else kept lies above: usually one per replica, its
        // head, but both sides of a fork or a broken chain when the writer kept both, since the
        // newest seq need not cover the other. Each names its replica's statement at its own seq
        // (0 if recovery-signed), which is what `names` accepts, so nothing signed from it is held.
        val covered = closed.flatMapTo(HashSet()) { h -> down(h) - h }
        return closed.filter { it !in covered }.map(::statement)
            .sortedWith(compareBy<RuleStatement<K, H>> { it.proposer }.thenBy { it.hash })
            .map { Entry(it.proposer, seqOf(it), it.hash) }
    }

    private fun madeBy(key: K?, ownPath: Set<H>?, h: H, s: RuleStatement<K, H>): Boolean =
        s is RuleStatement.Endorse && s.key == key && (ownPath == null || mutant == SixMutant.OwnPathFromEveryEndorsement || h in ownPath)

    /**
     * The honest write on the union, as [PersonaRules.authorityContext] and
     * [PersonaRules.recoveryContext] state it, over the statements [writer] may write at all.
     */
    private fun union(writer: Writer<K, H>): Set<H> {
        val inc = inception ?: return emptySet()
        val key = writer.key
        val ownPath = (writer as? Writer.Keyed<K, H>)?.ownPath
        val writable = writable(writer)
        var kept: Set<H> = LinkedHashSet<H>().apply {
            add(inc.hash)
            for (h in ready) {
                val s = statement(h)
                if (!writable(h)) continue
                if (madeBy(key, ownPath, h, s) || (s !is RuleStatement.Inception && s.proposer == key)) addAll(down(h))
            }
        }
        // Ruling A on #3971: authority before the join. A device with no authority in what made it
        // a key keeps nothing more, since a join cannot grant authority the device lacked; once it
        // has authority, each join is kept only while the device still has it.
        if (!authority(writer, judge(kept))) return kept
        for (h in ready) {
            if (h in kept || !writable(h)) continue
            val joined = kept + down(h)
            if (authority(writer, judge(joined))) kept = joined
        }
        return kept
    }

    /**
     * Whether [writer] may write a statement into its context at all (option B, ruled on #4066): a
     * recovery method with a device key behind it leaves out every statement that saw a standing
     * endorsement of that key, the key's own included. The set it allows is closed under contexts.
     * Anyone else may write all it holds.
     */
    private fun writable(writer: Writer<K, H>): (H) -> Boolean {
        val behind = (writer as? Writer.Recovery<K, H>)?.reveals
        if (behind == null || mutant == SixMutant.RevealUnchecked || mutant == SixMutant.RecoveryWritesAll) return { true }
        return { h -> down(h).none { d -> statement(d).let { it is RuleStatement.Endorse && it.key == behind && stands(it) } } }
    }

    /** The honest write #4006 checked: each statement on its own, with what made [writer]'s key a key. */
    private fun perStatement(writer: Writer<K, H>): Set<H> {
        val key = writer.key
        val ownPath = (writer as? Writer.Keyed<K, H>)?.ownPath
        val made: Set<H> = ready.filter { h ->
            val s = statement(h)
            (s is RuleStatement.Inception && s.first == key) || madeBy(key, ownPath, h, s)
        }.flatMapTo(HashSet()) { down(it) }
        return ready.filter { h -> authority(writer, judge(down(h) + made)) }.toSet()
    }

    private fun authority(writer: Writer<K, H>, j: PersonaJudgement<K, H>): Boolean = when (writer) {
        is Writer.Keyed -> hasAuthority(writer.key, j)
        is Writer.Recovery -> j.hasInception && !j.retired
    }

    private fun hasAuthority(key: K, j: PersonaJudgement<K, H>): Boolean =
        j.hasInception && !j.retired && (key in recovery || j.keys[key] == Rank.Trusted)

    // ---- judging: a recursion on contexts ----

    private fun judge(set: Set<H>): PersonaJudgement<K, H> = memo[set] ?: judgeUncached(set).also { memo[set] = it }

    private fun judgeUncached(set: Set<H>): PersonaJudgement<K, H> {
        val inc = inception
        if (inc == null || inc.hash !in set) return PersonaJudgement(false, emptyMap(), false, emptySet(), emptySet(), emptyMap())
        val statements = set.sorted().map(::statement).filter { it.hash != inc.hash }
        var standing = statements.filter(::stands)
        if (mutant == SixMutant.LaterRevocationVoids) {
            val revs = standing.filterIsInstance<RuleStatement.Revoke<K, H>>()
            standing = standing.filter { s -> revs.none { r -> r !== s && r.key == s.proposer && s.hash !in down(r.hash) } }
        }
        val retired = standing.any { it is RuleStatement.Retire }
        val endorsements = standing.filterIsInstance<RuleStatement.Endorse<K, H>>()
        val revocations = standing.filterIsInstance<RuleStatement.Revoke<K, H>>()
        val revokedSigners = revocations.map { it.key }.toSet()
        // #4066: a standing reveal kills every endorsement of the key it reveals.
        val revealed: Map<K, List<H>> = if (mutant == SixMutant.RevealUnchecked) {
            emptyMap()
        } else {
            standing.mapNotNull { s -> revealOf(s)?.let { it to s.hash } }.groupBy({ it.first }, { it.second })
        }
        val killed = endorsements.filter { e ->
            e.key in revealed || revocations.any { r ->
                r.key == e.key && kills(r, e) && !(mutant == SixMutant.KillJudgedInFullGraph && r.proposer in revokedSigners)
            }
        }.map { it.hash }.toSet()
        val keys = if (retired) emptyMap() else paths(inc.first, endorsements, killed, revocations)
        return PersonaJudgement(true, keys, retired, setOf(inc.hash) + standing.map { it.hash }, killed, revealed)
    }

    /** The device key [s] reveals: the key behind the committed recovery method that signed it, or null. */
    private fun revealOf(s: RuleStatement<K, H>): K? =
        (s.causal as? RuleCausal.Recovery<K, H>)?.reveals?.takeIf { s.proposer in recovery }

    /**
     * Whether [reveals], the key [s] reveals, is refused a recovery role where [s] was signed
     * (#4066): it is the first key (#4025), or a standing endorsement in [here] names it.
     */
    private fun revealRefused(reveals: K, here: PersonaJudgement<K, H>): Boolean =
        reveals == inception?.first ||
            (mutant != SixMutant.RevealUnchecked && here.standing.any { (statement(it) as? RuleStatement.Endorse<K, H>)?.key == reveals })

    /** Rules 1 and 2, and #4066's refusals, in [s]'s own context: settled once, so memoised per statement. */
    private fun stands(s: RuleStatement<K, H>): Boolean = standsMemo.getOrPut(s.hash) {
        val ctx = ctx(s.hash)
        val here = judge(ctx)
        if (!here.hasInception || here.retired) return@getOrPut false
        if (revealOf(s)?.let { revealRefused(it, here) } == true) return@getOrPut false
        val byRecovery = s.causal is RuleCausal.Recovery && s.proposer in recovery
        val rank = if (s.causal is RuleCausal.Device) here.keys[s.proposer] else null
        val byDevice = rank == Rank.Trusted || (mutant == SixMutant.OrdinarySigns && rank != null)
        when (s) {
            is RuleStatement.Endorse -> (byRecovery || byDevice) && s.key !in recovery && s.key !in here.revealed
            is RuleStatement.Revoke -> (byRecovery || byDevice) && s.key !in recovery && appears(ctx).containsAll(s.keep)
            is RuleStatement.Retire -> if (recovery.isNotEmpty() && mutant != SixMutant.DeviceRetiresWithRecovery) byRecovery else byRecovery || byDevice
            is RuleStatement.Inception, is RuleStatement.Amend, is RuleStatement.Abandon, is RuleStatement.Receipt -> false
        }
    }

    /** Rule 3: whether standing revocation [r] kills endorsement [e] of the same key. */
    private fun kills(r: RuleStatement.Revoke<K, H>, e: RuleStatement.Endorse<K, H>): Boolean = when {
        r.causal is RuleCausal.Recovery -> mutant != SixMutant.RecoveryRevocationKillsNothing
        e.hash in ctx(r.hash) -> true
        mutant == SixMutant.NoJoinedContext -> true
        else -> judge(ctx(r.hash) + ctx(e.hash)).keys[r.proposer] == Rank.Trusted
    }

    /** Rules 4 and 5 over the standing endorsements, [killed] excluded. */
    private fun paths(
        first: K,
        endorsements: List<RuleStatement.Endorse<K, H>>,
        killed: Set<H>,
        revocations: List<RuleStatement.Revoke<K, H>>,
    ): Map<K, Rank> {
        val ofFirst = revocations.filter { it.key == first }
        val dead = ofFirst.isNotEmpty()
        // Reading 1's misreading, for P11's independence control: any revoked key with a keep carries its kept keys.
        val keepers = if (mutant == SixMutant.KeepOnAnyKey) revocations.filter { it.key != first && it.keep.isNotEmpty() }.map { it.key }.toSet() else emptySet()
        fun cut(e: RuleStatement.Endorse<K, H>) =
            (e.proposer == first && ofFirst.any { mutant == SixMutant.NoFirstKeyKeep || e.key !in it.keep }) ||
                (e.proposer in keepers && revocations.any { it.key == e.proposer && e.key !in it.keep })
        val live = endorsements.filter { it.hash !in killed && !cut(it) }
        val carrying = if (mutant == SixMutant.KilledKeysCarry) endorsements.filter { !cut(it) } else live
        val carriers = (listOf(first) + recovery.sorted() + keepers.sorted()).toMutableSet()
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
        val rank = HashMap<K, Rank>()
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
    private fun appears(set: Set<H>): Set<K> = set.sorted().map(::statement).flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> listOf(s.first) + s.committed.map { it.key }
            is RuleStatement.Endorse -> listOf(s.key)
            else -> emptyList()
        }
    }.toSet()

    // ---- holding ----

    private fun computeReady(): List<H> {
        val order = ArrayList<H>()
        val done = HashSet<H>()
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

    private fun dependenciesReady(s: RuleStatement<K, H>, done: Set<H>): Boolean {
        val namedReady = s.causal.context.all { entry ->
            val named = byHash[entry.hash]
            named != null && named.hash in done && names(entry, named)
        }
        val prev = prevOf(s)
        return namedReady && (prev == null || prev in done)
    }

    /** A device statement is named by its proposer and seq; a recovery one by its signer, with seq 0. */
    private fun names(entry: Entry<K, H>, named: RuleStatement<K, H>): Boolean = when (val causal = named.causal) {
        is RuleCausal.Device -> named.proposer == entry.replica && causal.seq == entry.seq
        is RuleCausal.Recovery -> entry.seq == 0L && named.proposer == entry.replica
    }

    // ---- equivocation ----

    /**
     * Two layouts under one dot, and every broken chain: a `prev` that does not name the signer's
     * statement at `seq - 1`. A statement at `seq` 2 or later with no `prev` is reported with a null
     * [Fork.first] and is not held: nothing could ever arrive to complete it, so holding it would
     * only hide the evidence, and it is judged in its own context like any other statement.
     */
    private fun forks(): Set<Fork<K, H>> {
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
            Fork(dot.replica, predecessor ?: prev, s.hash)
        }
        return (sameDot + brokenPrev).sortedWith(compareBy<Fork<K, H>> { it.key }.thenBy { it.first }.thenBy { it.second }).toSet()
    }

    // ---- plumbing ----

    private fun statement(hash: H): RuleStatement<K, H> = byHash[hash] ?: throw IllegalStateException("no statement $hash")
    private fun ctx(hash: H): Set<H> = ctxOf[hash] ?: throw IllegalStateException("$hash is held")
    private fun down(hash: H): Set<H> = downOf[hash] ?: throw IllegalStateException("$hash is held")
    private fun prevOf(s: RuleStatement<K, H>): H? = (s.causal as? RuleCausal.Device<K, H>)?.prev
    private fun seqOf(s: RuleStatement<K, H>): Long = s.dot?.seq ?: 0L
}

/** Who writes, for the honest write. */
private sealed interface Writer<K, H> {
    /** The key the writer signs as, or null for a passkey nothing has revealed: it has signed nothing here. */
    val key: K?

    /**
     * [key] writes with the authority the rules give it: a device by its rank, or a recovery method
     * the inception commits. [ownPath] as [PersonaRules.authorityContext] says.
     */
    data class Keyed<K, H>(override val key: K, val ownPath: Set<H>?) : Writer<K, H>

    /**
     * A recovery method signing as [key], with authority until the persona retires, and [reveals]
     * the device key behind it, null for a P-256 method ([PersonaRules.recoveryContext]). [key] is
     * null for a passkey nothing has revealed: the commitment it opens is known only once it signs.
     */
    data class Recovery<K, H>(override val key: K?, val reveals: K?) : Writer<K, H>
}
