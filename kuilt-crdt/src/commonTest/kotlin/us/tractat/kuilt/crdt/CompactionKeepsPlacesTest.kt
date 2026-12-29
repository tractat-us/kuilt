package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Compaction never moves an element that is still visible (#4750).
 *
 * A removed element keeps its place when its value goes, so a list reads as if nothing had been thrown away: for an
 * insert that named the element before the compaction, and for one that names it after. The rule and what it was
 * tested on are in `docs/architecture/list-compaction.md`.
 */
@OptIn(ExperimentalSerializationApi::class)
abstract class CompactionKeepsPlacesTest<S : Quilted<S>, Op : Any> {

    protected abstract val empty: S
    protected abstract val serializer: KSerializer<S>
    protected abstract fun insertAt(s: S, who: ReplicaId, at: Int, value: Int): Pair<S, Op>
    protected abstract fun removeAt(s: S, at: Int): Pair<S, Op>
    protected abstract fun compact(s: S, stableCut: VersionVector): Pair<S, Op>?
    protected abstract fun apply(s: S, op: Op): S
    protected abstract fun read(s: S): List<Int>

    /** The ids that a compaction names, and the id of any other op. */
    protected abstract fun idsOf(op: Op): Set<Any>

    /** The compaction [op] as two, each with a part of its elements, or as it is if it names one. */
    protected abstract fun split(op: Op, random: Random): List<Op>

    protected val a: ReplicaId = ReplicaId("a")
    protected val b: ReplicaId = ReplicaId("b")
    protected val c: ReplicaId = ReplicaId("c")

    /** Everything that is removed goes. No replica is asked whether it has heard of all of it. */
    protected fun compactAll(s: S): S = assertNotNull(compact(s, everything), "nothing to compact in ${read(s)}").first

    protected fun S.insert(who: ReplicaId, at: Int, value: Int): S = insertAt(this, who, at, value).first
    protected fun S.remove(value: Int): S = removeAt(this, read(this).indexOf(value)).first

    /** Both orders of merging [x] and [y] read [expected], and so does what the merge decodes to. */
    protected fun assertMerged(expected: List<Int>, x: S, y: S) {
        val merged = x.piece(y)
        assertAll(
            { assertEquals(expected, read(merged)) },
            { assertEquals(expected, read(y.piece(x)), "merged the other way round") },
            { assertEquals(expected, read(decode(merged)), "decoded") },
        )
    }

    private fun bytes(s: S): ByteArray = Cbor.encodeToByteArray(serializer, s)
    protected fun decode(s: S): S = Cbor.decodeFromByteArray(serializer, bytes(s))

    @Test
    fun `a copy that receives a compaction by itself counts the ids in it`() {
        val list = empty.insert(a, 0, 1).insert(a, 1, 2)
        val (_, compaction) = assertNotNull(compact(list.remove(2), everything))
        val received = apply(empty, compaction)
        assertEquals(insertAt(decode(received), b, 0, 3).second, insertAt(received, b, 0, 3).second)
    }

    /** Three copies exchange their whole states. A pair of elements that anybody has read is never read the other way. */
    @Test
    fun `no two visible elements change places`() {
        var compactions = 0
        repeat(HISTORIES) { seed ->
            val random = Random(seed)
            val copies = MutableList(3) { empty }
            val authors = listOf(a, b, c)
            val read = mutableSetOf<Pair<Int, Int>>()
            var next = 0
            repeat(40) {
                val at = random.nextInt(copies.size)
                val copy = copies[at]
                val size = read(copy).size
                copies[at] = when (random.nextInt(8)) {
                    0, 1, 2 -> copy.insert(authors[at], random.nextInt(size + 1), next++)
                    3, 4 -> if (size == 0) copy else removeAt(copy, random.nextInt(size)).first
                    5 -> compact(copy, anyCut(random))?.first?.also { compactions++ } ?: copy
                    else -> copy.piece(copies.random(random))
                }
                val list = read(copies[at])
                list.forEachIndexed { i, first ->
                    list.drop(i + 1).forEach { second ->
                        assertFalse(second to first in read, "seed $seed: $second stood before $first, and now $list")
                        read += first to second
                    }
                }
            }
        }
        assertTrue(compactions > HISTORIES, "only $compactions compactions, so nothing was tested")
    }

    /**
     * Every op travels by itself, in any order, and after each one a list reads like one that has kept everything. To
     * that one a compaction is the inserts and the removals it stands for.
     */
    @Test
    fun `a list reads as if nothing had been thrown away`() {
        var named = 0
        repeat(HISTORIES) { seed ->
            val random = Random(seed)
            val authors = listOf(a, b, c)
            val compacting = MutableList(authors.size) { empty }
            val keeping = MutableList(authors.size) { empty }
            val missing = List(authors.size) { mutableListOf<Op>() }
            val inserts = mutableMapOf<Any, Op>()
            val removals = mutableMapOf<Any, Op>()
            val gone = List(authors.size) { mutableSetOf<Any>() }

            fun receive(at: Int, op: Op) {
                val kept = when {
                    op in inserts.values || op in removals.values -> listOf(op)
                    else -> idsOf(op).also { gone[at].addAll(it) }.flatMap { listOf(inserts.getValue(it), removals.getValue(it)) }
                }
                keeping[at] = kept.fold(keeping[at], ::apply)
            }

            repeat(60) { step ->
                val at = random.nextInt(authors.size)
                val copy = compacting[at]
                val size = read(copy).size
                val made: Pair<S, Op>? = when (random.nextInt(10)) {
                    0, 1, 2 -> insertAt(copy, authors[at], random.nextInt(size + 1), step).also { (_, op) ->
                        inserts[idsOf(op).single()] = op
                        if (namesAnyOf(op, gone[at])) named++
                    }
                    3, 4 -> if (size == 0) null else removeAt(copy, random.nextInt(size)).also { (_, op) -> removals[idsOf(op).single()] = op }
                    5 -> compact(copy, anyCut(random))
                    else -> null
                }
                if (made != null) {
                    compacting[at] = made.first
                    missing.forEachIndexed { other, ops -> if (other != at) ops += made.second }
                    receive(at, made.second)
                } else if (missing[at].isNotEmpty()) {
                    val op = missing[at].removeAt(random.nextInt(missing[at].size))
                    compacting[at] = apply(copy, op)
                    receive(at, op)
                }
                assertEquals(read(keeping[at]), read(compacting[at]), "seed $seed, step $step")
                // Every sixth is enough for the bytes, and takes most of the time away on Kotlin/Native.
                if (step % 6 == 5) assertEquals(read(keeping[at]), read(decode(compacting[at])), "seed $seed, step $step, decoded")
            }
        }
        assertEnoughNamed(named)
    }

    /**
     * Two members and a phone. The phone writes while nobody hears it, and leaves for good. The members clean up without
     * it, twice, and may get each clean-up in two parts. What the phone wrote arrives anywhere in between (#4829).
     */
    @Test
    fun `the last writes of a phone that left stand where they would without a clean-up`() {
        var collected = 0
        repeat(HISTORIES * 4) { seed ->
            val random = Random(seed)
            var shared = empty
            repeat(6) { shared = shared.insert(listOf(a, b, c).random(random), random.nextInt(read(shared).size + 1), it) }

            // The phone removes elements, and types beside those that the members are about to collect.
            val late = mutableListOf<Op>()
            var phone = shared
            repeat(1 + random.nextInt(5)) { step ->
                val size = read(phone).size
                val (next, op) = if (size > 0 && random.nextInt(3) == 0) removeAt(phone, random.nextInt(size))
                else insertAt(phone, c, random.nextInt(size + 1), 100 + step)
                phone = next
                late += op
            }
            late.shuffle(random)

            val members = MutableList(2) { shared }
            var kept = shared
            val waiting = List(2) { mutableListOf<Op>() }
            fun send(op: Op) = waiting.forEach { it += op }
            fun arrive(at: Int) {
                members[at] = apply(members[at], waiting[at].removeAt(random.nextInt(waiting[at].size)))
            }
            repeat(2) { round ->
                repeat(3) { step ->
                    val copy = members[0]
                    val size = read(copy).size
                    val op = if (size > 0 && random.nextBoolean()) removeAt(copy, random.nextInt(size)).second
                    else insertAt(copy, a, random.nextInt(size + 1), 10 * (round + 1) + step).second
                    members[0] = apply(copy, op)
                    members[1] = apply(members[1], op)
                    kept = apply(kept, op)
                }
                // Both members have all of this, and neither has all of the phone's.
                val cut = VersionVector.of(mapOf(a to Long.MAX_VALUE, b to Long.MAX_VALUE, c to shared.causalDots().count { it.replica == c }.toLong()))
                compact(members[0], cut)?.let { (_, cleanUp) ->
                    collected++
                    split(cleanUp, random).forEach(::send)
                }
                repeat(random.nextInt(3)) {
                    if (late.isNotEmpty()) late.removeAt(0).let { send(it); kept = apply(kept, it) }
                }
                repeat(random.nextInt(4)) { waiting.indices.random(random).let { if (waiting[it].isNotEmpty()) arrive(it) } }
            }
            late.forEach { send(it); kept = apply(kept, it) }
            waiting.indices.forEach { at -> while (waiting[at].isNotEmpty()) arrive(at) }

            val copies = members + decode(members[1]) + members[0].piece(phone) + phone.piece(members[1])
            copies.forEachIndexed { i, copy -> assertEquals(read(kept), read(copy), "seed $seed, copy $i") }
        }
        assertTrue(collected > HISTORIES * 4, "only $collected clean-ups, so little was tested")
    }

    /** Whether the insert [op] names one of [ids] as its parent, its predecessor or its right origin. */
    protected abstract fun namesAnyOf(op: Op, ids: Set<Any>): Boolean

    /** [named] inserts named an element that was compacted already. Only a `Fugue` makes those. */
    protected abstract fun assertEnoughNamed(named: Int)

    @Test
    fun `the lattice laws hold over compacted lists in equality and reading and bytes`() {
        repeat(HISTORIES) { seed ->
            val random = Random(seed)
            var shared = empty
            repeat(4) { shared = shared.insert(a, random.nextInt(read(shared).size + 1), it) }
            val (x, y, z) = listOf(a, b, c).mapIndexed { i, who ->
                var copy = shared
                repeat(6) { step ->
                    val size = read(copy).size
                    copy = when (random.nextInt(3)) {
                        0 -> copy.insert(who, random.nextInt(size + 1), 100 * (i + 1) + step)
                        1 -> if (size == 0) copy else removeAt(copy, random.nextInt(size)).first
                        else -> compact(copy, anyCut(random))?.first ?: copy
                    }
                }
                copy
            }
            assertAll(
                { assertSame("idempotent", seed, x.piece(x), x) },
                { assertSame("commutative", seed, x.piece(y), y.piece(x)) },
                { assertSame("associative", seed, x.piece(y).piece(z), x.piece(y.piece(z))) },
                { assertSame("decoded", seed, decode(x.piece(y)), x.piece(y)) },
            )
        }
    }

    /** Each element hangs from the one before, and only the last is left. No step of reading it may recurse. */
    @Test
    fun `a chain of 100 000 compacted elements is read`() {
        for (chain in chainsWithOneLeft(100_000)) {
            val read = decode(chain)
            assertEquals(listOf(0), read(read))
            assertEquals(listOf(0, 1), read(read.insert(b, 1, 1)))
        }
    }

    /** Lists of [count] elements, all but one compacted, in the deepest trees there are. The one left is `0`. */
    protected abstract fun chainsWithOneLeft(count: Int): List<S>

    private fun assertSame(law: String, seed: Int, left: S, right: S) {
        assertEquals(right, left, "seed $seed: $law")
        assertEquals(read(right), read(left), "seed $seed: $law, as read")
        assertEquals(bytes(right).toHexString(), bytes(left).toHexString(), "seed $seed: $law, as bytes")
    }

    private fun anyCut(random: Random): VersionVector =
        VersionVector.of(listOf(a, b, c).associateWith { random.nextLong(12) })

    protected companion object {
        const val HISTORIES: Int = 300

        val everything: VersionVector = VersionVector.of(listOf("a", "b", "c").associate { ReplicaId(it) to Long.MAX_VALUE })
    }
}

class FugueCompactionKeepsPlacesTest : CompactionKeepsPlacesTest<Fugue<Int>, FugueOp<Int>>() {
    override val empty: Fugue<Int> = Fugue.empty()
    override val serializer: KSerializer<Fugue<Int>> = Fugue.wireSerializer(Int.serializer())
    override fun insertAt(s: Fugue<Int>, who: ReplicaId, at: Int, value: Int): Pair<Fugue<Int>, FugueOp<Int>> = s.insertAt(who, at, value)
    override fun removeAt(s: Fugue<Int>, at: Int): Pair<Fugue<Int>, FugueOp<Int>> = s.removeAt(at) ?: error("nothing at $at")
    override fun compact(s: Fugue<Int>, stableCut: VersionVector): Pair<Fugue<Int>, FugueOp<Int>>? =
        s.compact(stableCut)
    override fun apply(s: Fugue<Int>, op: FugueOp<Int>): Fugue<Int> = s.apply(op)
    override fun read(s: Fugue<Int>): List<Int> = s.toList()
    override fun split(op: FugueOp<Int>, random: Random): List<FugueOp<Int>> {
        val places = (op as FugueOp.Compact).positions.entries.map { it.toPair() }.sortedBy { it.first }.shuffled(random)
        return places.chunked(maxOf(1, (places.size + 1) / 2)).map { FugueOp.Compact(it.toMap()) }
    }
    override fun idsOf(op: FugueOp<Int>): Set<Any> = if (op is FugueOp.Compact) op.positions.keys else setOf(op.id)
    override fun namesAnyOf(op: FugueOp<Int>, ids: Set<Any>): Boolean =
        op is FugueOp.Insert && listOfNotNull(op.parent, op.rightOrigin).any { it in ids }
    override fun chainsWithOneLeft(count: Int): List<Fugue<Int>> = FugueSide.entries.map { side ->
        val ids = List(count) { FugueId(it + 1L, a, it + 1L) }
        val places = ids.zip(listOf(FugueId.HEAD) + ids).toMap().mapValues { (_, parent) -> FuguePlace(parent, side, rightOrigin = null) }
        val last = places.getValue(ids.last())
        val left = FugueOp.Insert(ids.last(), 0, last.parent, last.side, last.rightOrigin)
        Fugue.fromOps(setOf(left, FugueOp.Compact(places - ids.last())), count.toLong())
    }

    override fun assertEnoughNamed(named: Int) = assertTrue(named > HISTORIES, "only $named inserts named a compacted element")

    @Test
    fun `an insert that a compaction has not seen stays where it was typed`() {
        val both = empty.insert(a, 0, 1).insert(a, 0, 2)
        val compacted = compactAll(both.remove(2))
        assertMerged(listOf(3, 1), both.insert(a, 1, 3), compacted)
    }

    /** The four steps of #4750: `x` is typed between `p` and `a`, and hangs from the left of `a`. */
    @Test
    fun `an element typed before a removed one does not pass the one before that`() {
        val (p, removed, x) = listOf(1, 2, 3)
        val both = empty.insert(a, 0, p).insert(a, 1, removed)
        assertMerged(listOf(p, x), both.insert(b, 1, x), compactAll(both.remove(removed)))
    }

    /** The second way of #4750, where no side is lost. */
    @Test
    fun `an element typed at the front stays before one that moved up`() {
        val (h, x, y, n) = listOf(1, 2, 3, 4)
        val start = empty.insert(a, 0, h).insert(a, 0, y).insert(a, 0, x)
        val headGone = compactAll(start.remove(h))
        assertEquals(listOf(x, y), headGone.toList())
        assertMerged(listOf(n, y), headGone.insert(a, 0, n), compactAll(headGone.remove(x)))
    }

    /** Six inserts whose order hangs on the right origin of the compacted one. Without it they read `L y N Z P`. */
    @Test
    fun `the right origin of a compacted element still counts`() {
        val (p, l, z) = listOf(1, 2, 3)
        val (m, y, n) = listOf(4, 5, 6)
        val first = empty.insert(a, 0, p)
        val other = first.insert(c, 0, z) // before P, by someone who has not seen L
        val here = first.insert(a, 0, l)
        val there = here.insert(b, 1, n) // after L, by someone who does not see Z
        val both = here.piece(other).insert(a, 1, m).insert(a, 2, y).piece(there)
        assertEquals(listOf(l, m, n, y, z, p).filter { it != m }, both.remove(m).toList())
        assertEquals(listOf(l, n, y, z, p), compactAll(both.remove(m)).toList())
    }

    @Test
    fun `an insert may name an element that is known only by its compaction`() {
        val list = empty.insert(a, 0, 1).insert(a, 1, 2)
        val (_, compaction) = assertNotNull(compact(list.remove(2), everything))
        val (_, insert) = apply(empty, compaction).insertAt(b, 0, 3)
        assertTrue(namesAnyOf(insert, idsOf(compaction)), "$insert names no compacted element")
    }
}

class RgaCompactionKeepsPlacesTest : CompactionKeepsPlacesTest<Rga<Int>, RgaOp<Int>>() {
    override val empty: Rga<Int> = Rga.empty()
    override val serializer: KSerializer<Rga<Int>> = Rga.wireSerializer(Int.serializer())
    override fun insertAt(s: Rga<Int>, who: ReplicaId, at: Int, value: Int): Pair<Rga<Int>, RgaOp<Int>> = s.insertAt(who, at, value)
    override fun removeAt(s: Rga<Int>, at: Int): Pair<Rga<Int>, RgaOp<Int>> = s.removeAt(at) ?: error("nothing at $at")
    override fun compact(s: Rga<Int>, stableCut: VersionVector): Pair<Rga<Int>, RgaOp<Int>>? =
        s.compact(stableCut)
    override fun apply(s: Rga<Int>, op: RgaOp<Int>): Rga<Int> = s.apply(op)
    override fun read(s: Rga<Int>): List<Int> = s.toList()
    override fun split(op: RgaOp<Int>, random: Random): List<RgaOp<Int>> {
        val places = (op as RgaOp.Compact).positions.entries.map { it.toPair() }.sortedBy { it.first }.shuffled(random)
        return places.chunked(maxOf(1, (places.size + 1) / 2)).map { RgaOp.Compact(it.toMap()) }
    }
    override fun idsOf(op: RgaOp<Int>): Set<Any> = when (op) {
        is RgaOp.Insert -> setOf(op.id)
        is RgaOp.Remove -> setOf(op.id)
        is RgaOp.Compact -> op.positions.keys
    }
    override fun namesAnyOf(op: RgaOp<Int>, ids: Set<Any>): Boolean = op is RgaOp.Insert && op.after in ids
    override fun chainsWithOneLeft(count: Int): List<Rga<Int>> {
        val ids = List(count) { RgaId(it + 1L, a, it + 1L) }
        val places = ids.zip(listOf(RgaId.HEAD) + ids).toMap()
        val left = RgaOp.Insert(ids.last(), 0, places.getValue(ids.last()))
        return listOf(Rga.fromOps(setOf(left, RgaOp.Compact(places - ids.last())), count.toLong()))
    }

    override fun assertEnoughNamed(named: Int) = assertEquals(0, named, "an Rga insert names a visible element or the head")

    @Test
    fun `an insert that a compaction has not seen stays where it was typed`() {
        val both = empty.insert(a, 0, 1).insert(a, 0, 2)
        val compacted = compactAll(both.remove(1))
        assertMerged(listOf(2, 3), both.insert(a, 2, 3), compacted)
    }
}
