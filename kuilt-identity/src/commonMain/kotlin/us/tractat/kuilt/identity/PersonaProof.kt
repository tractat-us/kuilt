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
 * does, and finds every revocation that counts against a key it has seen. The minimal proof is:
 *
 * - the inception;
 * - [key]'s endorsement paths: every endorsement of it that counts and is not killed, and the same
 *   for each device key that signed one, up to the first key or a recovery method;
 * - every revocation that counts against [key], a key on those paths, or a key in [hostHasSeen];
 * - a retirement that counts, which touches every key;
 * - both sides of any fork by those keys;
 * - and everything those statements' contexts name, followed down, so the host holds none of them.
 *
 * It never carries a revocation only because it exists. A key that a thief endorsed and then
 * revoked by the thousand adds nothing here unless the host has seen it.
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
public fun PersonaGraph.proofFor(key: DidKey, hostHasSeen: Set<DidKey>, budgetBytes: Int): PersonaProof {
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

    val touched = pathKeys + hostHasSeen
    val revocations = judged.filterIsInstance<Revocation>().filter { it.hash in counted && it.key in touched }.map { it.hash }
    val retirements = judged.filterIsInstance<Retirement>().filter { it.hash in counted }.map { it.hash }
    val forkSides = forks.filter { it.key in touched }.flatMap { listOf(it.first.hash, it.second.hash) }

    val sizes = HashMap<StatementHash, Int>()
    fun sizeOf(hash: StatementHash): Int = sizes.getOrPut(hash) { byHash.getValue(hash).wire.size }

    val minimal = closure(listOf(inception.hash) + path + revocations + retirements + forkSides, byHash)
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
        val extra = closure(listOf(s.hash), byHash) - picked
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
 * [seeds] and every statement their contexts name, followed down. Every judged statement's context
 * names only judged statements (a graph judges nothing held), so every hash resolves.
 */
private fun closure(seeds: List<StatementHash>, byHash: Map<StatementHash, PersonaScopedStatement>): Set<StatementHash> {
    val seen = HashSet<StatementHash>()
    val stack = ArrayDeque(seeds)
    while (stack.isNotEmpty()) {
        val hash = stack.removeLast()
        if (!seen.add(hash)) continue
        stack += byHash.getValue(hash).causal.context.map { it.hash }
    }
    return seen
}
