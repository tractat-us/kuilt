package us.tractat.kuilt.identity

private typealias RjSt = RuleStatement<Int, Int>

/**
 * The first-draft rule (`02c7eba7a9`, § *Revocation, with no server ordering it*), lifted into the
 * dot model. Its `seen` field is the revocations in an endorsement's causal past. It has no ranks,
 * no amendments and no retirement, so every valid key is reported trusted.
 *
 * 1. Ever-endorsed keys `E`: the inception key, and every key endorsed by a key in `E` or by a
 *    recovery method.
 * 2. A revocation counts when its signer is in `E` or is a recovery method.
 * 3. A key is valid when it is in `E` and survives every counted revocation `r`: it is in
 *    `r.keep`, or the endorsement that brought it in saw `r` and its signer survives `r`.
 * 4. A key outside a recovery method's revocation's `keep` loses all authority: its revocations
 *    no longer count against any key in that `keep`.
 */
internal object FirstDraftRules : RuleSet {
    override fun valid(statements: List<RjSt>): Validity<Int, Int> {
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }
            ?: return Validity(emptyMap(), false, emptySet(), emptySet(), emptySet())
        val all = statements.filter { it !is RuleStatement.Receipt }.distinctBy { it.hash }
        val closures = Closures(all)
        val rms = inc.committed.filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
        fun byRm(s: RjSt) = s.causal is RuleCausal.Recovery && (s.coSigners + s.proposer).any { it in rms }
        val endorsements = all.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
        val e = mutableSetOf(inc.first)
        var changed = true
        while (changed) {
            changed = false
            for (en in endorsements) if ((byRm(en) || en.proposer in e) && e.add(en.key)) changed = true
        }
        val counted = all.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { byRm(it) || it.proposer in e }
        val rmRevokes = counted.filter { byRm(it) }
        val effective = counted.filter { r ->
            byRm(r) || rmRevokes.none { rr -> r.proposer !in rr.keep && r.key in rr.keep }
        }
        val memo = HashMap<Pair<Int, Int>, Boolean>()
        fun survives(k: Int, r: RuleStatement.Revoke<Int, Int>, depth: Int): Boolean = memo.getOrPut(k to r.hash) {
            when {
                k in r.keep -> true
                k == r.key || depth > all.size -> false
                else -> endorsements.filter { it.key == k && (byRm(it) || it.proposer in e) }.any { en ->
                    r.hash in closures.down(en.hash) && (byRm(en) || survives(en.proposer, r, depth + 1))
                }
            }
        }
        val valid = e.filter { k -> effective.all { r -> survives(k, r, 0) } }.sorted().associateWith { Rank.Trusted }
        val countedHashes = setOf(inc.hash) + endorsements.filter { it.key in e }.map { it.hash } + effective.map { it.hash }
        return Validity(valid, false, countedHashes, emptySet(), emptySet())
    }

    override fun toString(): String = "FirstDraftRules"
}

/**
 * The second-draft rules (`829219140c`), judged over the unordered set: contexts are ignored, and
 * the answer is a fixed point, since amendments ("every key valid when it is made") and
 * retirement ("a valid trusted key") read validity itself. [fixedPoints] lists every consistent
 * answer; [valid] returns the first, or nothing when there is none.
 *
 * [readingB] picks rule 7's reading of who may retire: reading A, a valid trusted key (so a later
 * revocation of the retirer uncounts it); reading B, any ever-trusted key or a recovery method.
 */
internal class SecondDraftRules(private val readingB: Boolean) : RuleSet {
    private class Answer(val validity: Validity<Int, Int>, val removed: Set<Int>)

    override fun valid(statements: List<RjSt>): Validity<Int, Int> = answers(statements).firstOrNull()?.validity
        ?: Validity(emptyMap(), false, emptySet(), emptySet(), emptySet())

    override fun removed(statements: List<RjSt>): Set<Int> = answers(statements).firstOrNull()?.removed ?: emptySet()

    override fun fixedPoints(statements: List<RjSt>): List<Validity<Int, Int>> = answers(statements).map { it.validity }

    override fun toString(): String = "SecondDraftRules(reading ${if (readingB) "B" else "A"})"

