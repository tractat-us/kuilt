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
