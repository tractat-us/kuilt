package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `compact` leaves alone a `Remove` whose insert this replica does not hold (#4729).
 *
 * A `Remove` may arrive before its `Insert`, so that is a normal state. It is a lasting one when a
 * peer sends a `Remove` with a real element's dot but another Lamport time: the dot is stable, and
 * the insert never comes. Looking the insert up used to throw, and that ended clean-up for good.
 */
class CompactLeavesUnheldRemovesTest {
    private val a = ReplicaId("a")
    private val stable = VersionVector.of(mapOf(a to 1L))

    @Test
    fun `an Rga still collects its other tombstones`() {
        val (one, insert) = Rga.empty<String>().insertAt(a, 0, "v")
        val stray = RgaOp.Remove<String>(insert.id.copy(lamport = 99L))
        val removed = one.apply(RgaOp.Remove(insert.id)).apply(stray)

        val (compacted, op) = checkNotNull(removed.compact(stable, stable, stable))

        assertAll(
            { assertEquals(mapOf(insert.id to RgaId.HEAD), op.positions) },
            { assertEquals(setOf(stray.id), compacted.tombstones, "the stray remove is kept") },
            { assertEquals(null, compacted.compact(stable, stable, stable), "nothing is left to collect") },
        )
    }

    @Test
    fun `a Fugue still collects its other tombstones`() {
        val (one, insert) = Fugue.empty<String>().insertAt(a, 0, "v")
        val stray = FugueOp.Remove<String>(insert.id.copy(lamport = 99L))
        val removed = one.apply(FugueOp.Remove(insert.id)).apply(stray)

        val (compacted, op) = checkNotNull(removed.compact(stable, stable, stable))

        assertAll(
            { assertEquals(mapOf(insert.id to insert.place()), op.positions) },
            { assertEquals(setOf(stray, op), compacted.operations().toSet(), "the stray remove is kept") },
            { assertEquals(null, compacted.compact(stable, stable, stable), "nothing is left to collect") },
        )
    }
}