    private fun answers(statements: List<RjSt>): List<Answer> {
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash } ?: return emptyList()
        val all = statements.filter { it !is RuleStatement.Receipt }.distinctBy { it.hash }.sortedBy { it.hash }
        val receipts = statements.filterIsInstance<RuleStatement.Receipt<Int, Int>>()
        val universe = (setOf(inc.first) + all.filterIsInstance<RuleStatement.Endorse<Int, Int>>().map { it.key }).sorted()
        val out = mutableListOf<Answer>()
        for (mask in 0 until (1 shl universe.size)) {
            val guess = universe.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val a = evaluate(inc, all, receipts, guess)
            if (a.validity.keys.keys == guess) out += a
        }
        return out
    }

    private fun evaluate(inc: RuleStatement.Inception<Int, Int>, all: List<RjSt>, receipts: List<RuleStatement.Receipt<Int, Int>>, guess: Set<Int>): Answer {
        // Amendments: every guessed-valid key signed (and there is one), or a recovery method did.
        var rms = inc.committed.filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
        val amends = all.filterIsInstance<RuleStatement.Amend<Int, Int>>()
        var countedAmends: List<RuleStatement.Amend<Int, Int>>
        while (true) {
            val r = rms
            countedAmends = amends.filter { a ->
                val signers = a.coSigners + a.proposer
                (a.causal is RuleCausal.Recovery && signers.any { it in r }) || (guess.isNotEmpty() && signers.containsAll(guess))
            }
            val next = rms + countedAmends.flatMap { it.added }.filter { it.role == Committed.Role.Recovery }.map { it.key }
            if (next == rms) break
            rms = next
        }
        val witnesses = (inc.committed + countedAmends.flatMap { it.added }).filter { it.role == Committed.Role.Witness }.map { it.key }.toSet()
        fun byRm(s: RjSt) = s.causal is RuleCausal.Recovery && (s.coSigners + s.proposer).any { it in rms }

        // Rule 1: ever-endorsed keys, with the best rank any trusted path gives.
        val endorsements = all.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
        val rank = mutableMapOf(inc.first to Rank.Trusted)
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) {
                if (!(byRm(e) || rank[e.proposer] == Rank.Trusted)) continue
                val r = if (byRm(e)) Rank.Trusted else e.rank
                if (rank[e.key] == null || rank[e.key] == Rank.Ordinary && r == Rank.Trusted) {
                    rank[e.key] = r
                    changed = true
                }
            }
        }
        val edges = endorsements.filter { (byRm(it) || rank[it.proposer] == Rank.Trusted) && !byRm(it) }.map { it.proposer to it.key }
        // A key's descendants: keys every endorsement path from the inception key to which passes it.
        fun descendants(of: Int): Set<Int> {
            if (of == inc.first) return rank.keys.toSet()
            val reached = mutableSetOf(inc.first)
            var grew = true
            while (grew) {
                grew = false
                for ((a, b) in edges) if (a in reached && b != of && reached.add(b)) grew = true
            }
            return rank.keys.filter { it !in reached }.toSet()
        }
        fun position(s: RjSt): Long = receipts.filter { it.witness in witnesses && it.of == s.hash }.minOfOrNull { it.seq } ?: Long.MAX_VALUE

        val revokes = all.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
        val signed = revokes.filter { byRm(it) || rank[it.proposer] == Rank.Trusted }
        // Rule 5: a key a recovery method revokes, and its descendants outside the keep, lose all authority.
        val rmRevokes = signed.filter { byRm(it) }
        val powerless = rmRevokes.flatMap { r -> (descendants(r.key) + r.key) - r.keep }.toSet()
        // Rule 6: a revocation whose signer an earlier-receipted revocation already revoked does not count.
        val counted = signed.filter { r ->
            if (byRm(r)) return@filter true
            if (r.proposer in powerless) return@filter false
            if (witnesses.isEmpty()) return@filter true
            signed.none { o -> o.key == r.proposer && o !== r && position(o) < position(r) }
        }
        val removed = counted.flatMap { r -> (descendants(r.key) + r.key) - r.keep }.toSet()
        val retirements = all.filterIsInstance<RuleStatement.Retire<Int, Int>>().filter { t ->
            byRm(t) || (t.proposer !in powerless && rank[t.proposer] == Rank.Trusted && (readingB || t.proposer in guess))
        }
        val retired = retirements.isNotEmpty()
        val keys = if (retired) emptyMap() else rank.filterKeys { it !in removed && it !in rms }.toList().sortedBy { it.first }.toMap()
        val countedHashes = buildSet {
            add(inc.hash)
            endorsements.filter { it.key in rank }.forEach { add(it.hash) }
            counted.forEach { add(it.hash) }
            countedAmends.forEach { add(it.hash) }
            retirements.forEach { add(it.hash) }
        }
        return Answer(Validity(keys, retired, countedHashes, emptySet(), emptySet()), removed)
    }
}

