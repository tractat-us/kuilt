package us.tractat.kuilt.heddle

import us.tractat.kuilt.math.Int128
import us.tractat.kuilt.math.Rounding
import us.tractat.kuilt.math.WideSum
import us.tractat.kuilt.math.mulDiv
import us.tractat.kuilt.math.plusOrNull
import us.tractat.kuilt.math.timesOrNull

/**
 * What every group is owed of the whole pool while one waiting set holds still, and how far each
 * stands from it: one read of the tree, answered group by group with [share] and [lag], and with
 * what each has [had] beside its siblings, holds [committed] and been [forgiven]. A table that shows a share on every
 * row reads one line and looks each row up, rather than asking the engine once per row.
 *
 * The two fractions each read on two bases, so a row compares like with like. Owed and had among
 * a group's competing siblings are [shareAmongSiblings] and [had]; owed and had of the whole pool
 * are [share] and [hadOfPool]. [lag], [committed] and [forgiven] are units of service at the
 * parent, not fractions.
 *
 * Get one from [LocalHeddle.shareLine] or [LocalHeddleView.shareLine]. It is a value: it keeps
 * what it read of the tree and of the wake memory when it was taken, so it answers the same
 * however the engine moves on, and any number of threads may read it at once.
 *
 * @sample us.tractat.kuilt.heddle.sampleShareLine
 */
