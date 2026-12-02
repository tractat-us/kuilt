package us.tractat.kuilt.heddle

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import us.tractat.kuilt.crdt.CanonicalMapSerializer
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.plusOrNull

private val logger = KotlinLogging.logger("us.tractat.kuilt.heddle.CeilingPermits")

/**
 * Every ceiling across peers a [HeddleNode] keeps: one [PermitPool] per capped group, replicated on
 * a channel of its own (design §11.2, #3813). A group with no entry has no ceiling; a group whose
 * pool grants nothing has a ceiling of 0, which pauses it.
 *
 * The join is the pools' join, group by group. The map goes through [CanonicalMapSerializer], so two
 * peers that merged in different orders encode the same bytes and their anti-entropy roots match.
 */
@Serializable
internal class CeilingPermits(
    @Serializable(with = CanonicalMapSerializer::class)
    val pools: Map<GroupId, PermitPool>,
) : Quilted<CeilingPermits> {

    override fun piece(other: CeilingPermits): CeilingPermits =
        CeilingPermits(pools.mergeValues(other.pools) { mine, theirs -> mine.piece(theirs) })

    override fun equals(other: Any?): Boolean = other is CeilingPermits && pools == other.pools

    override fun hashCode(): Int = pools.hashCode()

    override fun toString(): String = "CeilingPermits($pools)"

    companion object {
        /** The pools a static bootstrap grants: each capped group's [split], fixed for the node's life. */
        fun bootstrap(split: Map<GroupId, Map<ReplicaId, Long>>): CeilingPermits =
            CeilingPermits(split.mapValues { (_, totals) -> PermitPool.granted(totals) })
    }
}

/**
 * Check `heddleStatic`'s `permits` before anything is launched: no permit count is negative, and
 * each group's total fits in a `Long`, so the ceiling in force can always be read.
 *
 * @throws IllegalArgumentException naming the group at fault.
 */
internal fun requireValidPermits(permits: Map<GroupId, Map<ReplicaId, Long>>) {
    for ((group, split) in permits) {
        split.forEach { (replica, count) ->
            require(count >= 0L) { "heddleStatic permits at $group: $replica's count must not be negative, was $count" }
        }
        split.values.fold<Long, Long?>(0L) { sum, count -> sum?.plusOrNull(count) }
            ?: throw IllegalArgumentException("heddleStatic permits at $group total more than a Long holds: $split")
    }
}

/**
 * [CeilingPermits]' serializer on a static node: it writes the same bytes, and it refuses a pool
 * whose grants disagree with this node's own bootstrap, [expected].
 *
 * **Why refuse rather than merge.** `granted` joins by max, so a peer booted with a different split
 * would otherwise raise this peer's view of its own allowance to the larger of the two without a
 * word, and this peer would then run more than its own bootstrap gave it. On a static node no grant
 * ever changes after the bootstrap, so a grant that differs is a peer started with other `permits`,
 * a configuration error the node cannot repair. Refused at decode, the frame is dropped by the
 * replicator as a frame it cannot read, as [ReplicatedLedgerSerializer] drops a fold, and this peer
 * keeps enforcing exactly the split it was started with. Nothing makes two mismatched bootstraps
 * safe, since each peer enforces its own: refusing keeps each to its own share and says so, where
 * merging would hand each the largest share any peer gave it.
 *
 * **What it refuses.** A pool for a group this node has no ceiling on, which would otherwise impose
 * one here, including a ceiling of 0. And a pool whose `granted` rows are not exactly this node's for
 * that group. A pool with no `granted` rows at all passes, which is what a lend or burn's delta looks
 * like, so a later slice's lending crosses unchanged. The first refusal is logged at `error`, naming
 * both splits; [refused] counts them all.
 *
 * Only for a static node: a governed node's grants move with its control log, and it will need its
 * own rule.
 */
internal class StaticPermitsSerializer(
    private val expected: Map<GroupId, Map<ReplicaId, Long>>,
) : KSerializer<CeilingPermits> {
    private val permits: KSerializer<CeilingPermits> = CeilingPermits.serializer()
    private val refusals = atomic(0)

    /** How many decoded pools disagreed with this node's bootstrap and were refused: a test's witness. */
    val refused: Int get() = refusals.value

    override val descriptor: SerialDescriptor get() = permits.descriptor

    override fun serialize(encoder: Encoder, value: CeilingPermits): Unit = permits.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): CeilingPermits {
        val value = permits.deserialize(decoder)
        val disagreement = value.pools.entries.firstNotNullOfOrNull { (group, pool) -> disagreement(group, pool) }
        if (disagreement != null) {
            if (refusals.getAndIncrement() == 0) {
                logger.error {
                    "heddle: a peer was started with other ceiling permits than this one ($disagreement); its permit " +
                        "frames are refused and this peer enforces its own split. Start every static peer with the same permits."
                }
            }
            throw SerializationException("ceiling permits disagree with this node's bootstrap: $disagreement")
        }
        return value
    }

    private fun disagreement(group: GroupId, pool: PermitPool): String? {
        val mine = expected[group]?.filterValues { it > 0L }
            ?: return "a ceiling on $group, where this node has none"
        val theirs = pool.grantedTotals()
        return if (theirs.isEmpty() || theirs == mine) null else "$group split $theirs, this node's $mine"
    }
}