/**
 * The third-draft rules (`47112945ce`), lifted into the dot model with the parts the third review
 * broke: a context entry names a *slot* (`replica` up to `seq`, every fork in it), not a hash; the
 * graph is a `Causal<DotFun<…>>` whose join keeps the first value per dot and deletes the dots a
 * peer's context claims to cover but does not hold; `keep` re-roots; a fork removes its key and
 * every statement of it at the forked dot stops counting; rule 7 voids only a revocation signed
 * by a key a recovery method revoked; and the honest write path signs from everything it holds
 * (the merged context, the default [RuleSet.authorityContext]). A context cycle is broken in
 * arrival order: a statement met again while it is being judged does not count. Rule 8 is not
 * lifted: no third-review counterexample reads it.
 */
internal object ThirdDraftRules : RuleSet {
    override fun toString(): String = "ThirdDraftRules"

    override fun valid(statements: List<RjSt>): Validity<Int, Int> {
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }
            ?: return Validity(emptyMap(), false, emptySet(), emptySet(), emptySet())
        // The DotFun join, in arrival order.
        val stored = LinkedHashMap<Any, RjSt>()
        val deleted = HashSet<Pair<Int, Long>>()
        val evidence = mutableListOf<Pair<RjSt, RjSt>>()
        for (s in statements) {
            if (s is RuleStatement.Receipt) continue
            val c = s.causal
            val slot: Any = if (c is RuleCausal.Device) s.proposer to c.seq else s.hash
            if (slot is Pair<*, *> && slot in deleted) continue
            val existing = stored[slot]
            if (existing != null) {
                if (existing.hash != s.hash) evidence += existing to s
                continue
            }
            stored[slot] = s
            for (e in c.context) for (seq in 1..e.seq) {
                val dot = e.replica to seq
                if (dot !in stored) deleted += dot
            }
        }
        val graph = stored.values.toList()
        val bySlot = graph.filter { it.causal is RuleCausal.Device }.groupBy { it.proposer }
        val byHash = graph.associateBy { it.hash }
        fun ctxOf(s: RjSt): Set<RjSt>? {
            val out = LinkedHashSet<RjSt>()
            for (e in s.causal.context) {
                if (e.seq == 0L) {
                    out += byHash[e.hash] ?: return null
                    continue
                }
                val own = bySlot[e.replica].orEmpty().filter { (it.causal as RuleCausal.Device).seq <= e.seq }
                if (own.size.toLong() < e.seq) return null // a slot not yet arrived: held
                out += own
            }
            return out
        }
        val forkedKeys = evidence.map { it.first.proposer }.toSet()
        val forkedHashes = evidence.flatMap { listOf(it.first.hash, it.second.hash) }.toSet()
        val held = HashSet<Int>()
        val judging = HashSet<Set<Int>>()
        val memo = HashMap<Set<Int>, Validity<Int, Int>>()