public class ShareLine internal constructor(
    private val root: GroupId,
    /** The parent of every competing group but the root. */
    private val parentOf: Map<GroupId, GroupId>,
    /** The [Family] beneath every competing parent, by the parent. */
    private val families: Map<GroupId, Family>,
) {

    /**
     * The share of the whole pool [group] and everything beneath it are owed, as an exact fraction
     * of `1`: [group]'s weight over the summed weights of the siblings competing beside it, times
     * its parent's fraction among the siblings beside that, up to the root. Which groups compete
     * is said on [LocalHeddleView.shareLine], and so is why a ceiling makes this no capped rate.
     *
     * The root's share is `1` when anything competes and `0` when nothing does. A group that does
     * not compete, or that the tree does not hold, is owed `0`. On a competing parent, its
     * competing children's shares add up to its own exactly.
     *
     * Each answer is formed when it is asked for, so a share that does not fit throws for that
     * group alone and the rest of a table still reads. A lookup walks only the group's own
     * lineage: each level's sum was formed once, when the line was taken.
     *
     * @throws ArithmeticException when the share does not fit an exact [Rational] over `Long`, or a
     *   level's competing weights leave `Long` once brought to one denominator, which the weights of
     *   a topology [LocalHeddle.apply] accepted never do.
     */
    public fun share(group: GroupId): Rational {
        if (group == root) return if (parentOf.isEmpty()) Rational.ZERO else Rational.ONE
        var child = group
        var at = parentOf[group] ?: return Rational.ZERO
        val fractions = ArrayList<LongArray>()
        while (true) {
            fractions += fractionOf(child, at)
            if (at == root) break
            child = at
            at = checkNotNull(parentOf[at]) { "${at.value} competes but hangs from nothing" }
        }
        return productOf(fractions)
    }

    /**
     * How far [group] stands from its share at its parent, in units of service: positive when it is
     * owed that much, negative when it has had that much more than its share. A team two units of
     * service behind where its weight puts it reads `2`, and the siblings that ran ahead of it read
     * below `0` between them by as much.
     *
     * Over one parent's competing children the lags add up to `0`. A grant of `r` units to one of
     * them, `s`, moves `s` by `−r · (1 − w_s / Σw)` and each competing sibling `t` by
     * `+r · w_t / Σw`, where `Σw` is the competing siblings' summed weight.
     *
     * It is `weight × (front − position)`, read at [group]'s parent as a pick arriving there now
     * would read it: after the seat and wake step that pick takes first, wake clamp included. The
     * position is [group]'s virtual service there, and the front its competing siblings' weighted
     * mean, the one [WaitExplanation.BehindAtLevel] reports. So wherever [LocalHeddleView.explain]
     * answers [WaitExplanation.BehindAtLevel] at that parent for a leaf beneath [group], this is
     * `weight × (frontWide − leafSideVirtualServiceWide)`, for every outstanding below
     * `Long.MAX_VALUE`: a competing child asks for more than it holds however much that is, so the
     * pick counts it in its front as this line does (#3707). A child holding exactly
     * `Long.MAX_VALUE` still competes but asks for nothing, so the pick leaves it out of its front
     * and this line does not; that child is far past the lifetime limit, where no pick serves it.
     *
     * A child that has competed since its parent began reads what it is owed of the service handed
     * out beneath that parent. A child coming back to compete does not always read `0`. One the
     * engine saw stop asking keeps the lag it left with. One clamped as it wakes, or a newborn, lands
     * at the front on its own grid: `0`, or less than a sixteenth of a unit below it, one tick of
     * that grid. A clamped one with leases open lands past the front by what they reserve, so it
     * reads that much below `0` (#3238). A [LocalPolicy.sleeperCredit] `c` leaves a clamped one above zero instead, by up to
     * `c × (1 − w / Σw)`, since it counts in the front it lands behind. So "just served reads
     * negative" holds from a level start, not in general.
     *
     * `null` for the root; for a group that does not compete, which off the root is exactly a
     * group whose [share] is `0`; and for each child of a parent where no step can be taken,
     * because its weights fail the weight budget or the step would pass the position limit. Such
     * a child still competes, so its share is above `0` while its lag is `null`. The parent fails
     * only the rows beneath it, never the line.
     *
     * Each answer is formed when it is asked for, exactly, from what the line took once. How far the
     * parent has climbed costs nothing: the front and the position are subtracted in full before
     * anything narrows.
     *
     * @throws ArithmeticException when the lag itself does not fit an exact [Rational] over `Long`.
     * @sample us.tractat.kuilt.heddle.sampleShareLineLag
     */
    public fun lag(group: GroupId): Rational? {
        val parent = parentOf[group] ?: return null
        val family = checkNotNull(families[parent]) { "${parent.value} has a competing child but no family" }
        val front = family.front as? Front.Fits ?: return null
        // A placed step passed the weight budget over every active child, and the competing ones
        // are among them, so their sum fits.
        val sum = checkNotNull(family.sum as? WeightSum.Fits) { "${parent.value}'s step was placed, yet its competing weights leave Long" }
        val weight = checkNotNull(family.weights[group]) { "${group.value} is not among ${parent.value}'s competing children" }
        val position = checkNotNull(front.positions[group]) { "${group.value} competes beneath ${parent.value} but was not placed" }
        return lagOf(weight, position, front.total, sum)
    }

    /**
     * How much of the service handed out beneath [group]'s parent [group] has had, as an exact
     * fraction of `1`: its [committed] service over the committed service of every competing child
     * of that parent, itself included. A team holding 3 of the 4 units its parent's competing
     * children were handed reads `3/4`, whatever its weight.
     *
     * **It is level-local, and is not the whole-pool comparison [share] gives.** Both sides of the
     * fraction are read at [group]'s parent, so `had` compares with [shareAmongSiblings], the share
     * [group]'s weight gives it there, `w / Σw` over the competing siblings. Over one parent's
     * competing children the `had`s add up to `1`. Multiplied up the lineage they make
     * [hadOfPool], which compares with [share], and which is still no count of units over one
     * pool-wide total: service held beside a level's competing children, by a sibling that has
     * stopped asking, on an earlier edge or by an overrun charged on no edge, is in no level's total.
     *
     * **The window is the life of each sibling's current edge.** A child's committed service is
     * what was delegated down the edge it hangs from and not handed back, `baseIssued − returned`
     * in units, spent or not: an open reservation counts as had from the moment it was granted. A
     * reweight is a new edge, so it starts the count again, and a lease the reweight moved counts on
     * the new edge from then on. It is the **base** count the positions are built on, so relocation
     * credit an edge took over, which [EntitlementLedger.edge]'s effective figures include, is not
     * counted. Siblings attached at different times are therefore counted over different windows:
     * one attached late reads less than a sibling of its weight that has run since the parent began,
     * though neither need be owed anything.
     *
     * With `c` a child's committed service, `N = Σc` and `F = Σ` [forgiven] over the competing
     * siblings, `share_ℓ = w / Σw` ([shareAmongSiblings]), `had = c / N`, and its position at the parent is
     * `(c + forgiven) · G` ticks, so
     *
     *     lag = share_ℓ · (N + F) − c − forgiven
     *
     * exactly. Where nothing was forgiven at the parent that is `lag = N · (share_ℓ − had)`: a child
     * that has had less than its weight's part is owed the difference, in units of the siblings'
     * total. In general the forgiven history counts too, which is why a newborn seated at the front
     * reads a lag of about `0` while its `had` is `0`.
     *
     * `0` for every competing child when the siblings have had nothing between them, `N = 0`: none
     * of them has had any of it, and that is the one case where the `had`s do not add up to `1`.
     * `null` exactly where [lag] is: for the root, for a group that does not compete, and for each
     * child of a parent where no step can be taken. The fraction itself needs no step, but a row
     * then reads [lag], [had] and [forgiven] together or not at all, so the identity above holds on
     * every row that reads.
     *
     * @throws ArithmeticException when the fraction does not fit an exact [Rational] over `Long`,
     *   which needs the siblings' committed total past `Long`.
     * @sample us.tractat.kuilt.heddle.sampleShareLineHad
     */
    public fun had(group: GroupId): Rational? {
        val front = placedFrontOf(group) ?: return null
        return fractionOf(committedOf(front, group), front.committedTotal)
    }

    /**
     * What [group] is owed among its competing siblings, as an exact fraction of `1`: its weight
     * over the summed weights of its parent's competing children, `w / Σw`, the `share_ℓ` of the
     * identity [had] states. A team of weight 2 beside two siblings of weight 1 reads `1/2`, however
     * far down the tree its parent sits. It is on the basis [had] is on, so the two compare on one
     * row. [share] is the product of these up the lineage, so `share(group)` is
     * `shareAmongSiblings(group) · share(parent)`.
     *
     * Over one parent's competing children these add up to `1`, and with [committed] and
     * [forgiven] the identity reads from this line's reads alone:
     *
     *     lag = shareAmongSiblings · (N + F) − committed − forgiven
     *
     * `null` exactly where [lag] is: for the root, for a group that does not compete, and for each
     * child of a parent where no step can be taken. The fraction needs no step, but a
     * sibling-basis row then reads owed, [had] and [lag] together or not at all.
     *
     * It never throws. It is the level's factor of [share], read from the sum the line formed once,
     * and a step that was placed passed the weight budget over every active child, the competing
     * ones among them, so that sum fits wherever this reads.
     *
     * @sample us.tractat.kuilt.heddle.sampleShareLineBases
     */
    public fun shareAmongSiblings(group: GroupId): Rational? {
        val parent = parentOf[group] ?: return null
        if (placedFrontOf(group) == null) return null
        val (numerator, denominator) = fractionOf(group, parent)
        return Rational.of(numerator, denominator)
    }

    /**
     * How much of the whole pool's service [group] and everything beneath it have had, as an exact
     * fraction of `1`: [group]'s [had] times its parent's, and so on up to the root, the way [share]
     * is the product of each level's weight fraction. A team that had `1/2` of what its parent's
     * competing children had, beneath a parent that had `2/3` of what the root's had, reads `1/3`.
     * It is on the basis [share] is on, so the two compare on one row.
     *
     * Over a competing parent's competing children these add up to the parent's own, as their
     * [share]s do, wherever those children have had anything between them (`N > 0` at the parent).
     * Where they have had nothing, each reads `0`, as its [had] does.
     *
     * **It is not [group]'s units over one pool-wide total.** Each level's [had] counts over the
     * life of each sibling's current edge, so the levels count over different windows, and units
     * over one total could put a child ahead of its own parent. The product keeps the tree
     * consistent instead: no child reads more than its parent.
     *
     * The root reads `1` when its competing children have had anything and `0` when they have had
     * nothing, as its [share] reads `1` when anything competes. `null` for the root when nothing
     * competes or its own step cannot be taken; for a group that does not compete; and for a group
     * with a step that cannot be taken at any level of its lineage, which is wherever [had] is
     * `null` on that lineage. So a refused parent nulls this for every group beneath it, not only
     * for its children. A `0` at any level reads `0`.
     *
     * Every level's numerator is cancelled against every level's denominator before anything is
     * multiplied, as [share] does it, so this throws only when the answer itself does not fit.
     * Folding with [Rational.times] would not do: it cancels pairwise, and a partial product can
     * leave `Long` while the whole product fits.
     *
     * @throws ArithmeticException when the fraction does not fit an exact [Rational] over `Long`,
     *   or a level's [had] does not.
     * @sample us.tractat.kuilt.heddle.sampleShareLineBases
     */
    public fun hadOfPool(group: GroupId): Rational? {
        if (group == root) {
            val front = families[root]?.front as? Front.Fits ?: return null
            return if (front.committedTotal == Int128.ZERO) Rational.ZERO else Rational.ONE
        }
        if (group !in parentOf) return null
        val hads = ArrayList<Rational>()
        var at = group
        while (at != root) {
            hads += had(at) ?: return null
            at = checkNotNull(parentOf[at]) { "${at.value} competes but hangs from nothing" }
        }
        // Only now that every level read: a refused step above a level that had nothing is null.
        if (hads.any { it == Rational.ZERO }) return Rational.ZERO
        return productOf(hads.map { longArrayOf(it.numerator, it.denominator) })
    }

    /**
     * [group]'s base committed service on its current edge, in units: what was delegated down the
     * edge it hangs from and not handed back, `baseIssued − returned`, spent or not. A team granted
     * 5 units on its edge that handed 1 back reads `4`. It is the `c` of the identity [had] states,
     * taken from the same step as the positions [lag] reads, so
     *
     *     lag = share_ℓ · (N + F) − committed − forgiven
     *
     * holds on every row that reads, with `N` the sum of `committed` over [group]'s competing
     * siblings, itself included, `F` the sum of their [forgiven], and `had = committed / N`
     * wherever `N` is not `0`. A host can check the identity from this line's reads alone.
     *
     * **It is not [EntitlementLedger.edge]'s [EdgeSummary.committedService].** That figure is
     * effective: its `issued` adds the relocation credit an edge took over when a reweight re-homed
     * a lease onto it. Positions are built on the base issuance, so relocation credit is not
     * service this child is charged for here, and after a reweight the two figures differ by it.
     *
     * The window is the life of [group]'s current edge, as for [had]: a reweight is a new edge, so
     * it starts the count again.
     *
     * `null` exactly where [lag] is.
     *
     * @sample us.tractat.kuilt.heddle.sampleShareLineHad
     */
    public fun committed(group: GroupId): Rational? {
        val front = placedFrontOf(group) ?: return null
        return Rational.of(committedOf(front, group))
    }

    /**
     * The service the scheduler has forgiven [group] at its parent, in units: history it is not
     * charged for, by which its position stands past its committed service. A newborn is seated at
     * its parent's front, past whatever it had, and its edge's [Gauge] keeps that jump. A child
     * coming back to compete is moved forward too: clamped as it wakes, less any
     * [LocalPolicy.sleeperCredit], or carried by its parent's clock as it returns. A clamped one
     * with leases open lands past the front by what they reserve, as [lag] says: what is forgiven
     * brings it to the front, and the reservation past it is service it holds, which [committed]
     * counts and this does not. That move
     * is the wake offset, which the engine's wake memory holds and the ledger never does. Never
     * negative.
     *
     * Read as [lag] is, after the seat and wake step a pick arriving at the parent would take, so a
     * child the step would clamp reads its clamp already. It is level-local and over the same window
     * as [had], the life of [group]'s current edge, and the identity [had] states ties the three:
     * `lag = share_ℓ · (N + F) − c − forgiven`, with `F` the competing siblings' forgiven summed.
     *
     * `null` exactly where [lag] is.
     *
     * @throws ArithmeticException when it does not fit an exact [Rational] over `Long`, which needs a
     *   position far past `Long.MAX_VALUE` ticks.
     * @sample us.tractat.kuilt.heddle.sampleShareLineHad
     */
    public fun forgiven(group: GroupId): Rational? {
        val front = placedFrontOf(group) ?: return null
        return unitsOf(checkNotNull(front.forgiven[group]) { "${group.value} competes but was not placed" })
    }

    /** Where the step at [group]'s parent left its competing children, or `null` where [lag] is `null`. */
    private fun placedFrontOf(group: GroupId): Front.Fits? {
        val parent = parentOf[group] ?: return null
        val family = checkNotNull(families[parent]) { "${parent.value} has a competing child but no family" }
        return family.front as? Front.Fits
    }

    /** [group]'s base committed service on its current edge, as the step at its parent read it. */
    private fun committedOf(front: Front.Fits, group: GroupId): Long =
        checkNotNull(front.committed[group]) { "${group.value} competes but was not placed" }

    /**
     * [child]'s weight over the summed weights of its competing siblings beneath [parent], as
     * `[numerator, denominator]`: `(n · L / d) / S`, over the sum the [Family] formed once. The
     * numerator is at most `S`, so it fits whenever the sum does.
     */
    private fun fractionOf(child: GroupId, parent: GroupId): LongArray {
        val family = checkNotNull(families[parent]) { "${parent.value} has a competing child but no family" }
        val weight = checkNotNull(family.weights[child]) { "${child.value} is not among ${parent.value}'s competing children" }
        return when (val sum = family.sum) {
            is WeightSum.Fits -> longArrayOf(checkedMul(weight.numerator, sum.lcm / weight.denominator), sum.total)
            WeightSum.Overflows -> throw ArithmeticException("the competing weights beneath ${parent.value} leave Long over one denominator")
        }
    }

    /**
     * One competing parent's competing children, each with the weight of the edge it hangs from,
     * and what a lookup reads about them all, formed once when the line is taken: their [sum], and
     * where the parent's step left each of them, with the [front] they make. Anything else a level
     * answers from its whole set of competing children belongs here too, so a table over many
     * siblings stays linear.
     */
    internal class Family(
        val weights: Map<GroupId, Weight>,
        val sum: WeightSum,
        val front: Front,
    ) {
        internal companion object {
            /** The family of [children], each by the edge it hangs from, placed as [placement] says. */
            fun of(children: Map<GroupId, AttachmentRecord>, placement: FairShareAllocator.Placement): Family {
                val weights = children.mapValues { (_, record) -> record.weight }
                val front = when (placement) {
                    is FairShareAllocator.Placement.Placed -> Front.of(
                        placedBy(children, placement.positions),
                        placedBy(children, placement.forgiven),
                        placedBy(children, placement.committed),
                    )
                    FairShareAllocator.Placement.Refused -> Front.Overflows
                }
                return Family(weights, WeightSum.of(weights.values), front)
            }

            /** What the step read of each of [children], by the child rather than by its edge. */
            private fun <V> placedBy(children: Map<GroupId, AttachmentRecord>, read: Map<AttachmentId, V>): Map<GroupId, V> =
                children.mapValues { (child, record) ->
                    checkNotNull(read[record.id]) { "${child.value} competes, but its parent's step did not place it" }
                }
        }
    }

    /**
     * A level's competing weights summed over one denominator, or the word that they do not fit.
     * An [Overflows] fails only the shares beneath its parent, never the line.
     */
    internal sealed interface WeightSum {

        /** The weights' least common denominator [lcm], and their sum over it, [total] `= Σ n · lcm / d`. */
        class Fits(val lcm: Long, val total: Long) : WeightSum

        /** The least common denominator or the sum leaves `Long`. */
        data object Overflows : WeightSum

        companion object {
            /** The sum of [weights] over their least common denominator, as [VirtualTime.mean] forms it. */
            fun of(weights: Collection<Weight>): WeightSum {
                var lcm = 1L
                for (w in weights) lcm = (lcm / gcdOf(lcm, w.denominator)).timesOrNull(w.denominator) ?: return Overflows
                var total = 0L
                for (w in weights) total = total.plusOrNull(w.numerator.timesOrNull(lcm / w.denominator) ?: return Overflows) ?: return Overflows
                return Fits(lcm, total)
            }
        }
    }

    /**
     * Where a level's step left its competing children, or the word that it could not be taken. An
     * [Overflows] fails only the lags beneath its parent, never the line, as a [WeightSum]'s fails
     * only the shares.
     */
    internal sealed interface Front {

        /**
         * Each competing child's effective position after the step, ticks on its own grid, the part
         * of each the scheduler [forgiven], and its base [committed] service in units, with two
         * sums: the positions' [total], the front's numerator, `front = total / (G · Σw)`, and the
         * [committedTotal], `N`. The three per-child reads come from the one step, so a position
         * is `committed · G + forgiven` on every child.
         */
        class Fits(
            val positions: Map<GroupId, Int128>,
            val forgiven: Map<GroupId, Int128>,
            val committed: Map<GroupId, Long>,
            val total: Int128,
            val committedTotal: Int128,
        ) : Front

        /** The step was refused, at the weight budget or the position limit, or the positions' sum leaves 128 bits. */
        data object Overflows : Front

        companion object {
            /**
             * The front over [positions], each with what was [forgiven] it and its base [committed]
             * service, or [Overflows] when the positions' sum leaves 128 bits.
             */
            fun of(positions: Map<GroupId, Int128>, forgiven: Map<GroupId, Int128>, committed: Map<GroupId, Long>): Front {
                val total = WideSum()
                try {
                    for (p in positions.values) total.add(p)
                } catch (_: ArithmeticException) {
                    return Overflows
                }
                val committedTotal = WideSum()
                for (c in committed.values) committedTotal.add(c)
                return Fits(positions, forgiven, committed, total.toInt128(), committedTotal.toInt128())
            }
        }
    }

    internal companion object {

        /**
         * `w × (front − p / (G · w))`, in units of service and exactly: with `a = n · L / d` and the
         * front `T · L / (G · S)`, it is `(a · T − S · p) / (G · S)`.
         *
         * `a · T` and `S · p` can each pass 128 bits, so neither is formed. `a · T = q · S + r` is
         * split by one 192-bit [mulDiv] for `q` and modular arithmetic for `r` in `[0, S)`, and the
         * numerator is `(q − p) · S + r`. When the lag fits a [Rational] over `Long`, that numerator
         * is its reduced numerator times a divisor of `G · S`, each under `2⁶³`, so it fits in 128
         * bits; when the numerator does not, neither does the lag. So this throws exactly when the
         * answer does not fit, never on how far the positions have run: `q` is no further from zero
         * than `T`, and a placed step keeps `T` and `p` within the position limit, `2¹²⁵`.
         */
        internal fun lagOf(weight: Weight, position: Int128, total: Int128, sum: WeightSum.Fits): Rational {
            val s = sum.total
            val a = checkedMul(weight.numerator, sum.lcm / weight.denominator)
            val q = checkNotNull(mulDiv(total, a, s, Rounding.FLOOR)) { "a · T / S is no further from zero than T: $a · $total / $s" }
            val r = productMod(total, a, s)
            val scaled = mulDiv(q - position, s, 1L, Rounding.FLOOR) ?: throw ArithmeticException("a lag's numerator leaves 128 bits")
            val numerator = scaled + Int128.of(r)
            val denominator = checkedMul(TICKS_PER_UNIT, s)
            val remainder = numerator % denominator
            val g = gcdOf(if (remainder < 0L) -remainder else remainder, denominator)
            val reduced = numerator.divideOrNull(g, Rounding.FLOOR) ?: throw ArithmeticException("a lag's numerator leaves Long: $numerator / $g")
            return Rational.of(reduced, denominator / g)
        }

        /**
         * [part] over [whole], in lowest terms, and `0` when [whole] is: `c / N` for [had]. The gcd
         * is taken against `whole mod part`, so [whole] is never narrowed before it is divided, and
         * this throws exactly when the reduced denominator leaves `Long`.
         */
        internal fun fractionOf(part: Long, whole: Int128): Rational {
            if (whole == Int128.ZERO || part == 0L) return Rational.ZERO
            val magnitude = if (part < 0L) -part else part
            val rest = whole % magnitude
            val g = gcdOf(magnitude, if (rest < 0L) -rest else rest)
            val denominator = whole.divideOrNull(g, Rounding.FLOOR) ?: throw ArithmeticException("a had's denominator leaves Long: $whole / $g")
            return Rational.of(part / g, denominator)
        }

        /**
         * [ticks] of service as units, `ticks / G`, in lowest terms: [forgiven]'s read. It throws
         * exactly when the reduced numerator leaves `Long`.
         */
        internal fun unitsOf(ticks: Int128): Rational {
            val rest = ticks % TICKS_PER_UNIT
            val g = gcdOf(TICKS_PER_UNIT, if (rest < 0L) -rest else rest)
            val numerator = ticks.divideOrNull(g, Rounding.FLOOR) ?: throw ArithmeticException("a forgiven's numerator leaves Long: $ticks / $g")
            return Rational.of(numerator, TICKS_PER_UNIT / g)
        }

        /**
         * The product of [fractions], each `[numerator, denominator]` and positive, in lowest terms.
         * Every numerator is cancelled against every denominator first, which leaves the two
         * products coprime, so they are the answer itself and overflow only when it does not fit.
         * Multiplying level by level would throw on an ancestor's share that does not fit while
         * this one does. [share] and [hadOfPool] both multiply through here.
         */
        internal fun productOf(fractions: List<LongArray>): Rational {
            val numerators = LongArray(fractions.size) { fractions[it][0] }
            val denominators = LongArray(fractions.size) { fractions[it][1] }
            for (i in numerators.indices) {
                for (j in denominators.indices) {
                    val g = gcdOf(numerators[i], denominators[j])
                    numerators[i] /= g
                    denominators[j] /= g
                }
            }
            val numerator = numerators.fold(1L) { acc, n -> acc.timesOrNull(n) ?: throw ArithmeticException("a pool fraction's numerator leaves Long") }
            val denominator = denominators.fold(1L) { acc, d -> acc.timesOrNull(d) ?: throw ArithmeticException("a pool fraction's denominator leaves Long") }
            return Rational.of(numerator, denominator)
        }

        /**
         * The line over [competing], a set [reachable] lifted: every group in it but [root] hangs
         * from its parent by the one ACTIVE edge its lineage ends in, which is what the lift checked.
         * Each parent's [Family] is summed and placed here, once. Each child's base committed
         * service comes out of that placement beside its position, so the two are one read of the
         * ledger by construction.
         *
         * Each competing parent is placed by the step a pick arriving there would take
         * ([FairShareAllocator.place]) against [waiting], the view a pick's step reads, on [ledger]
         * as it is. Placing reads [memory] and moves none of it, so the line never moves the wake
         * memory it was taken from, and no parent's step sees another's.
         */
        fun over(
            ledger: EntitlementLedger,
            root: GroupId,
            competing: Set<GroupId>,
            memory: FairShareAllocator,
            waiting: (AttachmentId) -> Demand,
        ): ShareLine {
            val parentOf = HashMap<GroupId, GroupId>()
            val children = HashMap<GroupId, HashMap<GroupId, AttachmentRecord>>()
            for (group in competing) {
                if (group == root) continue
                val edge = checkNotNull(ledger.lineageOf(group)?.lastOrNull()) { "${group.value} competes but has no lineage" }
                val record = checkNotNull(ledger.record(edge)) { "lineage edge ${edge.value} has no record" }
                parentOf[group] = record.parent
                children.getOrPut(record.parent) { HashMap() }[group] = record
            }
            val families = children.mapValues { (parent, family) ->
                Family.of(family, memory.place(parent, ledger, waiting))
            }
            return ShareLine(root, parentOf, families)
        }
    }
}
