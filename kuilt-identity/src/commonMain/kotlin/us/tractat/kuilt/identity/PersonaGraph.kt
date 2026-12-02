package us.tractat.kuilt.identity

/**
 * Everything one device knows about one persona: its signed statements, and the verdict they give
 * on which keys speak for it now.
 *
 * A persona has no server. Its devices add and remove each other by signing statements, and the
 * statements travel between devices in any order. A graph holds the ones it has seen and answers
 * "*which of my devices still count?*" ([validKeys]) by the persona's rules, which read the
 * statements alone: two devices that hold the same statements give the same answer, whatever order
 * they arrived in. [merge] takes in more.
 *
 * **What it keeps.** One copy of each statement, by [hash][PersonaStatement.hash], stored as its
 * layout and its proposer's smallest signature that checks out (ruling B on #3971). Every other
 * signature a copy lists is discarded and never a reason to refuse it, so every replica stores the
 * same bytes and a stranger's co-signature can neither void a statement nor grow it. A copy with no
 * good signature by its proposer is evidence of nothing and is refused. This version judges the
 * inception, endorsements, revocations and retirements; it drops amendments and abandons without
 * storing or passing them on (#3971 S2, S4).
 *
 * **Held statements.** A statement names what its signer had seen, by hash. Until all of that has
 * arrived it is [held]: kept, never judged, and never followed into. At most [MAX_HELD] are held per
 * persona; past that the newest to arrive are dropped, so a flood of statements naming hashes
 * nobody holds costs the sender, not the graph.
 *
 * **Forks.** A key that signs two statements at one place in its count is reported in [forks] and
 * loses nothing by it (spec Decided 28).
 *
 * The graph is immutable: [merge] returns a new one, so one graph is safe to read from any thread.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaGraph
 */
