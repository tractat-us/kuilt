package us.tractat.kuilt.identity

import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId

/**
 * This key as a `:kuilt-crdt` replica: its `did:key` string. Every key that signs persona statements
 * counts its own statements, so the key is the replica and a statement's [Dot] names its signer.
 */
public val DidKey.replica: ReplicaId get() = ReplicaId(value)

/**
 * One entry of a statement's context: [replica]'s statements 1 to [seq], where the statement at
 * [seq] hashes to [hash]. With each key's statements chained by `prev`, that names one exact
 * history, so a later fork of that key never enters a context written before it.
 *
 * A recovery-signed statement has no dot, so an entry naming one carries [seq] `0`, with the
 * recovery key as its [replica]. A device key appears at most once in a context; a recovery key
 * appears once per statement of its that the signer had seen.
 *
 * [replica] must be a key's replica (`did:key:z…`), since a layout writes it as the key's point.
 */
public class ContextEntry(
    /** The key whose statements this entry names. */
    public val replica: ReplicaId,
    /** How many of its statements: its newest seen, or `0` for one recovery-signed statement. */
    public val seq: Long,
    /** The hash of the statement at [seq]. */
    public val hash: StatementHash,
) {
    /** The key's 33-byte compressed point, which is how a layout writes [replica]. */
    internal val point: ByteArray = pointOf(replica)

    init {
        require(seq >= 0) { "a context entry's seq is 0 or more, not $seq" }
    }

    override fun equals(other: Any?): Boolean =
        other is ContextEntry && replica == other.replica && seq == other.seq && hash == other.hash

    override fun hashCode(): Int = (replica.hashCode() * 31 + seq.hashCode()) * 31 + hash.hashCode()

    override fun toString(): String = "ContextEntry(${replica.value}, $seq, ${hash.bytesUnsafe().toHexString()})"

    internal companion object {
        /** The order a layout lists entries in: by point bytes, then seq, then hash. */
        val ORDER: Comparator<ContextEntry> = Comparator<ContextEntry> { a, b -> compareUnsigned(a.point, b.point) }
            .thenBy { it.seq }
            .thenBy { it.hash }
    }
}

/**
 * What a persona statement had seen when it was signed, which is how the persona's statements are
 * ordered without a clock.
 *
 * A statement signed by a device key is a [Device]: the device counts its own statements, chains
 * each to the one before, and names what it had seen. A statement signed by a recovery method is a
 * [Recovery]: a recovery method keeps no counter, so it names itself and what it had seen.
 *
 * Either way the layout names the statement's proposer: the dot's key, or the recovery signer.
 *
 * Every [context] is sorted by its entries' points, then seq, then hash, and holds no entry twice
 * and no device key twice; the constructors sort it.
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public sealed interface CausalFields {
    /** What the signer had seen: one entry per device key, and one per recovery-signed statement. */
    public val context: List<ContextEntry>

    /**
     * A device-signed statement's causal fields: its [dot], the hash of the signer's previous
     * statement ([prev]), and its [context].
     *
     * [dot]'s replica must be the statement's proposer, which the statement checks. [prev] is `null`
     * exactly at seq 1, the key's first statement.
     */
    public class Device(
        /** The signer's replica and this statement's place in its count, from 1. */
        public val dot: Dot,
        /** The hash of the signer's statement at `dot.seq - 1`, or `null` at seq 1. */
        public val prev: StatementHash?,
        context: List<ContextEntry>,
    ) : CausalFields {
        override val context: List<ContextEntry> = canonical(context)

        /** The dot's replica as the key's point, which is how a layout writes it. */
        internal val point: ByteArray = pointOf(dot.replica)

        init {
            require((dot.seq == 1L) == (prev == null)) { "prev is empty exactly at seq 1; seq is ${dot.seq}, prev is $prev" }
        }

        override fun equals(other: Any?): Boolean = other is Device && dot == other.dot && prev == other.prev && context == other.context

        override fun hashCode(): Int = (dot.hashCode() * 31 + prev.hashCode()) * 31 + context.hashCode()

        override fun toString(): String = "Device(dot=$dot, prev=$prev, context=$context)"
    }

    /**
     * A recovery-signed statement's causal fields: its [signer] and its [context], with no dot and
     * no `prev`.
     *
     * [signer] is the statement's proposer. Naming it in the layout puts it under the hash, as a
     * device statement's dot does, so every copy of one statement has the same proposer, and two
     * recovery keys signing the same body make two statements.
     */
    public class Recovery(
        /** The recovery key that signs this statement, and so its proposer. */
        public val signer: DidKey,
        context: List<ContextEntry>,
    ) : CausalFields {
        override val context: List<ContextEntry> = canonical(context)

        override fun equals(other: Any?): Boolean = other is Recovery && signer == other.signer && context == other.context

        override fun hashCode(): Int = signer.hashCode() * 31 + context.hashCode()

        override fun toString(): String = "Recovery(signer=${signer.value}, context=$context)"
    }
}

/**
 * [entries] in [ContextEntry.ORDER].
 *
 * @throws IllegalArgumentException when an entry appears twice, or a device key (seq 1 or more)
 *   appears twice.
 */
private fun canonical(entries: List<ContextEntry>): List<ContextEntry> {
    val sorted = entries.sortedWith(ContextEntry.ORDER)
    require(isCanonical(sorted)) { "a context names no entry twice, and no device key twice: $entries" }
    return sorted
}

/** Whether [entries] is strictly increasing in [ContextEntry.ORDER] with at most one device entry per key. */
internal fun isCanonical(entries: List<ContextEntry>): Boolean = entries.zipWithNext().all { (a, b) ->
    // One key's entries sit together, seq 0 first, so two device entries for one key are neighbours.
    ContextEntry.ORDER.compare(a, b) < 0 && !(a.replica == b.replica && a.seq >= 1 && b.seq >= 1)
}

/**
 * The compressed point of the key [replica] names.
 *
 * @throws IllegalArgumentException when [replica] is not a key's replica.
 */
private fun pointOf(replica: ReplicaId): ByteArray = DidKey.ofSyntax(replica.value).compressedPoint()
