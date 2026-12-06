package us.tractat.kuilt.identity

/**
 * The statements a device shows a host to prove one of a persona's keys, as [PersonaGraph.proofFor]
 * picks them: enough for the host to see the key is valid, and then whatever news fits.
 *
 * A host builds a graph from them like any other statements, by [PersonaGraph.of] the inception and
 * [merge] the rest; nothing here is trusted on its own say-so.
 *
 * **[wireSize] is not the size of a frame.** It is each statement's [wire][PersonaStatement.wire]
 * added up and nothing else: no count of the statements, no length prefix before each one, nothing a
 * transport wraps around them. A caller sizing a frame adds its own list and length framing on top,
 * and passes [PersonaGraph.proofFor] a budget that leaves room for it.
 */
public class PersonaProof(statements: List<PersonaStatement>) {
    /** The statements, in the order they were picked: the minimal proof in hash order, then the news. */
    public val statements: List<PersonaStatement> = statements.toList()

    /** The bytes [statements] take on the wire, each statement's own, with no list or length framing. */
    public val wireSize: Int = this.statements.sumOf { it.wire.size }

    override fun toString(): String = "PersonaProof(${statements.size} statements, $wireSize bytes)"
}

/**
 * The proof [key] presents to a host that has already seen the keys in [hostHasSeen]: the **minimal
 * proof** the host needs, then **news** up to [budgetBytes] (spec § *Persona graph*, *Size*).
 *
 * A host that builds a graph from the minimal proof alone finds [key] exactly as valid as this graph
 * does. Every key it has seen that this graph holds invalid, it holds invalid too, even beside the
 * endorsements that made that key a key, which a host that saw it holds. The minimal proof is:
 *
 * - the inception;
 * - [key]'s endorsement paths: every endorsement of it that counts and is not killed, and the same
 *   for each device key that signed one, up to the first key or a recovery method;
 * - a retirement that counts, which leaves every key invalid;
 * - otherwise, for [key], each key on those paths and each key in [hostHasSeen] that this graph holds
 *   invalid, the **cheapest reason** it is invalid: for each endorsement of it, the revocation that
 *   kills or cuts it, or the revocations that leave its signer carrying nothing, whichever adds fewer
 *   bytes;
 * - both sides of any fork by those keys;
 * - and everything those statements' contexts name, followed down, so the host holds none of them.
 *
 * It never carries a revocation only because it exists, and never a key's own revocation when the
 * key is invalid more cheaply without it. A thief that endorsed keys and then revoked them by the
 * thousand, from the end of a chain it wrote, chooses nothing here: each of those keys is already
 * invalid through the revocation of the thief, which an honest path carries anyway (#4047).
 *
 * **A known limit, accepted for phase 1 (#4068).** A key that is invalid **only** through a thief's
 * revocation brings that revocation and the thief's whole chain, since nothing smaller shows a host
 * the key is gone, and a revoked thief can manufacture that at will. A stolen trusted device T
 * that saw an honest device H's endorsement can, even after the owner revokes T, sign from a
 * context that leaves its own revocation out, write a thousand statements, and then revoke H. That
 * revocation stands and kills H's endorsement, so H is invalid, and every host that has seen H gets
 * about 460 KB with the proof of any honest key. The proof stays correct; only its size is the
 * thief's to choose. The work stays linear in what the proof carries.
 *
 * News is every other statement the graph judges, added in priority order while it fits: retirements
 * first, then revocations of a trusted key (the first key, or a key some endorsement names as
 * trusted), then the rest, and last every statement that does not count, whatever its kind: it never
 * will (rule 1) and changes no verdict, so a thief's retirements that cannot stand never crowd out a
 * revocation of the thief. Within each, by hash. Each comes with what its context names, and one
 * that does not fit is skipped for the next.
 *
 * **When the minimal proof alone is larger than [budgetBytes]** the proof is returned whole, with no
 * news, and its [wireSize][PersonaProof.wireSize] is over the budget: that is the report. A path is
 * never cut to fit, since a cut path proves nothing.
 *
 * A graph that is retired proves no key valid; its proof still carries the retirement, which is the
 * news a host most needs.
 *
 * @throws IllegalArgumentException when [budgetBytes] is negative.
 */