        fun judge(set: Set<RjSt>): Validity<Int, Int> {
            val key = set.map { it.hash }.toSet()
            memo[key]?.let { return it }
            if (inc !in set) return Validity(emptyMap(), false, emptySet(), emptySet(), emptySet())
            if (!judging.add(key)) return Validity(emptyMap(), false, emptySet(), emptySet(), emptySet())
            val members = graph.filter { it in set && it !== inc }
            val ctxs = members.associateWith { s -> ctxOf(s)?.let { it - s } }
            fun appears(c: Set<RjSt>) = c.flatMap { s ->
                when (s) {
                    is RuleStatement.Inception -> listOf(s.first) + s.committed.map { it.key }
                    is RuleStatement.Endorse -> listOf(s.key)
                    is RuleStatement.Amend -> s.added.map { it.key }
                    else -> emptyList()
                }
            }.toSet()
            val authorised = members.filter { s ->
                val c = ctxs[s] ?: return@filter false.also { held += s.hash }
                val v = judge(c)
                if (v.retired) return@filter false
                val rmsHere = recoveryIn(c)
                val byRecovery = s.causal is RuleCausal.Recovery && (s.coSigners + s.proposer).any { it in rmsHere }
                val byTrusted = s.causal is RuleCausal.Device && v.keys[s.proposer] == Rank.Trusted
                when (s) {
                    is RuleStatement.Endorse -> byRecovery || byTrusted
                    is RuleStatement.Revoke -> (byRecovery || byTrusted) && s.key in appears(c) && appears(c).containsAll(s.keep)
                    is RuleStatement.Amend -> byRecovery || (s.causal is RuleCausal.Device && v.keys.isNotEmpty() && (s.coSigners + s.proposer).containsAll(v.keys.keys))
                    is RuleStatement.Retire -> if (rmsHere.isNotEmpty()) byRecovery else byTrusted
                    else -> false
                }
            }.filter { it.hash !in forkedHashes }
            val amends = authorised.filterIsInstance<RuleStatement.Amend<Int, Int>>()
            val revokes0 = authorised.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
            val liveAmends = amends.filter { a ->
                val signers = a.coSigners + a.proposer
                val c = ctxs[a].orEmpty()
                revokes0.none { r -> r.key in signers && r !in c && r.proposer in appears(c) && r.proposer !in signers }
            }
            val committed = (inc.committed + liveAmends.flatMap { it.added }) - liveAmends.flatMap { it.removed }.toSet()
            val rms = committed.filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
            val revealed = members.flatMap { it.coSigners + it.proposer }.toSet()
            val roots0 = setOf(inc.first) + rms.filter { it in revealed }
            val endorsements = authorised.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
            val rmRevoked = revokes0.filter { it.causal is RuleCausal.Recovery }.map { it.key }.toSet()
            val rmRooted = reach(rms.filter { it in revealed }.toSet(), endorsements)
            val revokes = revokes0.filter { r -> !(r.proposer in rmRevoked && r.key in rmRooted) }
            val removed = revokes.map { it.key }.toSet() + forkedKeys.filter { k -> members.any { it.proposer == k } }
            val roots = roots0 + revokes.flatMap { it.keep }.filter { it !in removed }
            val retired = authorised.any { it is RuleStatement.Retire }
            val keys = if (retired) emptyMap() else trustedPaths(roots, endorsements, removed).filterKeys { it !in rms }
            val counted = (setOf(inc.hash) + endorsements.map { it.hash } + revokes.map { it.hash } + liveAmends.map { it.hash } +
                authorised.filterIsInstance<RuleStatement.Retire<Int, Int>>().map { it.hash }).toSet()
            judging -= key
            return Validity(keys, retired, counted, emptySet(), emptySet<Fork<Int, Int>>()).also { memo[key] = it }
        }

        val v = judge(graph.toSet())
        val forks = evidence.map { (a, b) -> Fork(a.proposer, minOf(a.hash, b.hash), maxOf(a.hash, b.hash)) }.toSet()
        val notStored = statements.filter { it !is RuleStatement.Receipt && it.hash !in byHash }.map { it.hash }
        return Validity(v.keys, v.retired, v.counted, held + notStored, forks)
    }

    private fun recoveryIn(c: Set<RjSt>): Set<Int> = c.flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> s.committed
            is RuleStatement.Amend -> s.added
            else -> emptySet()
        }.filter { it.role == Committed.Role.Recovery }.map { it.key }
    }.toSet()

    private fun reach(from: Set<Int>, endorsements: List<RuleStatement.Endorse<Int, Int>>): Set<Int> {
        val reached = from.toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) if (e.proposer in reached && reached.add(e.key)) changed = true
        }
        return reached
    }

    private fun trustedPaths(roots: Set<Int>, endorsements: List<RuleStatement.Endorse<Int, Int>>, removed: Set<Int>): Map<Int, Rank> {
        val rank = HashMap<Int, Rank>()
        roots.filter { it !in removed }.forEach { rank[it] = Rank.Trusted }
        var changed = true
        while (changed) {
            changed = false
            for (e in endorsements) {
                if (e.key in removed) continue
                if (!(e.proposer in roots || rank[e.proposer] == Rank.Trusted)) continue
                val now = rank[e.key]
                if (now == null || now == Rank.Ordinary && e.rank == Rank.Trusted) {
                    rank[e.key] = e.rank
                    changed = true
                }
            }
        }
        return rank.toList().sortedBy { it.first }.toMap()
    }
}