public class PersonaGraph private constructor(
    private val inception: Inception,
    private val readyByHash: Map<StatementHash, PersonaScopedStatement>,
    private val heldInArrival: List<PersonaScopedStatement>,
    private val validity: Validity<GraphKey, StatementHash>,
    private val translation: GraphTranslation,
) {
    /** The persona these statements are about. */
    public val persona: PersonaId get() = inception.persona

    /** The statements judged, the inception among them, in hash order, each as stored: one signature, its proposer's. */
    public val statements: List<PersonaStatement> = readyByHash.values.toList()

    /** The statements waiting on something their context names, in arrival order; never judged. */
    public val held: List<PersonaStatement> get() = heldInArrival

    /** The hashes handed to the rules: exactly [statements]'. A test reads it to show no held statement was. */
    internal val judged: Set<StatementHash> get() = translation.judged

    /** The statements that count (rules 1 and 2), for the property tests' P4. */
    internal val counted: Set<StatementHash> get() = validity.counted

    /** Rule 3's killed endorsements, for the property tests' P4. */
    internal fun killed(): Set<StatementHash> = PersonaEngine(translation.rules, mutant = null).killed()

    /** Every fork among [statements], in key and hash order. */
    public val forks: List<PersonaFork> = validity.forks.mapNotNull { fork ->
        // A fork's first side is always held here: a statement at seq 2 or later names a prev (its
        // causal fields refuse otherwise), and it is judged only once that prev is.
        val first = fork.first?.let { readyByHash[it] } ?: return@mapNotNull null
        val second = readyByHash[fork.second] ?: return@mapNotNull null
        val key = fork.key as? GraphKey.Signer ?: return@mapNotNull null
        PersonaFork(key.didKey, first, second)
    }

    /** The persona's device keys that speak for it now, with their ranks, in key order. Empty once retired. */
    public val validKeys: Map<DidKey, DeviceRank> = validity.keys.entries
        .mapNotNull { (key, rank) -> (key as? GraphKey.Signer)?.let { it.didKey to rank.toDeviceRank() } }
        .toMap()

    /** Whether a retirement counts: no key speaks for the persona again. */
    public val isRetired: Boolean get() = validity.retired

    /** Whether [key] speaks for the persona now, at either rank. */
    public fun isValid(key: DidKey): Boolean = key in validKeys

    /**
     * [key]'s newest statement among [statements]: its highest seq, and the smaller hash if it
     * forked there. `null` if it has signed none, or is a recovery method, which keeps no count.
     */
    public fun lastOf(key: DidKey): PersonaScopedStatement? = readyByHash.values
        .filter { (it.causal as? CausalFields.Device)?.dot?.replica == key.replica }
        .sortedWith(compareByDescending<PersonaScopedStatement> { (it.causal as CausalFields.Device).dot.seq }.thenBy { it.hash })
        .firstOrNull()

    /**
     * The context [key] signs its next statement from: the persona's honest write (spec § *How an
     * honest device writes*). It starts from what made [key] a key and everything [key] signed, and
     * adds each other statement only while [key] still has authority with it. A device a thief
     * revoked still revokes the thief from here. Empty when the graph gives [key] no authority at
     * all; a recovery method the persona committed to is named here by its key.
     */
    public fun authorityContext(key: DidKey): List<ContextEntry> {
        // A P-256 recovery key that has signed nothing yet is still blinded here; the writer names
        // itself, so its own commitment is revealed for its own write. Nothing else is judged
        // differently: every statement naming that key had revealed it already.
        val translation = translation.revealing(CommittedKey(key, SignatureKind.P256, rpId = ""))
        val engine = PersonaEngine(translation.rules, mutant = null)
        return engine.authorityContext(translation.keyFor(key), ownPath = null)
            // Every entry names a statement's proposer, and a blinded commitment proposes nothing.
            .mapNotNull { entry -> (entry.replica as? GraphKey.Signer)?.let { ContextEntry(it.didKey.replica, entry.seq, entry.hash) } }
    }

    /** [merge], here because it reads the stored copies. */
    internal suspend fun mergeWith(incoming: Collection<PersonaStatement>, scheme: KeyScheme): PersonaMerge {
        val commitments = inception.recoveryCommitments.toSet()
        val salt = inception.salt
        val working = LinkedHashMap<StatementHash, PersonaScopedStatement>()
        for (s in readyByHash.values) working[s.hash] = s
        for (s in heldInArrival) working[s.hash] = s
        val refused = ArrayList<PersonaStatement>()
        var discarded = 0
        for (copy in incoming) {
            val scoped = copy as? PersonaScopedStatement
            if (scoped == null || scoped.persona != persona || !scoped.isJudgedInV1()) {
                refused += copy
                continue
            }
            discarded += copy.signatures.count { it.signer != copy.proposer }
            val had = working[copy.hash]
            val current = had?.signatures?.single()
            val chosen = chooseSignature(scoped, current, commitments, salt, scheme)
            when {
                chosen == null -> refused += copy
                chosen != current -> working[copy.hash] = scoped.storedWith(chosen)
            }
        }
        val (graph, dropped) = assemble(inception, working.values.toList())
        val added = graph.readyByHash.values.filter { it.hash !in readyByHash }
        val before = forks.toSet()
        return PersonaMerge(graph, added, refused + dropped, graph.forks.filter { it !in before }, discarded)
    }

    override fun toString(): String =
        "PersonaGraph($persona, ${statements.size} statements, ${held.size} held, ${forks.size} forks, valid=${validKeys.keys.map { it.value }})"

    public companion object {
        /** The most statements held per persona, waiting on what their context names. */
        public const val MAX_HELD: Int = 256

        /**
         * The graph of [inception]'s persona with nothing in it but the inception, or `null` when no
         * signature by its first key checks out in [scheme].
         *
         * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is
         *   not a verdict on any signature.
         */
        public suspend fun of(inception: Inception, scheme: KeyScheme): PersonaGraph? {
            val commitments = inception.recoveryCommitments.toSet()
            val chosen = chooseSignature(inception, null, commitments, inception.salt, scheme) ?: return null
            return assemble(inception.withOnly(chosen), listOf(inception.withOnly(chosen))).first
        }

        /**
         * The graph over [arrival], the stored copies in the order they arrived, with what it had to
         * drop past [MAX_HELD]. Ready is decided here, before the rules see anything, so a held
         * statement is never handed to them.
         */
        private fun assemble(inception: Inception, arrival: List<PersonaScopedStatement>): Pair<PersonaGraph, List<PersonaScopedStatement>> {
            val byHash = arrival.associateBy { it.hash }
            val ready = readySet(arrival, byHash)
            val translation = GraphTranslation(inception, ready.map { byHash.getValue(it) })
            val validity = PersonaEngine(translation.rules, mutant = null).validity()
            // The rules hold nothing the pass above found ready; anything they did hold is held here too.
            val judged = ready - validity.held
            val waiting = arrival.filter { it.hash !in judged }
            val kept = waiting.take(MAX_HELD)
            val dropped = waiting.drop(MAX_HELD)
            val readyByHash = judged.sorted().associateWith { byHash.getValue(it) }
            return PersonaGraph(inception, readyByHash, kept, validity, translation) to dropped
        }

        /**
         * The hashes whose context, and `prev`, name statements that are here and ready themselves,
         * each named as its signer wrote it: a device statement by key and seq, a recovery-signed one
         * by key with seq 0.
         */
        private fun readySet(arrival: List<PersonaScopedStatement>, byHash: Map<StatementHash, PersonaScopedStatement>): Set<StatementHash> {
            val ready = LinkedHashSet<StatementHash>()
            fun names(entry: ContextEntry, named: PersonaScopedStatement): Boolean = when (val causal = named.causal) {
                is CausalFields.Device -> causal.dot.replica == entry.replica && causal.dot.seq == entry.seq
                is CausalFields.Recovery -> entry.seq == 0L && causal.signer.replica == entry.replica
            }
            fun dependenciesReady(s: PersonaScopedStatement): Boolean {
                val causal = s.causal
                val prev = (causal as? CausalFields.Device)?.prev
                return (prev == null || prev in ready) && causal.context.all { entry ->
                    val named = byHash[entry.hash]
                    named != null && named.hash in ready && names(entry, named)
                }
            }
            var changed = true
            while (changed) {
                changed = false
                for (s in arrival) {
                    if (s.hash !in ready && dependenciesReady(s)) {
                        ready += s.hash
                        changed = true
                    }
                }
            }
            return ready
        }

        /**
         * The signature to store for [copy]: its proposer's smallest that checks out, weighed with
         * [current], the one already stored (and checked) for that hash. For a recovery-signed
         * statement one that reveals a commitment of the persona comes first, so the stored entry is
         * the one the persona's rules can read the recovery method from. A copy's other entries are
         * never checked. `null` when neither [current] nor any entry by the proposer checks out.
         */
        private suspend fun chooseSignature(
            copy: PersonaScopedStatement,
            current: StatementSignature?,
            commitments: Set<Commitment>,
            salt: ByteArray,
            scheme: KeyScheme,
        ): StatementSignature? {
            val fixedKind = copy.proposerKind
            val reveals = copy.causal is CausalFields.Recovery
            val order = compareBy<StatementSignature> { if (reveals && Commitment.of(it.committedKey(), salt) in commitments) 0 else 1 }
                .thenComparator { a, b -> compareUnsigned(a.valueUnsafe(), b.valueUnsafe()) }
                .thenBy { it.kind.ordinal }
            val candidates = copy.signatures
                .filter { it.signer == copy.proposer && (fixedKind == null || it.kind == fixedKind) }
                .distinct()
                .sortedWith(order)
            for (candidate in candidates) {
                if (current != null && order.compare(candidate, current) >= 0) return current
                if (candidate.verifies(copy, scheme)) return candidate
            }
            return current
        }
    }
}