public fun PersonaGraph.proofFor(key: DidKey, hostHasSeen: Set<DidKey>, budgetBytes: Int): PersonaProof =
    proofFor(key, hostHasSeen, budgetBytes, ProofWork())

/**
 * What one [proofFor] walked: every statement each closure or cost walk visited, counted once per
 * visit. A test reads it to bound the work a thief can make a proof do; nothing else does.
 */
internal class ProofWork {
    var visited: Int = 0
}

/** [proofFor], counting its walks into [work]. */
internal fun PersonaGraph.proofFor(key: DidKey, hostHasSeen: Set<DidKey>, budgetBytes: Int, work: ProofWork): PersonaProof {
    require(budgetBytes >= 0) { "a proof's budget is 0 bytes or more, not $budgetBytes" }
    val judged = statements.map { it as PersonaScopedStatement }
    val byHash = judged.associateBy { it.hash }
    val inception = judged.filterIsInstance<Inception>().single()
    val counted = counted
    val killed = killed()

    // The endorsement paths: walk up from [key] through endorsements that count and are not killed.
    val live = judged.filterIsInstance<Endorsement>().filter { it.hash in counted && it.hash !in killed }.groupBy { it.key }
    val pathKeys = LinkedHashSet<DidKey>()
    val path = LinkedHashSet<StatementHash>()
    val toVisit = ArrayDeque(listOf(key))
    while (toVisit.isNotEmpty()) {
        val next = toVisit.removeFirst()
        if (!pathKeys.add(next)) continue
        for (e in live[next].orEmpty()) {
            path += e.hash
            // A recovery method is a carrier: nothing endorses it, so the path ends there.
            if (e.causal is CausalFields.Device) toVisit += e.proposer
        }
    }

    val touched = pathKeys + hostHasSeen.sortedBy { it.value }
    val retirements = judged.filterIsInstance<Retirement>().filter { it.hash in counted }.map { it.hash }
    val forkSides = forks.filter { it.key in touched }.flatMap { listOf(it.first.hash, it.second.hash) }

    val sizes = HashMap<StatementHash, Int>()
    fun sizeOf(hash: StatementHash): Int = sizes.getOrPut(hash) { byHash.getValue(hash).wire.size }

    val minimal = HashSet<StatementHash>()
    extend(minimal, listOf(inception.hash) + path + retirements + forkSides, byHash, work)
    // A retirement that counts leaves no key valid in any set that holds it (P8), so it is reason
    // enough for every key; otherwise each touched key the graph holds invalid brings its cheapest.
    if (retirements.isEmpty()) {
        val reasons = InvalidityReasons(this, judged, byHash, ::sizeOf, work)
        for (k in touched) if (!isValid(k)) reasons.addTo(minimal, k)
    }
    val picked = LinkedHashSet<StatementHash>(minimal.sorted())
    var size = picked.sumOf(::sizeOf)

    val trusted = judged.filterIsInstance<Endorsement>().filter { it.rank == DeviceRank.Trusted }.map { it.key }.toSet() + inception.firstKey
    // A statement that does not count never will (rule 1) and changes no verdict, so it goes last
    // whatever its kind: a thief's retirements that cannot stand must not crowd out a revocation of it.
    fun tier(s: PersonaScopedStatement): Int = when {
        s.hash !in counted -> 3
        s is Retirement -> 0
        s is Revocation && s.key in trusted -> 1
        else -> 2
    }
    val news = judged.filter { it.hash !in picked }.sortedWith(compareBy<PersonaScopedStatement> { tier(it) }.thenBy { it.hash })
    for (s in news) {
        if (s.hash in picked) continue
        // The statement alone does not fit, so neither does it with its context: skip the walk.
        if (size + sizeOf(s.hash) > budgetBytes) continue
        val extra = HashSet<StatementHash>().also { extend(it, listOf(s.hash), byHash, work, skip = picked) }
        val extraSize = extra.sumOf(::sizeOf)
        if (size + extraSize > budgetBytes) continue
        // What its context names first, then the statement itself.
        picked += (extra - s.hash).sorted()
        picked += s.hash
        size += extraSize
    }
    return PersonaProof(picked.map { byHash.getValue(it) })
}

