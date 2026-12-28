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

    /**
     * The killed endorsements, by rule 3's revocations and #4066's reveals: read by a proof on every
     * admission, and by the property tests' P4. The judgement that gave [validKeys] gave these too, so reading them judges nothing again.
     */
    internal fun killed(): Set<StatementHash> = validity.killed

    /**
     * The statements that kill [endorsement], in hash order; empty when it is not killed: each
     * revocation that kills it (rule 3), and each standing reveal of its key (#4066). Each reads only
     * the killing statement, the endorsement and their contexts, so a host holding one of these and
     * the endorsement, each with what its context names, holds the endorsement killed
     * whatever else it holds (P4). Read by a proof; the judgement that gave [validKeys] gave these.
     */
    internal fun killedBy(endorsement: StatementHash): List<StatementHash> = validity.killedBy[endorsement].orEmpty()

    /** Every fork among [statements], in key and hash order. */
    public val forks: List<PersonaFork> = validity.forks.map { fork ->
        // Every fork here is two layouts at one dot, both judged. The rules' other kind, a broken
        // prev, never arises: a device statement's context names its own prev at seq - 1 (it does
        // not decode otherwise), and it is judged only once that statement is here at that dot. So
        // neither side is null and both come from the judged set, and only device statements have a
        // dot to fork at. A fork is the evidence a thief leaves, so a broken invariant here throws
        // rather than hiding one.
        val first = readyByHash.getValue(requireNotNull(fork.first) { "a fork with no first side: $fork" })
        val second = readyByHash.getValue(fork.second)
        val key = fork.key as GraphKey.Device
        PersonaFork(key.didKey, first, second)
    }

    /** The persona's device keys that speak for it now, with their ranks, in key order. Empty once retired. */
    public val validKeys: Map<DidKey, DeviceRank> = validity.keys.entries
        .mapNotNull { (key, rank) -> (key as? GraphKey.Device)?.let { it.didKey to rank.toDeviceRank() } }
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
     * revoked still revokes the thief from here.
     *
     * It is never empty: it always names at least the inception, so its size says nothing about
     * whether [key] may sign. A stranger, an ordinary device or a retired persona's device gets the
     * inception and whatever it signed; ask [hasAuthority] before signing from it. A recovery method
     * the persona commits to is found by its key: as a P-256 key, or as the passkey a statement of
     * its has already revealed. A passkey's context leaves out every statement that saw a standing
     * endorsement of the key behind it (option B on #4066), since its reveal would not stand there.
     * A passkey nothing has revealed yet is read here as the device its key may be: sign its
     * statements through [endorseAsRecovery], [revokeAsRecovery] and [retireAsRecovery], which write
     * it as the recovery method.
     */
    public fun authorityContext(key: DidKey): List<ContextEntry> = when (val writer = translation.keyFor(key)) {
        is GraphKey.Recovery -> recoveryContext(key)
        is GraphKey.Device, is GraphKey.Uncommitted -> entriesOf(PersonaEngine(translation.rules, mutant = null).authorityContext(writer, ownPath = null))
    }

    /**
     * The context the recovery method that signs with [signer] signs its next statement from: the
     * persona's honest write for a recovery method (option B, ruled on #4066). It holds everything
     * the graph judges, up to a retirement, except, for a passkey, every statement that saw a
     * standing endorsement of [signer] as a device, so the reveal the statement makes stands. A
     * passkey nothing has revealed yet writes as a recovery method too, never as the device [signer]
     * may also be.
     */
    internal fun recoveryContext(signer: DidKey): List<ContextEntry> {
        val (method, reveals) = translation.recoveryWriter(signer)
        return entriesOf(PersonaEngine(translation.rules, mutant = null).recoveryContext(method, reveals))
    }

    /**
     * Whether [key], as one of the persona's devices, has authority in its [authorityContextAsDevice]
     * (spec § *Persona graph*): that context's verdict holds it valid and trusted, in a persona not
     * retired there. An endorsement or revocation [key] signs as a device from that context stands
     * exactly when this is true. A retirement a device signs stands only when the persona commits no
     * recovery method.
     *
     * [key] is never read as a recovery method here, whatever it has signed. One key can be both: the
     * key behind a passkey can also be endorsed as a device. When the passkey signs over that
     * endorsement, its statement is refused and [key] is still a device, and this answers for the
     * device (#4105, #4125). A P-256 key the persona commits as a recovery method is no device, so
     * this is `false` for it: ask [hasAuthorityAsRecovery].
     *
     * It is a writer's question, and not [isValid]: a device a thief revoked still has authority in
     * its own context, which is how it revokes the thief back. A device whose passkey's reveal counts
     * can have it in the same way. [isValid] is `false` for both, and the persona writer still refuses
     * to sign with the second.
     *
     * @sample us.tractat.kuilt.identity.sampleSignAsDevice
     */
    public fun hasAuthorityAsDevice(key: DidKey): Boolean = hasAuthority(key)

    /**
     * The context [key], as one of the persona's devices, signs its next statement from: the persona's
     * honest write (spec § *How an honest device writes*). It starts from what made [key] a key and
     * everything [key] signed, and adds each other statement only while [key] still has authority with
     * it. A device a thief revoked still revokes the thief from here.
     *
     * It is never empty: it always names at least the inception, so its size says nothing about
     * whether [key] may sign. A stranger, an ordinary device or a retired persona's device gets the
     * inception and whatever it signed; ask [hasAuthorityAsDevice] before signing from it.
     *
     * [key] is never read as a recovery method, as [hasAuthorityAsDevice] says.
     *
     * @sample us.tractat.kuilt.identity.sampleSignAsDevice
     */
    public fun authorityContextAsDevice(key: DidKey): List<ContextEntry> = authorityContext(key)

    /**
     * Whether [method] is one of the recovery methods this persona commits to, in a persona not
     * retired in its [authorityContextAsRecovery]. An endorsement, revocation or retirement [method]
     * signs from that context stands exactly when this is true.
     *
     * [method] says which kind of method it is, and a passkey's rpId, because the commitment covers
     * both. So a passkey that has signed nothing yet is answered for too, and the right key under
     * another rpId is `false`. Pass one from [PersonaStore.recoveryMethods], or build one. The device
     * a passkey's key may also be is not asked about: that is [hasAuthorityAsDevice].
     */
    public fun hasAuthorityAsRecovery(method: RecordedRecovery): Boolean = hasAuthority(method.method)

    /**
     * The context [method], a recovery method, signs its next statement from: everything this graph
     * judges, up to a retirement. For a passkey it leaves out every statement that saw a standing
     * endorsement of the key behind it (option B on #4066), since the passkey's statement would not
     * stand over one. It is the context [endorseAsRecovery], [revokeAsRecovery] and
     * [retireAsRecovery] write.
     *
     * It is never empty, for a method the persona does not commit to included, so ask
     * [hasAuthorityAsRecovery] before signing from it.
     */
    public fun authorityContextAsRecovery(method: RecordedRecovery): List<ContextEntry> = authorityContext(method.method)

    /**
     * Whether a statement that counts here reveals [key] as the device key behind one of the
     * persona's passkeys (#4066): from then on [key] is a recovery method's and never a device, so
     * the device writer refuses to sign with it.
     */
    internal fun revealedAsRecovery(key: DidKey): Boolean = translation.reveals(key, validity.counted)

    private fun entriesOf(entries: List<Entry<GraphKey, StatementHash>>): List<ContextEntry> =
        entries.map { entry -> entryOf(readyByHash.getValue(entry.hash)) }.sortedWith(ContextEntry.ORDER)

    /**
     * Whether [key] has authority in its [authorityContext] (spec § *Persona graph*): a recovery
     * method the persona commits to, or a device that context's verdict holds valid and trusted, in
     * a persona not retired there. An endorsement or revocation [key] signs from that context stands
     * exactly when this is true; a retirement needs a recovery method when the persona commits one.
     *
     * It is not [isValid]: a device a thief revoked still has authority in its own context, which is
     * how it revokes the thief back, and the newest statements need not be in that context.
     */
    public fun hasAuthority(key: DidKey): Boolean =
        PersonaEngine(translation.rules, mutant = null).writesWithAuthority(translation.keyFor(key), ownPath = null)

    /** The persona's inception, for the writer: its first key, salt and commitments. */
    internal val inceptionStatement: Inception get() = inception

    /**
     * Whether a layout naming [key] (an endorsed or revoked key, a kept one) names one of the
     * persona's recovery methods, which rule 2 forbids endorsing or revoking. Reads only the P-256
     * commitment the layout's point gives, as the rules do.
     */
    internal fun namesARecoveryMethod(key: DidKey): Boolean = Commitment.of(key, inception.salt) in inception.recoveryCommitments

    /**
     * Whether the persona commits [key] as a passkey under one of [rpIds]: what the writer's guard
     * reads, with the rpIds this device recorded, since a passkey's commitment covers its rpId and the
     * key alone does not open it (#4105).
     */
    internal fun committedAsPasskey(key: DidKey, rpIds: Set<String>): Boolean =
        rpIds.any { rpId -> Commitment.of(CommittedKey(key, SignatureKind.WebAuthn, rpId), inception.salt) in inception.recoveryCommitments }

    /**
     * Whether this device can know that [key] is the key behind one of the persona's passkeys: the
     * persona commits it as a passkey under one of [recordedRpIds], the rpIds this device recorded
     * ([PersonaStore.recordRecovery]), or under an rpId a passkey signature in this graph carries,
     * judged or held, standing or refused (#4105's guard).
     *
     * It is keyed on knowledge, not standing. A statement by [key]'s own passkey proves [key] is a
     * passkey's whether or not its reveal counts: a reveal refused because an endorsement of [key]
     * stood (#4066's first rule) still carries the rpId that opens the commitment over [key]. And a
     * second passkey under an rpId the first already showed is found before it signs. Reading an
     * rpId from any signature is sound because the answer is a commitment match: a wrong rpId opens
     * nothing, so it can make the writer refuse only a key the persona really commits as a passkey.
     */
    internal fun knownAsPasskey(key: DidKey, recordedRpIds: Set<String>): Boolean = committedAsPasskey(key, recordedRpIds + signedPasskeyRpIds)

    /** The rpId of every passkey signature on a statement here, judged or held, whatever its standing. */
    private val signedPasskeyRpIds: Set<String> by lazy {
        (statements + heldInArrival).flatMap { it.signatures }.map { it.committedKey() }
            .filter { it.kind == SignatureKind.WebAuthn }.mapTo(HashSet()) { it.rpId }
    }

    /**
     * The keys a statement signed from [context] may keep (rule 2): the first key and every key an
     * endorsement in [context]'s closure names.
     */
    internal fun keepable(context: List<ContextEntry>): Set<DidKey> =
        closure(context).mapNotNull { (readyByHash.getValue(it) as? Endorsement)?.key }.toSet() + inception.firstKey

    /** The endorsements [context]'s closure holds whose proposer is the first key, by endorsed key's point. */
    internal fun firstKeyEndorsees(context: List<ContextEntry>): List<DidKey> =
        closure(context).mapNotNull { readyByHash.getValue(it) as? Endorsement }
            .filter { it.proposer == inception.firstKey }
            .map { it.key }
            .distinct()
            .sortedWith { a, b -> compareUnsigned(a.compressedPoint(), b.compressedPoint()) }

    /**
     * Whether [by] is still valid and trusted in the set its revocation, [layoutHash] with [causal]
     * revoking [key] and keeping [keep], would be judged in: everything [causal]'s context names, with
     * the revocation added. The writer's check that a revocation never cuts its own chain (#4010
     * ruling D); the revocation is judged by the shipped rules, unsigned, under the hash it will have.
     */
    internal fun trustedAfterRevoking(by: DidKey, layoutHash: StatementHash, causal: CausalFields.Device, key: DidKey, keep: Collection<DidKey>): Boolean {
        val within = closure(causal.context)
        val rules = translation.rules.filter { it.hash in within } + translation.deviceRevoke(layoutHash, causal, key, keep)
        return PersonaEngine(rules, mutant = null).validity().keys[GraphKey.Device(by)] == Rank.Trusted
    }

    /** The hashes [context] names, with everything below them: their contexts and `prev` chains. */
    private fun closure(context: List<ContextEntry>): Set<StatementHash> {
        val seen = LinkedHashSet<StatementHash>()
        val stack = ArrayDeque(context.map { it.hash })
        while (stack.isNotEmpty()) {
            val hash = stack.removeLast()
            if (!seen.add(hash)) continue
            val causal = readyByHash.getValue(hash).causal
            causal.context.forEach { stack.addLast(it.hash) }
            (causal as? CausalFields.Device)?.prev?.let { stack.addLast(it) }
        }
        return seen
    }

    /** The context entry naming [s], as its signer wrote it: its dot, or its recovery signer with seq 0. */
    private fun entryOf(s: PersonaScopedStatement): ContextEntry = when (val causal = s.causal) {
        is CausalFields.Device -> ContextEntry(causal.dot.replica, causal.dot.seq, s.hash)
        is CausalFields.Recovery -> ContextEntry(causal.signer.replica, 0, s.hash)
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
 *
 * @sample us.tractat.kuilt.identity.samplePersonaGraph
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
 * A key as the persona's rules see it. A [Device] is a device key: it signs in the device form, with
 * a dot. A [Recovery] is a recovery method the inception commits, known by its commitment whether or
 * not any statement has revealed the key behind it, so it counts as a recovery method from the start
 * (a device cannot retire a persona that commits one). An [Uncommitted] key signed in the recovery
 * form under a key the inception never committed: it has no authority, and is a key only so that
 * a context can name what it signed.
 */
internal sealed class GraphKey : Comparable<GraphKey> {
    data class Device(val didKey: DidKey) : GraphKey()

    data class Recovery(val commitment: Commitment) : GraphKey()

    data class Uncommitted(val key: CommittedKey) : GraphKey()

    private val order: Int get() = when (this) {
        is Device -> 0
        is Recovery -> 1
        is Uncommitted -> 2
    }

    override fun compareTo(other: GraphKey): Int = when {
        this is Device && other is Device -> didKey.value.compareTo(other.didKey.value)
        this is Recovery && other is Recovery -> commitment.compareTo(other.commitment)
        this is Uncommitted && other is Uncommitted ->
            compareValuesBy(key, other.key, { it.key.value }, { it.kind.ordinal }, { it.rpId })
        else -> order.compareTo(other.order)
    }
}

/**
 * The recovery commitment [key] opens: one this inception commits, under any key but its first.
 * A reveal of the first key opens nothing (#4025), so the first key is never also a recovery method
 * (spec § *Statements*). Any other key's reveal opens its commitment here, and the rules then keep
 * the two roles apart (#4066): a reveal over a standing endorsement of its key does not stand, and a
 * standing one kills every endorsement of its key. The inception refuses a P-256 commitment to its first key
 * itself; a passkey commitment hides its key behind an rpId and the salt, so it can only be refused
 * here, when a signature opens it.
 */
internal fun Inception.recoveryCommitmentOpenedBy(key: CommittedKey): Commitment? =
    if (key.key == firstKey) null else Commitment.of(key, salt).takeIf { it in recoveryCommitments }

/**
 * [ready], the judged statements, as the rules read them. Every key is translated from the
 * statement it appears in and the inception alone, never from the rest of the graph, so no
 * statement's reading changes when another arrives (rule 1):
 *
 * - **A proposer.** A device-form statement is signed by the [GraphKey.Device] its dot names. A
 *   recovery-form statement's proposer is read from its stored signature, the proposer's entry that
 *   verified and nothing else (spec § *Statements*): the recovery method that entry reveals when its
 *   commitment is the inception's and its key is not the first key, and an [GraphKey.Uncommitted]
 *   key otherwise. A passkey's entry also reveals the device key behind it, its own key
 *   ([RuleCausal.Recovery.reveals]); a P-256 entry reveals none.
 * - **A key a layout names** (an endorsed or revoked key, a key a revocation keeps) is the
 *   recovery method it is when the inception commits it as a P-256 key, so that nothing endorses or
 *   revokes a recovery method (rule 2), blinded or not; otherwise a device. This checks the point
 *   the layout already prints against a commitment, and reveals nothing the layout did not.
 * - **A context entry** names a statement, and takes that statement's proposer.
 */
internal class GraphTranslation(
    private val inception: Inception,
    private val ready: List<PersonaScopedStatement>,
) {
    private val byHash = ready.associateBy { it.hash }

    val judged: Set<StatementHash> = byHash.keys

    val rules: List<RuleStatement<GraphKey, StatementHash>> = ready.map(::rule)

    /**
     * The rules' key for a writer named by [key]: a recovery method the inception commits as a
     * P-256 key, else one a statement of [key]'s has revealed as a passkey, else a device. The first
     * key is always a device: no reveal of it opens a commitment.
     */
    fun keyFor(key: DidKey): GraphKey =
        committedAs(CommittedKey(key, SignatureKind.P256, rpId = "")) ?: revealedCommitment(key) ?: GraphKey.Device(key)

    /** The passkey commitment a statement [key] signed has opened, or null. */
    private fun revealedCommitment(key: DidKey): GraphKey.Recovery? = ready.asSequence()
        .filter { it.causal is CausalFields.Recovery && it.proposer == key }
        .mapNotNull { committedAs(it.signatures.single().committedKey()) }
        .minOrNull()

    private fun committedAs(key: CommittedKey): GraphKey.Recovery? = inception.recoveryCommitmentOpenedBy(key)?.let(GraphKey::Recovery)

    private fun named(key: DidKey): GraphKey = committedAs(CommittedKey(key, SignatureKind.P256, rpId = "")) ?: GraphKey.Device(key)

    private fun proposerOf(s: PersonaScopedStatement): GraphKey = when (s.causal) {
        is CausalFields.Device -> GraphKey.Device(s.proposer)
        is CausalFields.Recovery -> s.signatures.single().committedKey().let { committedAs(it) ?: GraphKey.Uncommitted(it) }
    }

    private fun entry(e: ContextEntry): Entry<GraphKey, StatementHash> {
        // A recovery-signed statement is named by its signer's point and seq 0; the rules know its
        // signer by what its own stored signature reveals.
        val named = byHash[e.hash]
        val recoveryNamed = e.seq == 0L && named != null && named.causal is CausalFields.Recovery && named.proposer.replica == e.replica
        val replica = if (recoveryNamed) proposerOf(requireNotNull(named)) else GraphKey.Device(DidKey.ofSyntax(e.replica.value))
        return Entry(replica, e.seq, e.hash)
    }

    private fun causal(s: PersonaScopedStatement): RuleCausal<GraphKey, StatementHash> = when (val c = s.causal) {
        is CausalFields.Device -> deviceCausal(c)
        is CausalFields.Recovery -> RuleCausal.Recovery(c.context.map(::entry), revealedBy(s))
    }

    private fun deviceCausal(c: CausalFields.Device): RuleCausal<GraphKey, StatementHash> = RuleCausal.Device(c.dot.seq, c.prev, c.context.map(::entry))

    /**
     * The device key a recovery-form statement reveals (#4066): the key its stored passkey assertion
     * names. A P-256 signature reveals none, since its key is the recovery method itself. The rules
     * read it only from a statement whose proposer is a recovery method the inception commits.
     */
    private fun revealedBy(s: PersonaScopedStatement): GraphKey? =
        s.signatures.single().committedKey().takeIf { it.kind == SignatureKind.WebAuthn }?.let { GraphKey.Device(it.key) }

    /**
     * The recovery method [signer] writes as, and the device key behind it (null for a P-256
     * method): a P-256 method the inception commits; else a passkey, as the commitment a statement
     * of its has revealed, or, before its first reveal, as no key at all (null), since the
     * commitment it opens is known only once it signs. Either way it writes as a recovery
     * method, never as the device [signer] may also be.
     */
    fun recoveryWriter(signer: DidKey): Pair<GraphKey?, GraphKey?> {
        committedAs(CommittedKey(signer, SignatureKind.P256, rpId = ""))?.let { return it to null }
        return revealedCommitment(signer) to GraphKey.Device(signer)
    }

    /** Whether a standing statement among [counted] reveals [key] as the device key behind a passkey (#4066). */
    fun reveals(key: DidKey, counted: Set<StatementHash>): Boolean = rules.any { s ->
        val causal = s.causal
        s.hash in counted && s.proposer is GraphKey.Recovery && causal is RuleCausal.Recovery && causal.reveals == GraphKey.Device(key)
    }

    /**
     * A device-signed revocation not yet signed, as the rules read it: what [Revocation] would give
     * once signed under [hash], its layout's. Its context must name only [ready] statements.
     */
    fun deviceRevoke(hash: StatementHash, causal: CausalFields.Device, key: DidKey, keep: Collection<DidKey>): RuleStatement<GraphKey, StatementHash> =
        RuleStatement.Revoke(hash, deviceCausal(causal), GraphKey.Device(PersonaStatementCodec.proposerOf(causal)), emptySet(), named(key), keep.map(::named).toSet())

    private fun rule(s: PersonaScopedStatement): RuleStatement<GraphKey, StatementHash> = when (s) {
        is Inception -> RuleStatement.Inception(
            hash = s.hash,
            first = GraphKey.Device(s.firstKey),
            committed = s.recoveryCommitments.map { Committed<GraphKey>(GraphKey.Recovery(it), Committed.Role.Recovery) }.toSet(),
            graceWindowMillis = null,
        )
        is Endorsement -> RuleStatement.Endorse(s.hash, causal(s), proposerOf(s), emptySet(), named(s.key), s.rank.toRank())
        is Revocation -> RuleStatement.Revoke(s.hash, causal(s), proposerOf(s), emptySet(), named(s.key), s.keep.map(::named).toSet())
        is Retirement -> RuleStatement.Retire(s.hash, causal(s), proposerOf(s), emptySet())
        is Amendment, is Abandoned -> throw IllegalStateException("a v1 graph never judges ${s::class.simpleName}")
    }
}