/**
 * Takes in [incoming], from another device or a room, and returns what changed. Statements of
 * another persona, kinds this version does not judge, and copies no proposer signature of which
 * checks out are [refused][PersonaMerge.refused]; every other signature a copy lists is discarded.
 * A copy of a statement already held is merged into it: the stored signature becomes the smaller
 * good one, and nothing else changes.
 *
 * Merging is order-free: the same statements, merged in any order or in any batches, give the same
 * stored bytes and the same verdict, up to the [PersonaGraph.MAX_HELD] bound on held statements.
 *
 * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is not a
 *   verdict on any signature.
 */
public suspend fun PersonaGraph.merge(incoming: Collection<PersonaStatement>, scheme: KeyScheme): PersonaMerge = mergeWith(incoming, scheme)

/**
 * What one [merge] did: the new [graph], the statements it [added] to the judged set (a held one that
 * became ready included), those it [refused] and did not store, and the [newForks] it brought to light.
 */
public class PersonaMerge internal constructor(
    /** The graph after the merge. */
    public val graph: PersonaGraph,
    /** Statements judged now that were not before, as stored, in hash order. */
    public val added: List<PersonaStatement>,
    /**
     * Statements not stored: another persona's, an amendment or abandon (this version drops them), a
     * copy no proposer signature of which checks out, or a held statement past [PersonaGraph.MAX_HELD].
     */
    public val refused: List<PersonaStatement>,
    /** Forks the graph reports now that it did not before. */
    public val newForks: List<PersonaFork>,
    /** How many listed signatures by a key other than the proposer this merge discarded. */
    internal val discardedCoSignatures: Int,
)

