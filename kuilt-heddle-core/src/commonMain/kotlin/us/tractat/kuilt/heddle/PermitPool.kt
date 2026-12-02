package us.tractat.kuilt.heddle

import kotlinx.serialization.Serializable
import us.tractat.kuilt.crdt.CanonicalMapSerializer
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.Int128

/**
 * The permits of one ceiling across peers: "never more than N of these at once", with no one in
 * charge and the network free to split (design §11.2, #3813).
 *
 * N passes, *permits*, are handed out to the peers in advance. A peer may start work beneath the
 * capped node only while it holds a free one, and a peer with a spare permit can hand it to one that
 * is waiting. A permit is moved, never copied, so however the network splits, no more than N run.
 *
 * Three rows per peer `r`, each a [GCounter], so [piece] is a product of joins:
 *
 *  - `granted(r)`: the permits the ceiling gave `r`. Written from the control log on a governed
 *    node and from bootstrap on a static one, so every peer computes the same value: an
 *    **absolute** total, joined by max. A raise is a larger total ([granted] again, then [piece]),
 *    never an increment, because a peer that has merged another's raise must not add it twice.
 *  - `lent(r→q)`: the permits `r` has ever handed to `q`. Only `r` writes its own row ([lend]).
 *  - `burned(r)`: the permits `r` has destroyed, to pay down a lowered ceiling. Only `r` writes it
 *    ([burn]).
 *
 * These are `BoundedCounter`'s rows, with `spent` renamed `burned`; the difference is that a permit
 * comes back when its work ends where quota is spent, so use is never written here. What a peer has
 * in use is its own count of open reservations beneath the capped node, derived from its
 * reservation table, and each mutator takes it as `inUse`.
 *
 * Derived:
 *
 *  - `allowance(r) = granted(r) + Σ lent(q→r) − Σ lent(r→q) − burned(r)`
 *  - `inForce = Σ granted − Σ burned`, which equals `Σ allowance`, since every lend is counted
 *    once out and once in.
 *
 * **Why the count holds across a partition.** Only `r` lowers `allowance(r)`, by its own [lend] and
 * [burn], and each refuses to give away a permit `r` has in use. Every row another peer writes can
 * only raise `allowance(r)` when it merges. So `r`'s own view of its allowance never exceeds the
 * allowance the join of every view gives it, and if `r` starts work only while `inUse < allowance`
 * ([hasFree]), the work in flight across every peer stays at or below [inForce] of that join.
 *
 * **What the type cannot see.** It holds for one incarnation of each peer. A peer that restarts under
 * the same [ReplicaId] sees its old `lent` and `burned` rows only once a peer sends them back; until
 * then it believes it holds the permits it had lent, and can run up to that many too many. That is
 * the ledger's cross-incarnation gap (#1782), accepted for permits by #3813's ruling, and it closes
 * at the first merge of the old rows. A lend or burn the restarted peer writes in that window can
 * also be absorbed by the larger old value in the max join; a lend is advice, and a burn shows up as
 * debt still owed, so both are written again.
 *
 * One pool is one ceiling on one capped node. Which pool a group's ceiling is, and when a governed
 * cluster opens a new one, is the node's business, not this type's.
 */
