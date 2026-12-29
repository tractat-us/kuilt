package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

// not wire vectors: states that no build writes, with one id twice

/**
 * Ops that disagree about one id read as one list, whatever order they arrive in (#4743).
 *
 * No honest replica mints such a pair. A faulty or hostile one can, and each replica then has to settle it
 * alone, from the ops and not from their arrival.
 */
@OptIn(ExperimentalSerializationApi::class)
class OneIdTwoOpsTest {
    private val r = ReplicaId("R")

    // ── The rows of #4743 ────────────────────────────────────────────────────

    @Test
    fun `a Fugue element with two values shows neither`() {
        val before = fugueInsert(1, 0)
        val after = fugueInsert(3, 3, parent = before.id)
        val pair = listOf(fugueInsert(2, 1, parent = before.id), fugueInsert(2, 2, parent = before.id))
        assertEquals(setOf(listOf(0, 3)), fugueReadings(listOf(before, after) + pair))
    }

    @Test
    fun `an Rga element with two values shows neither`() {
        val before = rgaInsert(1, 0)
        val after = rgaInsert(3, 3, after = before.id)
        val pair = listOf(rgaInsert(2, 1, after = before.id), rgaInsert(2, 2, after = before.id))
        assertEquals(setOf(listOf(0, 3)), rgaReadings(listOf(before, after) + pair))
    }

    @Test
    fun `ids that differ only in seq are two elements in one order`() {
        val rga = listOf(1L, 2L, 3L).map { seq -> RgaOp.Insert(RgaId(1L, r, seq), seq.toInt(), RgaId.HEAD) }
        val fugue = listOf(1L, 2L, 3L).map { seq ->
            FugueOp.Insert(FugueId(1L, r, seq), seq.toInt(), FugueId.HEAD, FugueSide.Right, rightOrigin = null)
        }
        assertAll(
            { assertEquals(setOf(listOf(3, 2, 1)), rgaReadings(rga)) },
            { assertEquals(setOf(listOf(3, 2, 1)), fugueReadings(fugue)) },
        )
    }

    @Test
    fun `an element compacted twice was where its higher parent says`() {
        val one = fugueInsert(1, 1)
        val two = fugueInsert(2, 2, parent = one.id)
        val gone = FugueId(3L, r, 3L)
        val four = fugueInsert(4, 4, parent = gone)
        val compacts = listOf(FugueId.HEAD, one.id, two.id).map { FugueOp.Compact(mapOf(gone to FuguePlace(it, FugueSide.Right, rightOrigin = null))) }
        assertEquals(setOf(listOf(1, 2, 4)), fugueReadings(listOf<FugueOp<Int>>(one, two, four) + compacts))
    }

    @Test
    fun `an element placed twice and valued once is shown once`() {
        val one = fugueInsert(1, 1)
        val two = fugueInsert(2, 2, parent = one.id)
        val pair = listOf(fugueInsert(3, 3), fugueInsert(3, 3, parent = two.id))
        assertEquals(setOf(listOf(1, 2, 3)), fugueReadings(listOf(one, two) + pair))
    }

    // ── Any ops, any order ───────────────────────────────────────────────────

    @Test
    fun `any ops about few ids read alike in every order`() {
        var contested = 0
        for (seed in 0L until 300L) {
            val random = Random(seed)
            val fugue = List(6) { anyFugueOp(random) }
            val rga = List(6) { anyRgaOp(random) }
            if (fugue.filterIsInstance<FugueOp.Insert<Int>>().toSet().groupBy { it.id }.any { it.value.size > 2 }) contested++
            assertEquals(1, fugueReadings(fugue, random).size, "Fugue, seed=$seed: $fugue")
            assertEquals(1, rgaReadings(rga, random).size, "Rga, seed=$seed: $rga")
        }
        check(contested > 20) { "rig: three inserts share an id in $contested runs only" }
    }