/**
 * The endorsements this merge added that none of [own] signed: devices someone else added to the
 * persona. With [PersonaMerge.newForks], what a device tells the person about (spec Decided 4): "*a
 * new device was added*", in the app's own words.
 */
public fun PersonaMerge.endorsementsNotBy(own: Set<DidKey>): List<Endorsement> =
    added.filterIsInstance<Endorsement>().filter { it.proposer !in own }

/** Whether this version judges [this]'s kind: amendments and abandons it drops (#3971 S2, S4). */
private fun PersonaScopedStatement.isJudgedInV1(): Boolean = when (this) {
    is Inception, is Endorsement, is Revocation, is Retirement -> true
    is Amendment, is Abandoned -> false
}

/** [this] stored with [signature] alone; only for a kind [isJudgedInV1] keeps. */
private fun PersonaScopedStatement.storedWith(signature: StatementSignature): PersonaScopedStatement = when (this) {
    is Inception -> withOnly(signature)
    is Endorsement -> withOnly(signature)
    is Revocation -> withOnly(signature)
    is Retirement -> withOnly(signature)
    is Amendment, is Abandoned -> throw IllegalStateException("a v1 graph never stores ${this::class.simpleName}")
}

private fun Rank.toDeviceRank(): DeviceRank = when (this) {
    Rank.Trusted -> DeviceRank.Trusted
    Rank.Ordinary -> DeviceRank.Ordinary
}

private fun DeviceRank.toRank(): Rank = when (this) {
    DeviceRank.Trusted -> Rank.Trusted
    DeviceRank.Ordinary -> Rank.Ordinary
}

/**
 * A key as the persona's rules see it. A [Signer] is a key with the kind it signs in and, for a
 * passkey, its relying party: device keys are always P-256 with no relying party, and a recovery
 * method is whatever its revealing signature says. A [Blinded] key is a recovery commitment no
 * statement has revealed yet: it still counts as a recovery method (so a device cannot retire a
 * persona that commits one), and it signs nothing.
 */
internal sealed class GraphKey : Comparable<GraphKey> {
    data class Signer(val didKey: DidKey, val kind: SignatureKind, val rpId: String) : GraphKey()

    data class Blinded(val commitment: Commitment) : GraphKey()

    override fun compareTo(other: GraphKey): Int = when (this) {
        is Signer -> when (other) {
            is Signer -> compareValuesBy(this, other, { it.didKey.value }, { it.kind.ordinal }, { it.rpId })
            is Blinded -> -1
        }
        is Blinded -> when (other) {
            is Signer -> 1
            is Blinded -> commitment.compareTo(other.commitment)
        }
    }

    companion object {
        fun device(key: DidKey): GraphKey = Signer(key, SignatureKind.P256, rpId = "")

        fun of(committed: CommittedKey): GraphKey = Signer(committed.key, committed.kind, committed.rpId)
    }
}

/**
 * [ready], the judged statements, as the rules read them. Recovery commitments are revealed two
 * ways, each from bytes that checked out or that the layout fixes: a recovery-signed statement's
 * stored signature reveals its signer with its kind and relying party, and any key a layout names
 * reveals itself as a P-256 commitment, so an endorsement of a committed recovery key is known for
 * one wherever it is judged. The rest stay [GraphKey.Blinded].
 */