@HeddleInternalApi
@Serializable
public class PermitPool private constructor(
    private val granted: GCounter,
    @Serializable(with = CanonicalMapSerializer::class)
    private val lent: Map<ReplicaId, GCounter>,
    private val burned: GCounter,
) : Quilted<PermitPool> {

    // In `init`, so a decoded pool is held to it too: a peer lending to itself moves nothing, and no
    // mutator writes one, so a row that does is not a pool any peer made.
    init {
        for ((lender, row) in lent) {
            require(row.count(lender) == 0L) { "PermitPool: $lender cannot lend to itself" }
        }
    }

    /**
     * The permits [replica] holds, free or in use.
     *
     * @throws ArithmeticException if the allowance does not fit in a `Long`.
     */
    public fun allowance(replica: ReplicaId): Long {
        val exact = exactAllowance(replica)
        return exact.toLongOrNull()
            ?: throw ArithmeticException("PermitPool allowance for $replica, $exact, does not fit in a Long")
    }

    /**
     * Whether [replica], with [inUse] reservations open beneath the capped node, has a permit free to
     * start one more. Compared exactly, so it answers even where [allowance] would throw.
     *
     * @throws IllegalArgumentException if [inUse] is negative.
     */
    public fun hasFree(replica: ReplicaId, inUse: Long): Boolean = freeCovers(replica, inUse, amount = 1L)

    /**
     * The ceiling in force: every permit granted and not burned, held by whichever peer.
     *
     * @throws ArithmeticException if it does not fit in a `Long`.
     */
    public val inForce: Long
        get() {
            val exact = sumOf(granted) - sumOf(burned)
            return exact.toLongOrNull()
                ?: throw ArithmeticException("PermitPool ceiling in force, $exact, does not fit in a Long")
        }

    /**
     * The `granted` rows this pool carries, each peer's absolute total, with no entry for a peer
     * granted nothing. A static node compares a pool another peer sends against its own bootstrap
     * with it, since the max join would otherwise take the larger of two splits without a word.
     */
    public fun grantedTotals(): Map<ReplicaId, Long> =
        granted.replicas().associateWith(granted::count).filterValues { it > 0L }

    /**
     * Hand [amount] of [from]'s free permits to [to], writing only [from]'s own row. [inUse] is
     * [from]'s count of open reservations beneath the capped node: a permit in use is not free.
     *
     * Returns the patch to [piece] in, or `null` when [from] has fewer than [amount] free. The
     * receiver is unchanged either way.
     *
     * @throws IllegalArgumentException if [amount] is not positive, [inUse] is negative, or [from]
     *   is [to].
     * @throws ArithmeticException if [from]'s row for [to] would pass [Long.MAX_VALUE].
     */
    public fun lend(from: ReplicaId, to: ReplicaId, amount: Long, inUse: Long): Patch<PermitPool>? {
        require(amount >= 1L) { "PermitPool lend must be positive, was $amount" }
        require(from != to) { "PermitPool: $from cannot lend to itself" }
        if (!freeCovers(from, inUse, amount)) return null
        val row = lent[from] ?: GCounter.ZERO
        return Patch(PermitPool(GCounter.ZERO, mapOf(from to row.inc(to, amount).delta), GCounter.ZERO))
    }

    /**
     * Destroy [amount] of [replica]'s free permits, writing only its own slot: how a peer pays a debt
     * a lowered ceiling left it. [inUse] is as for [lend]; running work is never preempted.
     *
     * Returns the patch to [piece] in, or `null` when [replica] has fewer than [amount] free.
     *
     * @throws IllegalArgumentException if [amount] is not positive or [inUse] is negative.
     * @throws ArithmeticException if [replica]'s burned slot would pass [Long.MAX_VALUE].
     */
    public fun burn(replica: ReplicaId, amount: Long, inUse: Long): Patch<PermitPool>? {
        require(amount >= 1L) { "PermitPool burn must be positive, was $amount" }
        if (!freeCovers(replica, inUse, amount)) return null
        return Patch(PermitPool(GCounter.ZERO, emptyMap(), burned.inc(replica, amount).delta))
    }

    /** The join, row by row. */
    override fun piece(other: PermitPool): PermitPool =
        PermitPool(
            granted = granted.piece(other.granted),
            lent = lent.mergeValues(other.lent) { mine, theirs -> mine.piece(theirs) },
            burned = burned.piece(other.burned),
        )

    private fun freeCovers(replica: ReplicaId, inUse: Long, amount: Long): Boolean {
        require(inUse >= 0L) { "PermitPool: reservations in use cannot be negative, was $inUse" }
        return exactAllowance(replica) - inUse >= Int128.of(amount)
    }

    // Exact: a handful of `Long` slots cannot leave 128 bits.
    private fun exactAllowance(replica: ReplicaId): Int128 {
        val received = lent.values.fold(Int128.ZERO) { sum, row -> sum + row.count(replica) }
        val given = lent[replica]?.let(::sumOf) ?: Int128.ZERO
        return received + granted.count(replica) - given - burned.count(replica)
    }

    override fun equals(other: Any?): Boolean =
        other is PermitPool && granted == other.granted && lent == other.lent && burned == other.burned

    override fun hashCode(): Int = 31 * (31 * granted.hashCode() + lent.hashCode()) + burned.hashCode()

    override fun toString(): String = "PermitPool(granted=$granted, lent=$lent, burned=$burned)"

    public companion object {
        /** A pool with no permits. */
        public val EMPTY: PermitPool = PermitPool(GCounter.ZERO, emptyMap(), GCounter.ZERO)

        /**
         * A pool granting each peer its total in [totals]: a static node's bootstrap split, or the
         * totals a governed node's control log has reached. A total is absolute, and [piece] keeps
         * the larger, so raising a ceiling is `pool.piece(granted(raisedTotals))`, and re-applying
         * the same act changes nothing. A zero total is the same as none.
         *
         * @throws IllegalArgumentException if a total is negative.
         */
        public fun granted(totals: Map<ReplicaId, Long>): PermitPool {
            totals.forEach { (replica, total) ->
                require(total >= 0L) { "PermitPool grant for $replica must not be negative, was $total" }
            }
            val nonZero = totals.filterValues { it > 0L }.map { (replica, total) -> replica to total }
            return PermitPool(GCounter.of(*nonZero.toTypedArray()), emptyMap(), GCounter.ZERO)
        }

        private fun sumOf(counter: GCounter): Int128 =
            counter.replicas().fold(Int128.ZERO) { sum, replica -> sum + counter.count(replica) }
    }
}