/**
 * The ten-rule candidate, rejected for the six rules (#3971 S1): rules 1–10 of the personas spec as
 * first written, over `Int` keys and hashes. It was the engine of record until the model checker,
 * the Alloy model and two Fable reviews showed P1–P11 could not all hold under it (#3971). It stays
 * as the checker's positive control: the checker must still find its holes (F2–F4, N1–N5), and its
 * knobbed copies in [RuleMutants] (V2 to V3e) are the rulings the six rules replaced.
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
internal object TenRules : RuleSet {
    override fun valid(statements: List<RuleStatement<Int, Int>>): Validity<Int, Int> = TenEngine(statements).validity()

    /**
     * The largest context in which [key] still has authority (spec § *How an honest device
     * writes*): every statement that is not held, minus each statement whose own causal past,
     * itself included, shows [key] revoked, closed under contexts. One entry per replica, naming
     * that replica's latest remaining statement, so [key]'s own entry is its last statement.
     */
    override fun authorityContext(statements: List<RuleStatement<Int, Int>>, key: Int): List<Entry<Int, Int>> =
        TenEngine(statements).authorityContext(key)

    override fun toString(): String = "TenRules"
}

private class TenJudgement<K, H>(
    val keys: Map<K, Rank>,
    val retired: Boolean,
    val counted: Set<H>,
    val removed: Set<K>,
    val recoveryCommitted: Set<K>,
)

private class TenEngine<K : Comparable<K>, H : Comparable<H>>(input: Collection<RuleStatement<K, H>>) {
    private val receipts: List<RuleStatement.Receipt<K, H>> =
        input.filterIsInstance<RuleStatement.Receipt<K, H>>().sortedBy { it.hash }