internal class GraphTranslation(
    private val inception: Inception,
    private val ready: List<PersonaScopedStatement>,
    private val alsoRevealed: CommittedKey? = null,
) {
    private val salt = inception.salt
    private val commitments = inception.recoveryCommitments.toSet()
    private val byHash = ready.associateBy { it.hash }
    private val revealed: Map<Commitment, CommittedKey> = buildMap {
        fun reveal(key: CommittedKey) {
            val commitment = Commitment.of(key, salt)
            if (commitment in commitments) put(commitment, key)
        }
        alsoRevealed?.let(::reveal)
        for (s in ready) {
            when (s.causal) {
                is CausalFields.Recovery -> reveal(s.signatures.single().committedKey())
                is CausalFields.Device -> Unit
            }
            for (key in s.namedKeys()) reveal(CommittedKey(key, SignatureKind.P256, rpId = ""))
        }
    }

    val judged: Set<StatementHash> = byHash.keys

    /** This translation with [key] revealed too, if the persona commits to it and nothing revealed it yet. */
    fun revealing(key: CommittedKey): GraphTranslation {
        val commitment = Commitment.of(key, salt)
        return if (commitment in commitments && commitment !in revealed) GraphTranslation(inception, ready, key) else this
    }

    val rules: List<RuleStatement<GraphKey, StatementHash>> = ready.map(::rule)

    /** The rules' key for [key]: a revealed recovery method by that key if there is one, else the device key. */
    fun keyFor(key: DidKey): GraphKey =
        revealed.values.filter { it.key == key }.map(GraphKey::of).minOrNull() ?: GraphKey.device(key)

    private fun proposerOf(s: PersonaScopedStatement): GraphKey = when (s.causal) {
        is CausalFields.Device -> GraphKey.device(s.proposer)
        is CausalFields.Recovery -> GraphKey.of(s.signatures.single().committedKey())
    }

    private fun entry(e: ContextEntry): Entry<GraphKey, StatementHash> {
        val key = DidKey.ofSyntax(e.replica.value)
        // A recovery-signed statement is named by its signer's point alone; the rules know it by the
        // kind and relying party its stored signature carries.
        val named = byHash[e.hash]
        val replica = if (e.seq == 0L && named != null && named.causal is CausalFields.Recovery && named.proposer == key) proposerOf(named) else GraphKey.device(key)
        return Entry(replica, e.seq, e.hash)
    }

    private fun causal(s: PersonaScopedStatement): RuleCausal<GraphKey, StatementHash> = when (val c = s.causal) {
        is CausalFields.Device -> RuleCausal.Device(c.dot.seq, c.prev, c.context.map(::entry))
        is CausalFields.Recovery -> RuleCausal.Recovery(c.context.map(::entry))
    }

    private fun rule(s: PersonaScopedStatement): RuleStatement<GraphKey, StatementHash> = when (s) {
        is Inception -> RuleStatement.Inception(
            hash = s.hash,
            first = GraphKey.device(s.firstKey),
            committed = s.recoveryCommitments.map { c ->
                Committed(revealed[c]?.let(GraphKey::of) ?: GraphKey.Blinded(c), Committed.Role.Recovery)
            }.toSet(),
            graceWindowMillis = null,
        )
        is Endorsement -> RuleStatement.Endorse(s.hash, causal(s), proposerOf(s), emptySet(), GraphKey.device(s.key), s.rank.toRank())
        is Revocation -> RuleStatement.Revoke(s.hash, causal(s), proposerOf(s), emptySet(), GraphKey.device(s.key), s.keep.map(GraphKey::device).toSet())
        is Retirement -> RuleStatement.Retire(s.hash, causal(s), proposerOf(s), emptySet())
        is Amendment, is Abandoned -> throw IllegalStateException("a v1 graph never judges ${s::class.simpleName}")
    }
}

/** Every key [this]'s layout names: the first key, an endorsed or revoked key, the keys a revocation keeps. */
private fun PersonaScopedStatement.namedKeys(): List<DidKey> = when (this) {
    is Inception -> listOf(firstKey)
    is Endorsement -> listOf(key)
    is Revocation -> listOf(key) + keep
    is Retirement, is Amendment, is Abandoned -> emptyList()
}
