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

/** A signing key's `seq`-th statement: the dot of spec Decided 27. Device keys count from 1. */
internal data class RuleDot<K>(val replica: K, val seq: Long)

/**
 * One context entry: `replica`'s statements 1 to [seq], where the statement at [seq] hashes to
 * [hash]. A recovery-signed statement has no dot, so an entry naming one carries `seq` 0.
 */
internal data class Entry<K, H>(val replica: K, val seq: Long, val hash: H)

/** What a statement had seen when it was signed (spec Decided 27). */
internal sealed interface RuleCausal<K, H> {
    val context: List<Entry<K, H>>

    /** A device-signed statement: its own dot, the hash of its signer's statement at `seq - 1`, and a context. */
    data class Device<K, H>(
        val dot: RuleDot<K>,
        val prev: H?,
        override val context: List<Entry<K, H>>,
    ) : RuleCausal<K, H>

    /** A recovery-signed statement: a context only, no dot, so it never forks. */
    data class Recovery<K, H>(override val context: List<Entry<K, H>>) : RuleCausal<K, H>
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

    /** The persona's first statement: its first key's dot `(first, 1)`, with no `prev` and no context. */
    data class Inception<K, H>(
        override val hash: H,
        val first: K,
        val committed: Set<Committed<K>>,
        val graceWindowMillis: Long?,
    ) : RuleStatement<K, H> {
        override val causal: RuleCausal<K, H> get() = RuleCausal.Device(RuleDot(first, 1), null, emptyList())
        override val proposer: K get() = first
        override val coSigners: Set<K> get() = emptySet()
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

    /** An amendment's proposer giving it up: [abandoned] never counts, and its dot stays spent. */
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
        override val causal: RuleCausal<K, H> get() = RuleCausal.Recovery(emptyList())
        override val proposer: K get() = witness
        override val coSigners: Set<K> get() = emptySet()
    }
}

/**
 * Evidence of equivocation (spec Decided 28): one key, one dot, two layouts; or a statement whose
 * `prev` does not name its signer's statement at `seq - 1`, where [first] is that statement (or,
 * when the signer has none, whatever `prev` named) and [second] the statement that broke the chain.
 */
internal data class Fork<K, H>(val key: K, val first: H, val second: H)

/**
 * The verdict on a set of statements. [keys] are the valid device keys with their ranks (recovery
 * methods are roots, not devices, and are not listed). [counted] are the statements that count,
 * [held] those still waiting on their context, [forks] the equivocation evidence among the rest.
 */
internal data class Validity<K, H>(
    val keys: Map<K, Rank>,
    val retired: Boolean,
    val counted: Set<H>,
    val held: Set<H>,
    val forks: Set<Fork<K, H>>,
)

/**
 * Rules 1–10 of the personas spec (§ Persona graph), as written, over any key type [K] and hash
 * type [H]. Test-only until the model checker has settled them; Task 2.1 moves this file to
 * `commonMain` unchanged.
 *
 * **Holding.** A context entry `(r, n, h)` names the statement `h`, which must be `r`'s statement
 * at `n` (a recovery statement is named with `n = 0`), and everything below it: its own context and
 * its `prev` chain. A statement is held until every statement its context names, and its `prev`,
 * has arrived and is itself not held. A held statement is never judged and never recursed into. A
 * cycle of contexts, which a real hash makes impossible, simply never stops being held.
 *
 * **Judging.** Each statement is judged against `valid(context)`, its context's own verdict, which
 * is memoised per context; contexts are strict prefixes, so the recursion ends. Rules 6, 7 and 8
 * look at the whole set rather than the context, and are applied in strata so no verdict depends on
 * itself:
 *
 * 1. *Authorised*: each statement's row requirement (rule 2, the spec's table) in `valid(context)`,
 *    every revoked or kept key appearing in the context, and no device-signed revocation of a
 *    recovery method (rule 6).
 * 2. *Late* (rule 8): voided by a listed witness's receipts against authorised revocations of the
 *    proposer. A statement in the revocation's own causal past is never late.
 * 3. *Rule 6*: an authorised, unabandoned, not-late amendment falls when an authorised, not-late
 *    revocation outside its context removes one of its signers, and that revocation's signer
 *    appears in the amendment's context and did not sign it.
 * 4. *Commitments* from the surviving amendments; the recovery roots are the committed recovery
 *    methods that have signed something (rule 1).
 * 5. *Rule 7*: a revocation of a key reachable from a recovery root along counted endorsements is
 *    void unless a recovery method signed it or its signer is reachable the same way.
 * 6. *Removal, cuts and paths* (rules 3–5): every counted revocation removes its key for good, and
 *    cuts its key's endorsement edges except to keys in its `keep`. A key is valid when a path of
 *    uncut counted endorsements reaches it from a root, through no removed key, every endorser on
 *    the path trusted. A root starts a path even once removed, which is what lets `keep` replace
 *    the first device (rule 4) without ever making a root.
 * 7. *Retirement* (rule 10): a counted retirement leaves no key valid, and nothing counts after it.
 *
 * Every set is walked in hash or key order.
 */