    @Test
    fun `states that disagree about ids obey the lattice laws and share their bytes`() {
        for (seed in 0L until 300L) {
            val random = Random(seed)
            val f = List(3) { List(3) { anyFugueOp(random) }.fold(Fugue.empty<Int>()) { s, op -> s.apply(op) } }
            val g = List(3) { List(3) { anyRgaOp(random) }.fold(Rga.empty<Int>()) { s, op -> s.apply(op) } }
            assertAll(
                { assertLaws(f, Fugue<Int>::toList, ::fugueBytes, "Fugue, seed=$seed") },
                { assertLaws(g, Rga<Int>::toList, ::rgaBytes, "Rga, seed=$seed") },
            )
        }
    }

    // ── What is kept, and what compaction may drop ───────────────────────────

    @Test
    fun `compaction keeps an element with two values until it is removed`() {
        val pair = listOf(rgaInsert(1, 1), rgaInsert(1, 2))
        val both = pair.fold(Rga.empty<Int>()) { s, op -> s.apply(op) }
        val all = VersionVector.of(mapOf(r to 1L))
        val removed = both.apply(RgaOp.Remove(pair[0].id))
        assertAll(
            { assertEquals(setOf(pair[0].id), both.tombstones) },
            { assertEquals(0, both.size) },
            { assertEquals(null, both.compact(all, all, all)) },
            { assertEquals(setOf(pair[0].id), removed.compact(all, all, all)?.second?.positions?.keys) },
        )
    }