/**
 * Why [graph] holds a key invalid, as statements a host can check: for a key that is invalid, the
 * cheapest reason the graph holds, so a thief who wrote a long chain cannot choose how big an
 * honest key's proof is (#4047).
 *
 * A reason is sound when a host that holds it, closed, holds the key invalid whatever else of this
 * graph's statements it holds: in particular beside the endorsements that made the key a key, which
 * a host that has seen it has. Everything here rests on four properties of the rules, each local to
 * a statement and what its context names: whether a statement stands (rule 1); whether a revocation
 * kills an endorsement (rule 3), which then stays killed in every superset (P4); whether a standing
 * reveal of the endorsed key kills it (#4066), which reads only the reveal, so it too stays killed;
 * and rule 5's cut of the first key's endorsements by one standing revocation of it that does not
 * keep the endorsed key.
 *
 * Every endorsement of a key that counts must then be broken, one of two ways:
 *
 * - **by a killing statement**: one the judgement found kills it ([PersonaGraph.killedBy]): a
 *   revocation, or a reveal of the endorsed key; or a revocation of the first key that cuts it;
 * - **by its signer**: the signer is not a carrier (rule 4). That holds when every trusted
 *   endorsement reaching it from a carrier, through other keys that are not carriers, is broken by
 *   a revocation; the endorsements among those keys need nothing, since without a carrier above
 *   them none of them carries.
 *
 * Of the two, the one that adds fewer bytes to what the proof already holds wins, the signer's on a
 * tie, and among revocations the cheapest, then the smaller hash. A junk key's endorsement is
 * broken by its signer, whose revocation the honest path already carries, rather than by the
 * thief's revocation of it and the chain behind that.
 *
 * **Work.** Nothing here judges: which revocations kill what was settled when the graph was. A
 * candidate's cost is walked only until it reaches the cheapest found so far, and never into what
 * the proof already holds, so a candidate a thief made costly is walked no further than the reason
 * that wins, and a revocation that kills nothing is never a candidate at all.
 *
 * Every walk is in hash order and every choice ends on a hash, so the reason is the same on every
 * replica and target.
 */