internal object PersonaRules {
    fun <K : Comparable<K>, H : Comparable<H>> valid(statements: Collection<RuleStatement<K, H>>): Validity<K, H> =
        Engine(statements).validity()

    /**
     * The largest context in which [key] still has authority (spec § *How an honest device
     * writes*): every statement that is not held, minus each statement whose own causal past,
     * itself included, shows [key] revoked, closed under contexts. One entry per replica, naming
     * that replica's latest remaining statement, so [key]'s own entry is its last statement.
     */
    fun <K : Comparable<K>, H : Comparable<H>> authorityContext(
        statements: Collection<RuleStatement<K, H>>,
        key: K,
    ): List<Entry<K, H>> = Engine(statements).authorityContext(key)
}

private class Judgement<K, H>(
    val keys: Map<K, Rank>,
    val retired: Boolean,
    val counted: Set<H>,
    val removed: Set<K>,
    val recoveryCommitted: Set<K>,
)

private class Engine<K : Comparable<K>, H : Comparable<H>>(input: Collection<RuleStatement<K, H>>) {
    private val receipts: List<RuleStatement.Receipt<K, H>> =
        input.filterIsInstance<RuleStatement.Receipt<K, H>>().sortedBy { it.hash }

    /** Every non-receipt statement, one per hash, signer lists unioned, in hash order. */
    private val byHash: Map<H, RuleStatement<K, H>> = input
        .filter { it !is RuleStatement.Receipt<K, H> }
        .groupBy { it.hash }
        .toList()
        .sortedBy { it.first }
        .associate { (hash, copies) -> hash to unionSigners(copies) }

    private val inception: RuleStatement.Inception<K, H>? =
        byHash.values.filterIsInstance<RuleStatement.Inception<K, H>>().minByOrNull { it.hash }

    /** Statements whose context has fully arrived, in an order where each follows what it names. */
    private val ready: List<H> = computeReady()
    private val readySet: Set<H> = ready.toSet()

    private val ctxOf = HashMap<H, Set<H>>()
    private val downOf = HashMap<H, Set<H>>()

