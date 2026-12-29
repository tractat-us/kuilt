package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        val counter = Subject(GCounter.ZERO, { by, _ -> piece(inc(by)) }, { _, _ -> value > 0 })
        val candidates = Subject(MVRegister.empty<Int>(), { by, n -> set(by, n) }, { _, n -> n in values })
        val tagged = Subject(ORSet.empty<Int>(), { by, n -> piece(add(by, n)) }, { _, n -> n in elements })
        val tombstoned = Subject(
            TwoPhaseSet.empty<String>(),
            write = { _, _ -> if ("x" in elements) piece(remove("x")) else piece(add("x")) },
            holds = { _, _ -> "x" in elements },
        )
        val ownStamp = Subject(
            LWWRegister.empty<Int>(),
            write = { by, n -> set(by, timestamp = maxOf(timestamp, 0L) + 1, value = n) },
            holds = { _, n -> value == n },
        )
        val losing = mapOf(
            "GCounter" to restarts(counter, sees = { old, joined -> joined.value > old.value }),
            "MVRegister" to restarts(candidates),
            "ORSet" to restarts(tagged),
            "TwoPhaseSet" to restarts(tombstoned, after = 1..1),
            "LWWRegister, stamped from its own last stamp" to restarts(ownStamp),
        )
        val unmarked = listOf(counter, candidates, tagged, tombstoned).map { it.empty }
        assertAll(
            *losing.map { (name, tally) -> { assertTrue(tally.lost > 0, "$name lost nothing: $tally") } }.toTypedArray(),
            *unmarked.map { { assertFalse(it is Restartable<*>, "${it::class.simpleName} is marked") } }.toTypedArray(),
        )
    }

    /** How Ann's app gets its [LWWTimestampSource] back after she removed the key, if it stopped at all. */
    private enum class Restart { NONE, FROM_THE_MAP, FROM_A_STORED_TIMESTAMP }

    /** A value that holds a name: how Bob, Ann and Carl write it, and what Ann's source learns from it. */
    private class Named<S : Restartable<S>>(
        val bobs: S,
        val anns: (timestamp: Long) -> S,
        val byCarl: (old: S) -> S,
        val tell: LWWTimestampSource.(S) -> Unit,
        val name: (S) -> String?,
    )

    private val namedRegister = Named(
        bobs = LWWRegister.empty<String>().set(bob, FAST, "bob"),
        anns = { LWWRegister.empty<String>().set(ann, it, "ann") },
        byCarl = { it },
        tell = { advancePast(it.timestamp) },
        name = { it.value },
    )

    /** Carl need not write the name. He changes another field in the copy he read, and puts that. */
    private val namedMap = Named(
        bobs = LWWMap.empty<String, String>().piece { it.set(bob, FAST, "name", "bob") },
        anns = { at -> LWWMap.empty<String, String>().piece { it.set(ann, at, "name", "ann") } },
        byCarl = { old -> old.piece { it.set(carl, SLOW, "color", "red") } },
        tell = { advancePast(it) },
        name = { it["name"] },
    )

    /**
     * Bob's clock runs ahead of Ann's. She sees his name, removes the key and writes hers, while Carl, who has
     * not heard of the removal, puts the old value back. She saw what she removed, so her name has to stay.
     */
    private fun <S : Restartable<S>> Named<S>.after(told: Boolean, restart: Restart): Set<String?> {
        fun source() = LWWTimestampSource { SLOW }
        fun LWWTimestampSource.tellAll(map: ORMap<String, S>) = map.keys.mapNotNull { map[it] }.forEach { tell(it) }

        val shared = ORMap.empty<String, S>().piece { it.put(bob, "k", bobs) }
        val first = source().also { if (told) it.tellAll(shared) }
        val removed = shared.piece { it.remove("k") }
        val later = when (restart) {
            Restart.NONE -> first
            Restart.FROM_THE_MAP -> source().also { it.tellAll(removed) }
            Restart.FROM_A_STORED_TIMESTAMP -> source().also { it.advancePast(first.next()) }
        }
        val hers = removed.piece { it.put(ann, "k", anns(later.next())) }
        val putBack = shared.piece { it.put(carl, "k", byCarl(checkNotNull(shared["k"]))) }
        return listOf(hers.piece(putBack), putBack.piece(hers)).map { map -> map["k"]?.let(name) }.toSet()
    }

    private fun assertNames(expected: String, told: Boolean, restart: Restart) = assertAll(
        { assertEquals(setOf<String?>(expected), namedRegister.after(told, restart), "LWWRegister, told=$told, $restart") },
        { assertEquals(setOf<String?>(expected), namedMap.after(told, restart), "LWWMap, told=$told, $restart") },
    )

    @Test
    fun aTimestampAboveAllThatWasSeenKeepsTheWrite() = assertAll(
        { assertNames("ann", told = true, Restart.NONE) },
        { assertNames("ann", told = true, Restart.FROM_A_STORED_TIMESTAMP) },
    )

    /** Leave out one of the terms that [Restartable] gives, and Ann's name is lost. */
    @Test
    fun withoutOneOfTheTermsForTimestampsTheWriteIsLost() = assertAll(
        { assertNames("bob", told = false, Restart.NONE) },
        { assertNames("bob", told = false, Restart.FROM_A_STORED_TIMESTAMP) },
        { assertNames("bob", told = true, Restart.FROM_THE_MAP) },
    )

    /** No write of a value is lost here. But what Ann removed is back, also the field she removed first. */
    @Test
    fun whatWentWithTheKeyComesBackWhenSomebodyWritesToIt() {
        val fields = LWWMap.empty<String, Int>().piece { it.set(ann, 1, "x", 1) }.piece { it.set(ann, 2, "y", 2) }
        val shared = ORMap.empty<String, LWWMap<String, Int>>().piece { it.put(ann, "k", fields) }
        val without = shared.piece { it.put(ann, "k", fields.piece(fields.remove(ann, 5, "x"))) }.piece { it.remove("k") }
        val again = without.piece { it.put(ann, "k", LWWMap.empty<String, Int>().piece { new -> new.set(ann, 6, "new", 6) }) }
        val byBob = shared.piece { it.put(bob, "k", fields.piece(fields.set(bob, 7, "z", 7))) }
        assertEquals(setOf("x", "y", "z", "new"), again.piece(byBob)["k"]?.entries?.keys)
    }

    private data class Tally(val checked: Int, val lost: Int)

    private fun <S : Quilted<S>> restarts(
        subject: Subject<S>,
        after: IntRange = AFTER,
        sees: (old: S, joined: S) -> Boolean = { _, _ -> true },
    ): Tally = tally(after) { before, then ->
        val old = subject.play(before, from = 1)
        val fresh = subject.play(then, from = before.size + 1)
        assertTrue(subject.holds(fresh, then.last(), before.size + then.size), "the write is not there even before the merge")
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

        val ann = ReplicaId("Ann")
        val bob = ReplicaId("Bob")
        val carl = ReplicaId("Carl")

        /** What Bob's clock says while Ann's and Carl's say [SLOW]. */
        const val FAST = 5_000L
        const val SLOW = 1_000L
    }
}
