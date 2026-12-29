package us.tractat.kuilt.crdt

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Where an element goes whose predecessor has no value any more.
 *
 * History windowing drops a *leading prefix* of live inserts, and in a chat log each element that is left chains off a
 * dropped one. A [RgaOp.Compact] keeps the place of what it drops, so what is left stands where it stood (#4750).
 * An element whose predecessor is nowhere, not even as a place, is a child of [RgaId.HEAD], ordered with its other
 * children by descending id (#254).
 */
class RgaRerootTest {

    private val p = ReplicaId("p")

    /** Build `[0,1,2,3,4,5]` as a tail-appended chain (each element `after` the previous). */
    private fun chainOfSix(): Pair<Rga<String>, List<RgaOp.Insert<String>>> {
        var rga = Rga.empty<String>()
        var after = RgaId.HEAD
        val ops = (0..5).map { i ->
            val (next, op) = rga.insertAfter(p, after, "$i")
            rga = next
            after = op.id
            op
        }
        return rga to ops
    }

    @Test
    fun droppingLeadingPrefixRerootsRetainedWindowAtHead() {
        val (rga, ops) = chainOfSix()
        assertEquals(listOf("0", "1", "2", "3", "4", "5"), rga.toList(), "baseline chain renders in order")

        // Window-drop the leading three live inserts via a Compact (purges Insert(0..2)).
        val dropped = mapOf(
            ops[0].id to RgaId.HEAD,
            ops[1].id to ops[0].id,
            ops[2].id to ops[1].id,
        )
        val windowed = rga.apply(RgaOp.Compact(dropped))

        assertEquals(
            listOf("3", "4", "5"),
            windowed.toList(),
            "retained window re-roots at HEAD — does not collapse to [] when its predecessor is purged",
        )
    }

    @Test
    fun divergentWindowsConvergeMostAggressiveWins() {
        val (rga, ops) = chainOfSix()

        // Peer X drops {0,1,2}; peer Y drops {0,1}. Different windows, same op-log otherwise.
        val x = rga.apply(RgaOp.Compact(mapOf(
            ops[0].id to RgaId.HEAD,
            ops[1].id to ops[0].id,
            ops[2].id to ops[1].id,
        )))
        val y = rga.apply(RgaOp.Compact(mapOf(
            ops[0].id to RgaId.HEAD,
            ops[1].id to ops[0].id,
        )))

        // Set-union merge in both directions must converge to the more-aggressive window [3,4,5].
        val xy = x.piece(y)
        val yx = y.piece(x)

        assertEquals(listOf("3", "4", "5"), xy.toList(), "X∪Y converges to the most-aggressive window")
        assertEquals(xy.toList(), yx.toList(), "merge is commutative — both orders agree")
    }

    @Test
    fun childrenOfTwoCompactedRootsStandAsTheirRootsDid() {
        // Two independent chains rooted at HEAD whose roots get purged.
        val (r0, a) = Rga.empty<String>().insertAfter(p, RgaId.HEAD, "a-root")
        val (r1, _) = r0.insertAfter(p, a.id, "a-child")
        val (r2, b) = r1.insertAfter(p, RgaId.HEAD, "b-root")
        val (r3, _) = r2.insertAfter(p, b.id, "b-child")

        // Purge both roots; a-child and b-child stay where their roots stood.
        val windowed = r3.apply(RgaOp.Compact(mapOf(a.id to RgaId.HEAD, b.id to RgaId.HEAD)))

        assertEquals(
            listOf("b-child", "a-child"),
            windowed.toList(),
            "they stand as their roots did",
        )
    }

    /**
     * An element stays below what its compacted predecessor stood below (#293). Build `[M, I, J]` (I removed, then GC'd). Hung from HEAD, J would sort
     * above M (`[J, M]`). `Compact({I→M})` records I's place, J hangs from I, and the list reads `[M, J]`.
     */
    @Test
    fun aSuccessorOfACompactedElementStaysInPlace() {
        val (r0, opM) = Rga.empty<String>().insertAfter(p, RgaId.HEAD, "M")
        val (r1, opI) = r0.insertAfter(p, opM.id, "I")
        val (r2, opJ) = r1.insertAfter(p, opI.id, "J")
        assertEquals(listOf("M", "I", "J"), r2.toList(), "baseline renders in insertion order")

        // Tombstone I (the eviction target), then GC it via Compact — J's `after` is purged.
        val tombstoned = r2.removeAt(1)!!.first
        assertEquals(listOf("M", "J"), tombstoned.toList(), "I tombstoned, J still chains off it")

        val windowed = tombstoned.apply(RgaOp.Compact(mapOf(opI.id to opM.id)))

        assertEquals(
            listOf("M", "J"),
            windowed.toList(),
            "Compact records I.after=M, so J stays below M",
        )
    }

    @Test
    fun aSuccessorOfTwoCompactedElementsStaysInPlace() {
        // Build M→I→K→J (each element after the previous), then tombstone I and K.
        val (r0, opM) = Rga.empty<String>().insertAfter(p, RgaId.HEAD, "M")
        val (r1, opI) = r0.insertAfter(p, opM.id, "I")
        val (r2, opK) = r1.insertAfter(p, opI.id, "K")
        val (r3, opJ) = r2.insertAfter(p, opK.id, "J")
        assertEquals(listOf("M", "I", "K", "J"), r3.toList(), "baseline")

        val t1 = r3.removeAt(1)!!.first  // tombstone I → visible [M, K, J]
        val t2 = t1.removeAt(1)!!.first  // tombstone K → visible [M, J]
        assertEquals(listOf("M", "J"), t2.toList(), "I and K tombstoned")

        // GC K first (K.after=I, I still present).
        val gcK = t2.apply(RgaOp.Compact(mapOf(opK.id to opI.id)))
        assertEquals(listOf("M", "J"), gcK.toList(), "K GC'd; J hangs from it still")

        // GC I second (I.after=M): two-hop chain J→K(compacted,pos=I)→I(compacted,pos=M)→M(present).
        val gcKI = gcK.apply(RgaOp.Compact(mapOf(opI.id to opM.id)))
        assertEquals(listOf("M", "J"), gcKI.toList(), "J hangs from K, I and M in turn; no reorder")
    }
}