    /** Every non-receipt statement, one per hash, signer lists unioned, in hash order. */
    /** Every key any statement in the input commits as a recovery method, counted or not. */
    private val namedRecovery: Set<K> = input.flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> s.committed
            is RuleStatement.Amend -> s.added
            else -> emptySet()
        }.filter { it.role == Committed.Role.Recovery }.map { it.key }
    }.toSet()

    private val byHash: Map<H, RuleStatement<K, H>> = input
        .filter { it !is RuleStatement.Receipt<K, H> }
        .groupBy { it.hash }
        .toList()
        .sortedBy { it.first }
        .associate { (hash, copies) -> hash to unionSigners(copies, namedRecovery) }

    private val inception: RuleStatement.Inception<K, H>? =
        byHash.values.filterIsInstance<RuleStatement.Inception<K, H>>().minByOrNull { it.hash }

    /** Statements whose context has fully arrived, in an order where each follows what it names. */
    private val ready: List<H> = computeReady()
    private val readySet: Set<H> = ready.toSet()

    private val ctxOf = HashMap<H, Set<H>>()
    private val downOf = HashMap<H, Set<H>>()

    private val memo = HashMap<Set<H>, TenJudgement<K, H>>()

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
        // Each entry names its replica's own statement at its own seq (0 if recovery-signed), which
        // is exactly what `names` accepts, so a statement signed from this context is never held on it.
        return closed.groupBy { it.proposer }.toList().sortedBy { it.first }.map { (replica, own) ->
            val device = own.filter { it.causal is RuleCausal.Device<K, H> }
            val head = if (device.isNotEmpty()) {
                device.sortedWith(compareByDescending<RuleStatement<K, H>> { seqOf(it) }.thenBy { it.hash }).first()
            } else {
                own.sortedWith(compareByDescending<RuleStatement<K, H>> { down(it.hash).size }.thenBy { it.hash }).first()
            }
            Entry(replica, seqOf(head), head.hash)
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

    /** A device statement is named by its proposer and seq; a recovery one by any of its signers, with seq 0. */
    private fun names(entry: Entry<K, H>, named: RuleStatement<K, H>): Boolean = when (val causal = named.causal) {
        is RuleCausal.Device -> named.proposer == entry.replica && causal.seq == entry.seq
        is RuleCausal.Recovery -> entry.seq == 0L && (named.proposer == entry.replica || entry.replica in named.coSigners)
    }

    // ---- judging ----

    private fun judge(set: Set<H>): TenJudgement<K, H> = memo.getOrPut(set) { judgeUncached(set) }

    private fun judgeUncached(set: Set<H>): TenJudgement<K, H> {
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
        return TenJudgement(keys, retired, counted, removed, if (retired) emptySet() else recoveryCommitted)
    }

    /** Rule 2's row requirement in `valid(context)`, plus the appearance check and rule 6's ban. */
    private fun authorise(s: RuleStatement<K, H>): Boolean {
        if (s is RuleStatement.Inception<K, H>) return false // a second inception never counts
        val ctx = ctx(s.hash)
        val verdict = judge(ctx)
        if (verdict.retired) return false
        val recoverySigned = s.causal is RuleCausal.Recovery
        val device = s.causal as? RuleCausal.Device<K, H>
        // A recovery layout does not name its signer, so any committed recovery method that signed it suffices.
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
                val everyValidKey = device != null && verdict.keys.isNotEmpty() && signers.containsAll(verdict.keys.keys)
                val removesRecovery = s.removed.any { it.role == Committed.Role.Recovery }
                if (removesRecovery) recoveryAmong else recoveryAmong || everyValidKey
            }
            is RuleStatement.Retire -> if (verdict.recoveryCommitted.isNotEmpty()) byRecovery else byTrusted
            is RuleStatement.Abandon -> {
                // Only a still-valid proposer gives up its own amendment, and only one that has not
                // gathered its signatures where the abandon was signed: an abandon cannot void an
                // amendment that already counts. An unauthorised abandon still spends its own dot.
                val amendment = byHash[s.abandoned] as? RuleStatement.Amend<K, H>
                device != null && amendment != null && amendment.proposer == s.proposer &&
                    amendment.hash in ctx && amendment.hash !in verdict.counted && s.proposer in verdict.keys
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
            // A recovery layout does not name its signer, so whoever signed it first is no more its
            // author than any co-signer: any of them that the context names, and that did not sign
            // the amendment, brings it down.
            val revokers = if (revocation.causal is RuleCausal.Recovery) revocation.coSigners + revocation.proposer else setOf(revocation.proposer)
            revocation.key in signers &&
                revocation.hash !in ctx &&
                revokers.any { it in appearing && it !in signers }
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
        val device = ready.map(::statement).mapNotNull { s -> s.dot?.let { s to it } }
        val byDot = device.groupBy({ it.second }, { it.first.hash })
        val sameDot = byDot.flatMap { (dot, hashes) ->
            val sorted = hashes.sorted()
            sorted.flatMapIndexed { i, a -> sorted.drop(i + 1).map { b -> Fork(dot.replica, a, b) } }
        }
        val brokenPrev = device.mapNotNull { (s, dot) ->
            val prev = prevOf(s)
            val intact = if (dot.seq == 1L) {
                prev == null
            } else {
                prev?.let { byHash[it] }?.dot == RuleDot(dot.replica, dot.seq - 1)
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

    private fun seqOf(s: RuleStatement<K, H>): Long = s.dot?.seq ?: 0L

    /**
     * One statement per layout hash, every signer kept. A device layout names its signer (the dot),
     * so its copies differ only in co-signers. A recovery layout does not, so copies arrive with
     * different first signers: anyone who sees it can sign it too. That is attacker input and never
     * throws: the proposer is the smallest signer among copies whose first signer was ever
     * committed as a recovery method (all copies if none was), the other copies' signers become
     * co-signers, and a copy whose first signer was never committed is dropped. Copies that differ
     * in anything else are a hash collision, which a real layout hash rules out.
     */
    private fun unionSigners(copies: List<RuleStatement<K, H>>, everRecovery: Set<K>): RuleStatement<K, H> {
        val kept = if (copies.first().causal is RuleCausal.Recovery) {
            copies.filter { it.proposer in everRecovery }.ifEmpty { copies }
        } else {
            val signer = copies.minOf { it.proposer }
            copies.filter { it.proposer == signer } // two device signers on one layout is a collision too
        }
        val proposer = kept.minOf { it.proposer }
        val coSigners = kept.flatMap { it.coSigners + it.proposer }.toSet() - proposer
        val merged = withSigners(kept.first { it.proposer == proposer }, proposer, coSigners)
        require(kept.all { withSigners(it, proposer, coSigners) == merged }) { "two layouts share hash ${merged.hash}" }
        return merged
    }

    private fun withSigners(s: RuleStatement<K, H>, proposer: K, coSigners: Set<K>): RuleStatement<K, H> = when (s) {
        is RuleStatement.Endorse -> s.copy(proposer = proposer, coSigners = coSigners)
        is RuleStatement.Revoke -> s.copy(proposer = proposer, coSigners = coSigners)
        is RuleStatement.Amend -> s.copy(proposer = proposer, coSigners = coSigners)
        is RuleStatement.Retire -> s.copy(proposer = proposer, coSigners = coSigners)
        is RuleStatement.Abandon -> s.copy(proposer = proposer, coSigners = coSigners)
        is RuleStatement.Inception, is RuleStatement.Receipt -> s
    }

    private fun empty(): TenJudgement<K, H> = TenJudgement(emptyMap(), false, emptySet(), emptySet(), emptySet())
}