private class InvalidityReasons(
    private val graph: PersonaGraph,
    judged: List<PersonaScopedStatement>,
    private val byHash: Map<StatementHash, PersonaScopedStatement>,
    private val sizeOf: (StatementHash) -> Int,
    private val work: ProofWork,
) {
    private val first = graph.inceptionStatement.firstKey
    private val endorsementsOf: Map<DidKey, List<Endorsement>> =
        judged.filterIsInstance<Endorsement>().filter { it.hash in graph.counted }.groupBy { it.key }
    private val revocationsOf: Map<DidKey, List<Revocation>> =
        judged.filterIsInstance<Revocation>().filter { it.hash in graph.counted }.groupBy { it.key }
    private val notCarrierMemo = HashMap<DidKey, List<StatementHash>>()

    /**
     * Adds to [held], the proof so far and closed under contexts, a reason that shows [key] invalid
     * to a host. Only for a key the graph holds invalid, in a graph with no retirement that counts.
     */
    fun addTo(held: MutableSet<StatementHash>, key: DidKey) {
        // A recovery method is never a valid key (rule 4), whatever a host holds.
        if (graph.namesARecoveryMethod(key)) return
        // The first key is always a carrier; only a standing revocation of it ends its validity (rule 5).
        if (key == first) {
            val revocation = cheapest(revocationsOf[first].orEmpty().map { it.hash }, held, below = null) ?: unexplained(key)
            extend(held, listOf(revocation), byHash, work)
            return
        }
        for (e in endorsementsOf[key].orEmpty()) {
            val bySigner = if (e.causal is CausalFields.Device && !isCarrier(e.proposer)) notCarrier(e.proposer, held) else null
            val signerCost = bySigner?.let { cost(it, held, limit = null) }
            val byRevocation = revocationBreaking(e, held, below = signerCost)
            extend(held, byRevocation?.let(::listOf) ?: bySigner ?: unexplained(key), byHash, work)
        }
    }

    private fun isCarrier(key: DidKey): Boolean = key == first || graph.validKeys[key] == DeviceRank.Trusted

    /**
     * The bytes [seeds]' closure adds to [have], which is closed under contexts, so the walk stops
     * at anything [have] holds. Null once the sum reaches [limit], where the walk ends.
     */
    private fun cost(seeds: List<StatementHash>, have: Set<StatementHash>, limit: Int?): Int? {
        if (limit != null && limit <= 0) return null
        var sum = 0
        val seen = HashSet<StatementHash>()
        val stack = ArrayDeque(seeds)
        while (stack.isNotEmpty()) {
            val hash = stack.removeLast()
            if (hash in have || !seen.add(hash)) continue
            work.visited++
            sum += sizeOf(hash)
            if (limit != null && sum >= limit) return null
            stack += byHash.getValue(hash).causal.context.map { it.hash }
        }
        return sum
    }

    /** Of [candidates], the one adding fewest bytes to [have], and fewer than [below]; ties to the smaller hash. */
    private fun cheapest(candidates: List<StatementHash>, have: Set<StatementHash>, below: Int?): StatementHash? {
        var best = below
        var chosen: StatementHash? = null
        for (hash in candidates.distinct().sorted()) {
            val size = cost(listOf(hash), have, limit = best) ?: continue
            best = size
            chosen = hash
        }
        return chosen
    }

    /**
     * The cheapest statement that breaks [e] on its own, adding fewer than [below] bytes when
     * given, or null: a revocation or reveal the judgement found kills it ([PersonaGraph.killedBy]),
     * or a revocation of the first key that cuts it (rule 5).
     */
    private fun revocationBreaking(e: Endorsement, have: Set<StatementHash>, below: Int?): StatementHash? {
        val cuts = if (e.causal is CausalFields.Device && e.proposer == first) revocationsOf[first].orEmpty().filter { e.key !in it.keep }.map { it.hash } else emptyList()
        return cheapest(cuts + graph.killedBy(e.hash), have, below)
    }

    /**
     * Seeds showing [key], a device that is not a carrier here, is not one to a host either: the
     * revocations breaking every trusted endorsement that reaches it from a carrier, through keys
     * that are not carriers.
     */
    private fun notCarrier(key: DidKey, held: Set<StatementHash>): List<StatementHash> = notCarrierMemo.getOrPut(key) {
        val region = LinkedHashSet<DidKey>()
        val frontier = ArrayList<Endorsement>()
        val toVisit = ArrayDeque(listOf(key))
        while (toVisit.isNotEmpty()) {
            val next = toVisit.removeFirst()
            if (!region.add(next)) continue
            for (e in endorsementsOf[next].orEmpty()) {
                if (e.rank != DeviceRank.Trusted) continue
                if (e.causal is CausalFields.Recovery || isCarrier(e.proposer)) frontier += e else toVisit += e.proposer
            }
        }
        val have = HashSet(held)
        frontier.sortedBy { it.hash }.map { e ->
            val hash = revocationBreaking(e, have, below = null) ?: unexplained(key)
            extend(have, listOf(hash), byHash, work)
            hash
        }
    }

    /**
     * The graph holds [key] invalid and none of its statements shows why. The rules make every
     * endorsement of an invalid key killed, cut or signed by a key that carries nothing, so this
     * cannot happen; a broken invariant throws rather than proving a key a host could see valid.
     */
    private fun unexplained(key: DidKey): Nothing =
        throw IllegalStateException("the graph holds ${key.value} invalid, and none of its statements shows why")
}

/**
 * Adds to [into] [seeds] and every statement their contexts name, followed down, except what [skip]
 * holds. [into] and [skip] are each closed under contexts, so the walk stops at either. Every judged
 * statement's context names only judged statements (a graph judges nothing held), so every hash
 * resolves.
 */
private fun extend(
    into: MutableSet<StatementHash>,
    seeds: List<StatementHash>,
    byHash: Map<StatementHash, PersonaScopedStatement>,
    work: ProofWork,
    skip: Set<StatementHash> = emptySet(),
) {
    val stack = ArrayDeque(seeds)
    while (stack.isNotEmpty()) {
        val hash = stack.removeLast()
        if (hash in skip || !into.add(hash)) continue
        work.visited++
        stack += byHash.getValue(hash).causal.context.map { it.hash }
    }
}