    private val memo = HashMap<Set<H>, Judgement<K, H>>()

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
        val verdict = judge(readySet)
        return Validity(
            keys = verdict.keys,
            retired = verdict.retired,
            counted = verdict.counted,
            held = byHash.keys - readySet,
            forks = forks(),
        )
    }

    fun authorityContext(key: K): List<Entry<K, H>> {
        val remaining = ready.filter { key !in judge(down(it)).removed }.toSet()
        val closed = remaining.filter { remaining.containsAll(down(it)) }.map(::statement)
        return closed.groupBy { it.proposer }.toList().sortedBy { it.first }.map { (replica, own) ->
            val device = own.filter { (it.causal as? RuleCausal.Device<K, H>)?.dot?.replica == replica }
            if (device.isNotEmpty()) {
                val head = device.sortedWith(compareByDescending<RuleStatement<K, H>> { seqOf(it) }.thenBy { it.hash }).first()
                Entry(replica, seqOf(head), head.hash)
            } else {
                val head = own.sortedWith(compareByDescending<RuleStatement<K, H>> { down(it.hash).size }.thenBy { it.hash }).first()
                Entry(replica, 0L, head.hash)
            }
        }
    }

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

    private fun names(entry: Entry<K, H>, named: RuleStatement<K, H>): Boolean =
        named.proposer == entry.replica && when (val causal = named.causal) {
            is RuleCausal.Device -> causal.dot.replica == entry.replica && causal.dot.seq == entry.seq
            is RuleCausal.Recovery -> entry.seq == 0L
        }

    // ---- judging ----

    private fun judge(set: Set<H>): Judgement<K, H> = memo.getOrPut(set) { judgeUncached(set) }

    private fun judgeUncached(set: Set<H>): Judgement<K, H> {
        val inc = inception
        if (inc == null || inc.hash !in set) return empty()
        val statements = set.sortedWith(naturalOrder()).map(::statement).filter { it !== inc }

        // Stratum 1: each statement against its own context.
        val authorised = statements.filter { authorise(it) }.map { it.hash }.toSet()
        fun <T : RuleStatement<K, H>> authorisedOf(type: (RuleStatement<K, H>) -> T?): List<T> =
            statements.filter { it.hash in authorised }.mapNotNull(type)

        val abandoned = authorisedOf { it as? RuleStatement.Abandon<K, H> }.map { it.abandoned }.toSet()
        val authorisedAmends = authorisedOf { it as? RuleStatement.Amend<K, H> }.filter { it.hash !in abandoned }
        val authorisedRevokes = authorisedOf { it as? RuleStatement.Revoke<K, H> }

        // Stratum 2: rule 8, against the witnesses the unabandoned amendments list.
        val witnesses = commitments(inc, authorisedAmends)
            .filter { it.role == Committed.Role.Witness }.map { it.key }.sorted()
        val late = statements.filter { isLate(it, inc.graceWindowMillis, witnesses, authorisedRevokes) }.map { it.hash }.toSet()
        val live = authorised - late
        val liveRevokes = authorisedRevokes.filter { it.hash in live }

        // Stratum 3: rule 6.
        val amends = authorisedAmends.filter { it.hash in live && !fallsWithItsSigners(it, liveRevokes) }

        // Stratum 4: commitments and recovery roots (rule 1).
        val committed = commitments(inc, amends)
        val recoveryCommitted = committed.filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
        val revealed = statements.flatMap { it.coSigners + it.proposer }.toSet()
        val recoveryRoots = recoveryCommitted.filter { it in revealed }.toSet()

        // Stratum 5: rule 7.
        val endorsements = statements.filter { it.hash in live }.filterIsInstance<RuleStatement.Endorse<K, H>>()
        val recoveryRooted = reachable(recoveryRoots, endorsements)
        val revokes = liveRevokes.filter { revocation ->
            revocation.key !in recoveryRooted ||
                revocation.causal is RuleCausal.Recovery ||
                revocation.proposer in recoveryRooted
        }

        // Stratum 6: removal, cuts and paths (rules 3–5); rule 10.
        val retirements = statements.filter { it.hash in live }.filterIsInstance<RuleStatement.Retire<K, H>>()
        val retired = retirements.isNotEmpty()
        val removed = revokes.map { it.key }.toSet()
        val keys = if (retired) emptyMap() else paths(setOf(inc.first) + recoveryRoots, endorsements, revokes, removed)
            .filterKeys { it !in recoveryCommitted }

        val abandons = statements.filter { it.hash in live }.filterIsInstance<RuleStatement.Abandon<K, H>>()
        val counted = buildSet {
            add(inc.hash)
            endorsements.forEach { add(it.hash) }
            revokes.forEach { add(it.hash) }
            amends.forEach { add(it.hash) }
            retirements.forEach { add(it.hash) }
            abandons.forEach { add(it.hash) }
        }
        return Judgement(keys, retired, counted, removed, if (retired) emptySet() else recoveryCommitted)
    }

    /** Rule 2's row requirement in `valid(context)`, plus the appearance check and rule 6's ban. */
    private fun authorise(s: RuleStatement<K, H>): Boolean {
        if (s is RuleStatement.Inception<K, H>) return false // a second inception never counts
        val ctx = ctx(s.hash)
        val verdict = judge(ctx)
        if (verdict.retired) return false
        val recoverySigned = s.causal is RuleCausal.Recovery
        val device = s.causal as? RuleCausal.Device<K, H>
        if (device != null && device.dot.replica != s.proposer) return false
        val byRecovery = recoverySigned && s.proposer in verdict.recoveryCommitted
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
                val everyValidKey = device != null && verdict.keys.isNotEmpty() && signers.containsAll(verdict.keys.keys)
                val removesRecovery = s.removed.any { it.role == Committed.Role.Recovery }
                if (removesRecovery) recoveryAmong else recoveryAmong || everyValidKey
            }
            is RuleStatement.Retire -> if (verdict.recoveryCommitted.isNotEmpty()) byRecovery else byTrusted
            is RuleStatement.Abandon -> {
                val amendment = byHash[s.abandoned] as? RuleStatement.Amend<K, H>
                device != null && amendment != null && amendment.proposer == s.proposer && amendment.hash in down(s.hash)
            }
            is RuleStatement.Inception, is RuleStatement.Receipt -> false
        }
    }

    /** Rule 8: some listed witness ordered a revocation of the proposer more than the window before it. */
    private fun isLate(
        s: RuleStatement<K, H>,
        graceWindowMillis: Long?,
        witnesses: List<K>,
        revocations: List<RuleStatement.Revoke<K, H>>,
    ): Boolean {
        if (graceWindowMillis == null) return false
        val against = revocations.filter { it.key == s.proposer && it.hash != s.hash && s.hash !in down(it.hash) }
        return witnesses.any { witness ->
            val own = receiptOf(witness, s.hash)
            against.any { revocation ->
                val ofRevocation = receiptOf(witness, revocation.hash) ?: return@any false
                own == null || (own.seq > ofRevocation.seq && own.time - ofRevocation.time > graceWindowMillis)
            }
        }
    }

    private fun receiptOf(witness: K, of: H): RuleStatement.Receipt<K, H>? =
        receipts.filter { it.witness == witness && it.of == of }.minWithOrNull(compareBy<RuleStatement.Receipt<K, H>> { it.seq }.thenBy { it.hash })

    /** Rule 6: a signer removed, from outside the amendment's context, by a context key that did not sign. */
    private fun fallsWithItsSigners(
        amendment: RuleStatement.Amend<K, H>,
        revocations: List<RuleStatement.Revoke<K, H>>,
    ): Boolean {
        val signers = amendment.coSigners + amendment.proposer
        val ctx = ctx(amendment.hash)
        val appearing = appears(ctx)
        return revocations.any { revocation ->
            revocation.key in signers &&
                revocation.hash !in ctx &&
                revocation.proposer in appearing &&
                revocation.proposer !in signers
        }
    }

    private fun commitments(
        inc: RuleStatement.Inception<K, H>,
        amends: List<RuleStatement.Amend<K, H>>,
    ): Set<Committed<K>> = (inc.committed + amends.flatMap { it.added }) - amends.flatMap { it.removed }.toSet()

    /** Keys a set mentions: the first key, every endorsed key, every committed key. */
    private fun appears(set: Set<H>): Set<K> = set.map(::statement).flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> listOf(s.first) + s.committed.map { it.key }
            is RuleStatement.Endorse -> listOf(s.key)
            is RuleStatement.Amend -> s.added.map { it.key }
            else -> emptyList()
        }
    }.toSet()

    /** Every key a set ever committed as a recovery method, counted or not. */
    private fun everRecovery(set: Set<H>): Set<K> = set.map(::statement).flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> s.committed
            is RuleStatement.Amend -> s.added
            else -> emptySet()
        }.filter { it.role == Committed.Role.Recovery }.map { it.key }
    }.toSet()

    private fun reachable(from: Set<K>, endorsements: List<RuleStatement.Endorse<K, H>>): Set<K> {
        val reached = from.toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) if (e.proposer in reached && reached.add(e.key)) changed = true
        }
        return reached
    }

    /** Rules 3–5: ranks of the keys reachable from [roots] along uncut edges, through no removed key. */
    private fun paths(
        roots: Set<K>,
        endorsements: List<RuleStatement.Endorse<K, H>>,
        revokes: List<RuleStatement.Revoke<K, H>>,
        removed: Set<K>,
    ): Map<K, Rank> {
        val revocationsOf = revokes.groupBy { it.key }
        fun cut(from: K, to: K): Boolean = revocationsOf[from].orEmpty().any { to !in it.keep }
        val rank = HashMap<K, Rank>()
        roots.filter { it !in removed }.forEach { rank[it] = Rank.Trusted }
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) {
                if (e.key in removed || cut(e.proposer, e.key)) continue
                val carries = e.proposer in roots || rank[e.proposer] == Rank.Trusted
                if (!carries) continue
                val now = rank[e.key]
                if (now == null || (now == Rank.Ordinary && e.rank == Rank.Trusted)) {
                    rank[e.key] = e.rank
                    changed = true
                }
            }
        }
        return rank.toList().sortedBy { it.first }.toMap()
    }

    // ---- forks ----

    private fun forks(): Set<Fork<K, H>> {
        val device = ready.map(::statement).mapNotNull { s -> (s.causal as? RuleCausal.Device<K, H>)?.let { s to it } }
        val byDot = device.groupBy({ it.second.dot }, { it.first.hash })
        val sameDot = byDot.flatMap { (dot, hashes) ->
            val sorted = hashes.sorted()
            sorted.flatMapIndexed { i, a -> sorted.drop(i + 1).map { b -> Fork(dot.replica, a, b) } }
        }
        val brokenPrev = device.mapNotNull { (s, causal) ->
            val dot = causal.dot
            val prev = causal.prev
            val prevStatement = prev?.let { byHash[it] }
            val intact = if (dot.seq == 1L) {
                prev == null
            } else {
                (prevStatement?.causal as? RuleCausal.Device<K, H>)?.dot == RuleDot(dot.replica, dot.seq - 1)
            }
            if (intact) return@mapNotNull null
            val predecessor = byDot[RuleDot(dot.replica, dot.seq - 1)]?.minOrNull()
            (predecessor ?: prev)?.let { Fork(dot.replica, it, s.hash) }
        }
        return (sameDot + brokenPrev).sortedWith(compareBy<Fork<K, H>> { it.key }.thenBy { it.first }.thenBy { it.second }).toSet()
    }

    // ---- plumbing ----

    private fun statement(hash: H): RuleStatement<K, H> =
        byHash[hash] ?: throw IllegalStateException("no statement $hash")

    private fun ctx(hash: H): Set<H> = ctxOf[hash] ?: throw IllegalStateException("$hash is held")

    private fun down(hash: H): Set<H> = downOf[hash] ?: throw IllegalStateException("$hash is held")

    private fun prevOf(s: RuleStatement<K, H>): H? = (s.causal as? RuleCausal.Device<K, H>)?.prev

    private fun seqOf(s: RuleStatement<K, H>): Long = (s.causal as? RuleCausal.Device<K, H>)?.dot?.seq ?: 0L

    private fun unionSigners(copies: List<RuleStatement<K, H>>): RuleStatement<K, H> {
        val first = copies.first()
        val signers = copies.flatMap { it.coSigners }.toSet()
        val merged = when (first) {
            is RuleStatement.Endorse -> first.copy(coSigners = signers)
            is RuleStatement.Revoke -> first.copy(coSigners = signers)
            is RuleStatement.Amend -> first.copy(coSigners = signers)
            is RuleStatement.Retire -> first.copy(coSigners = signers)
            is RuleStatement.Abandon -> first.copy(coSigners = signers)
            is RuleStatement.Inception, is RuleStatement.Receipt -> first
        }
        require(copies.all { withSigners(it, signers) == merged }) { "two statements share hash ${first.hash} with different layouts" }
        return merged
    }

    private fun withSigners(s: RuleStatement<K, H>, signers: Set<K>): RuleStatement<K, H> = when (s) {
        is RuleStatement.Endorse -> s.copy(coSigners = signers)
        is RuleStatement.Revoke -> s.copy(coSigners = signers)
        is RuleStatement.Amend -> s.copy(coSigners = signers)
        is RuleStatement.Retire -> s.copy(coSigners = signers)
        is RuleStatement.Abandon -> s.copy(coSigners = signers)
        is RuleStatement.Inception, is RuleStatement.Receipt -> s
    }

    private fun empty(): Judgement<K, H> = Judgement(emptyMap(), false, emptySet(), emptySet(), emptySet())
}