    /** Pinned from the JVM. The other targets have to write the same. */
    @Test
    fun `the bytes of an id with two values are fixed`() {
        val fugue = listOf(fugueInsert(1, 7), fugueInsert(1, 5)).fold(Fugue.empty<Int>()) { s, op -> s.apply(op) }
        val rga = listOf(rgaInsert(1, 7), rgaInsert(1, 5)).fold(Rga.empty<Int>()) { s, op -> s.apply(op) }
        assertAll(
            { assertEquals(FUGUE_TWO_VALUES, fugueBytes(fugue)) },
            { assertEquals(RGA_TWO_VALUES, rgaBytes(rga)) },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun fugueInsert(n: Int, value: Int, parent: FugueId = FugueId.HEAD) =
        FugueOp.Insert(FugueId(n.toLong(), r, n.toLong()), value, parent, FugueSide.Right, rightOrigin = null)

    private fun rgaInsert(n: Int, value: Int, after: RgaId = RgaId.HEAD) =
        RgaOp.Insert(RgaId(n.toLong(), r, n.toLong()), value, after)

    /** An op about one of three ids, two of which differ only in seq. */
    private fun anyFugueOp(random: Random): FugueOp<Int> {
        val ids = listOf(FugueId(1L, r, 1L), FugueId(2L, r, 2L), FugueId(2L, r, 3L), FugueId(3L, r, 4L))
        val at = random.nextInt(ids.size)
        val older = listOf(FugueId.HEAD) + ids.take(minOf(at, if (at == 2) 1 else at))
        return when (random.nextInt(8)) {
            0 -> FugueOp.Remove(ids[at])
            1 -> FugueOp.Compact(mapOf(ids[at] to FuguePlace(older.random(random), if (random.nextBoolean()) FugueSide.Left else FugueSide.Right, (older + null).random(random))))
            else -> {
                val side = listOf(FugueSide.Left, FugueSide.Right).random(random)
                val rightOrigin = if (side == FugueSide.Right) (older + null).random(random) else null
                FugueOp.Insert(ids[at], random.nextInt(3), older.random(random), side, rightOrigin)
            }
        }
    }

    private fun anyRgaOp(random: Random): RgaOp<Int> {
        val ids = listOf(RgaId(1L, r, 1L), RgaId(2L, r, 2L), RgaId(2L, r, 3L), RgaId(3L, r, 4L))
        val at = random.nextInt(ids.size)
        val older = listOf(RgaId.HEAD) + ids.take(minOf(at, if (at == 2) 1 else at))
        return when (random.nextInt(8)) {
            0 -> RgaOp.Remove(ids[at])
            1 -> RgaOp.Compact(mapOf(ids[at] to older.random(random)))
            else -> RgaOp.Insert(ids[at], random.nextInt(3), older.random(random))
        }
    }

    /**
     * Every list that [ops] read as: applied one at a time, pieced from states of one op, pieced from two
     * halves, and decoded. All orders of up to five ops, or 40 of them picked by [random].
     */
    private fun fugueReadings(ops: List<FugueOp<Int>>, random: Random = Random(0)): Set<List<Int>> =
        orders(ops, random).flatMapTo(mutableSetOf()) { order ->
            readings(order, Fugue.empty<Int>(), { s, op -> s.apply(op) }) { Cbor.decodeFromByteArray(fugueSerializer, Cbor.encodeToByteArray(fugueSerializer, it)) }
                .map { it.toList() }
        }

    private fun rgaReadings(ops: List<RgaOp<Int>>, random: Random = Random(0)): Set<List<Int>> =
        orders(ops, random).flatMapTo(mutableSetOf()) { order ->
            readings(order, Rga.empty<Int>(), { s, op -> s.apply(op) }) { Cbor.decodeFromByteArray(rgaSerializer, Cbor.encodeToByteArray(rgaSerializer, it)) }
                .map { it.toList() }
        }

    private fun <Op, S : Quilted<S>> readings(ops: List<Op>, empty: S, apply: (S, Op) -> S, decode: (S) -> S): List<S> {
        val applied = ops.fold(empty, apply)
        val single = ops.map { apply(empty, it) }
        val (left, right) = ops.chunked((ops.size + 1) / 2).map { it.fold(empty, apply) }
        return listOf(applied, single.reduce { a, b -> a.piece(b) }, left.piece(right), decode(applied))
    }

    private fun <Op> orders(ops: List<Op>, random: Random): List<List<Op>> =
        if (ops.size > 5) List(40) { ops.shuffled(random) } else permutations(ops)

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.isEmpty()) listOf(items) else items.indices.flatMap { i ->
            permutations(items.take(i) + items.drop(i + 1)).map { listOf(items[i]) + it }
        }

    private fun <S : Quilted<S>> assertLaws(s: List<S>, read: (S) -> List<Int>, bytes: (S) -> String, label: String) {
        val (a, b, c) = s
        val same = listOf(
            Triple("idempotent", a.piece(a), a),
            Triple("commutative", a.piece(b), b.piece(a)),
            Triple("associative", a.piece(b).piece(c), a.piece(b.piece(c))),
        )
        for ((law, left, right) in same) {
            assertEquals(right, left, "$label: $law")
            assertEquals(read(right), read(left), "$label: $law, as read")
            assertEquals(bytes(right), bytes(left), "$label: $law, as bytes")
        }
    }

    private val fugueSerializer = Fugue.wireSerializer(Int.serializer())
    private val rgaSerializer = Rga.wireSerializer(Int.serializer())
    private fun fugueBytes(s: Fugue<Int>): String = Cbor.encodeToByteArray(fugueSerializer, s).toHexString()
    private fun rgaBytes(s: Rga<Int>): String = Cbor.encodeToByteArray(rgaSerializer, s).toHexString()

    private companion object {
        const val FUGUE_TWO_VALUES =
            "bf636f70739fbf617400626964bf676c616d706f727401697265706c696361496461526373657101ff6176056170bf676c616d706f72743b7fffffffffffffff697265706c6963614964606373657100ff6173655269676874ffbf617400626964bf676c616d706f727401697265706c696361496461526373657101ff6176076170bf676c616d706f72743b7fffffffffffffff697265706c6963614964606373657100ff6173655269676874ffffff"
        const val RGA_TWO_VALUES =
            "bf636f70739fbf617400626964bf676c616d706f727401697265706c696361496461526373657101ff6176056161bf676c616d706f72743b7fffffffffffffff697265706c6963614964606373657100ffffbf617400626964bf676c616d706f727401697265706c696361496461526373657101ff6176076161bf676c616d706f72743b7fffffffffffffff697265706c6963614964606373657100ffffff6e636f6d70616374656442656c6f77bfffff"
    }
}
