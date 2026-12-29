package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What [Restartable] promises, and what an [ORMap] needs from its values (#3126).
 *
 * Somebody removes a key and writes it again, so its value starts from empty. An old copy of the
 * value then arrives from a device that had not heard of it. The write has to be there after the
 * merge, in either order.
 *
 * The law plays every history of up to three writes before the restart and up to two after it, by
 * two devices. **The controls are types that must break it.** Each of them reuses a number or a
 * name after a restart, or keeps a tombstone, and none of them may carry the marker.
 */
class RestartableTest {
    private val devices = listOf(ReplicaId("A"), ReplicaId("B"))

    /**
     * One type under the law. [write] makes the [n]th write of a history, which no other write
     * repeats, and [holds] says whether a value still shows it.
     */
    private class Subject<S : Quilted<S>>(
        val empty: S,
        val write: S.(by: ReplicaId, n: Int) -> S,
        val holds: S.(by: ReplicaId, n: Int) -> Boolean,
    )

    private val register = Subject(
        LWWRegister.empty<Int>(),
        write = { by, n -> set(by, timestamp = n.toLong(), value = n) },
        holds = { _, n -> value == n },
    )
    private val map = Subject(
        LWWMap.empty<String, Int>(),
        write = { by, n -> piece(set(by, timestamp = n.toLong(), key = "k", value = n)) },
        holds = { _, n -> this["k"] == n },
    )
    private val set = Subject(
        GSet.empty<Int>(),
        write = { _, n -> piece(add(n)) },
        holds = { _, n -> contains(n) },
    )

    @Test
    fun aWriteAfterARestartOutlivesTheOldCopy() = assertAll(
        { assertEquals(Tally(CHECKS, lost = 0), restarts(register), "LWWRegister") },
        { assertEquals(Tally(CHECKS, lost = 0), restarts(map), "LWWMap") },
        { assertEquals(Tally(CHECKS, lost = 0), restarts(set), "GSet") },
    )

    /** The same through the map: A removes the key and writes it again, while B puts the old copy back. */
    @Test
    fun aWriteToARecreatedKeyOutlivesTheOldCopy() = assertAll(
        { assertEquals(Tally(CHECKS, lost = 0), recreations(register), "LWWRegister") },
        { assertEquals(Tally(CHECKS, lost = 0), recreations(map), "LWWMap") },
        { assertEquals(Tally(CHECKS, lost = 0), recreations(set), "GSet") },
    )

    /** Each of these loses a write in some history, so the law can fail, and the marker is not theirs. */
    @Test
    fun typesThatCountOrNameFromTheirOwnStateLoseAWrite() {
        val refused = mapOf(
            "GCounter" to restarts(
                Subject(GCounter.ZERO, { by, _ -> piece(inc(by)) }, { _, _ -> true }),
                sees = { old, joined -> joined.value > old.value },
            ),
            "MVRegister" to restarts(
                Subject(MVRegister.empty<Int>(), { by, n -> set(by, n) }, { _, n -> n in values }),
            ),
            "ORSet" to restarts(
                Subject(ORSet.empty<Int>(), { by, n -> piece(add(by, n)) }, { _, n -> n in elements }),
            ),
            "TwoPhaseSet" to restarts(
                Subject(
                    TwoPhaseSet.empty<String>(),
                    write = { _, _ -> if ("x" in elements) piece(remove("x")) else piece(add("x")) },
                    holds = { _, _ -> "x" in elements },
                ),
                after = 1..1,
            ),
            "LWWRegister, stamped from its own last stamp" to restarts(
                Subject(
                    LWWRegister.empty<Int>(),
                    write = { by, n -> set(by, timestamp = maxOf(timestamp, 0L) + 1, value = n) },
                    holds = { _, n -> value == n },
                ),
            ),
        )
        assertAll(*refused.map { (name, tally) -> { assertTrue(tally.lost > 0, "$name lost nothing: $tally") } }.toTypedArray())
    }

    private data class Tally(val checked: Int, val lost: Int)

    private fun <S : Quilted<S>> restarts(
        subject: Subject<S>,
        after: IntRange = AFTER,
        sees: (old: S, joined: S) -> Boolean = { _, _ -> true },
    ): Tally = tally(after) { before, then ->
        val old = subject.play(before, from = 1)
        val fresh = subject.play(then, from = before.size + 1)
        listOf(old.piece(fresh), fresh.piece(old)).all { joined ->
            sees(old, joined) && subject.holds(joined, then.last(), before.size + then.size)
        }
    }

    private fun <S : Restartable<S>> recreations(subject: Subject<S>): Tally = tally(AFTER) { before, then ->
        val (a, b) = devices
        val old = subject.play(before, from = 1)
        val base = ORMap.empty<String, S>().piece { it.put(a, "k", old) }
        val again = base.piece { it.remove("k") }
            .piece { it.put(a, "k", subject.play(then, from = before.size + 1)) }
        val putBack = base.piece { it.put(b, "k", old) }
        listOf(again.piece(putBack), putBack.piece(again)).all { joined ->
            joined["k"]?.let { subject.holds(it, then.last(), before.size + then.size) } ?: false
        }
    }

    private fun <S : Quilted<S>> Subject<S>.play(writers: List<ReplicaId>, from: Int): S =
        writers.foldIndexed(empty) { index, state, by -> state.write(by, from + index) }

    private fun tally(after: IntRange, keeps: (before: List<ReplicaId>, after: List<ReplicaId>) -> Boolean): Tally {
        val verdicts = BEFORE.flatMap(::writers).flatMap { before ->
            after.flatMap(::writers).map { then -> keeps(before, then) }
        }
        return Tally(verdicts.size, verdicts.count { !it })
    }

    /** Every way for the two devices to share out [count] writes. */
    private fun writers(count: Int): List<List<ReplicaId>> =
        (1..count).fold(listOf(emptyList())) { all, _ -> all.flatMap { prefix -> devices.map { prefix + it } } }

    private companion object {
        val BEFORE = 1..3
        val AFTER = 1..2

        /** (2 + 4 + 8) histories before the restart, times (2 + 4) after it. */
        const val CHECKS = 84
    }
}
