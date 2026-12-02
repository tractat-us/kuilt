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
        TODO("rules 1-10")

    fun <K : Comparable<K>, H : Comparable<H>> authorityContext(
        statements: Collection<RuleStatement<K, H>>,
        key: K,
    ): List<Entry<K, H>> = TODO("the authority context")
}
