package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How much may wait for a missing frame, and who stops waiting when it is too much (#4518). Each peer has two links. It
 * brings frames on [A], and [B] has brought nothing yet. A frame here counts for [COST].
 */
class PlyLinkTableLimitTest {
    private val table = PlyLinkTable(PeerId("me"), ME, newName = { 1 }, lists = { _, _ -> true }, maxHeldBytes = 4 * COST, maxHeldInAll = 10 * COST)
    private val heard = mutableMapOf<String, List<Int>>()

    // ── one run ───────────────────────────────────────────────────────────────

    @Test
    fun aRunWaitsUntilItHoldsMoreThanItsLimit() {
        joins("bob")
        brings("bob", 2..5)
        val atTheLimit = heardFrom("bob")
        brings("bob", 6..6)
        assertAll(
            { assertEquals(emptyList(), atTheLimit) },
            { assertEquals((2..6).toList(), heardFrom("bob"), "1 is given up") },
        )
    }

    /** Only the first hole is given up. There may be another behind it. */
    @Test
    fun aRunThatIsPastItsLimitWaitsAgainAtTheNextHole() {
        joins("bob")
        brings("bob", listOf(2, 4, 5, 6, 7))
        val before = heardFrom("bob")
        takes("bob", B, 3)
        assertAll({ assertEquals(listOf(2), before) }, { assertEquals(listOf(2, 3, 4, 5, 6, 7), heardFrom("bob")) })
    }

    @Test
    fun aFrameThatIsOverTheLimitAloneIsStillWaitedWith() {
        joins("bob")
        takes("bob", A, 2, size = 100 * COST.toInt())
        val alone = heardFrom("bob")
        takes("bob", B, 1)
        assertAll({ assertEquals(emptyList(), alone) }, { assertEquals(listOf(1, 2), heardFrom("bob")) })
    }

    /** Or a sender of nothing could fill the memory. */
    @Test
    fun anEmptyFrameCountsToo() {
        joins("bob")
        val fit = (4 * COST / HeldFrames.OVERHEAD).toInt()
        for (n in 2..fit + 1) takes("bob", A, n, size = 0)
        val atTheLimit = table.heldCount
        takes("bob", A, fit + 2, size = 0)
        assertAll({ assertEquals(fit, atTheLimit) }, { assertEquals(0, table.heldCount) })
    }

    @Test
    fun aSecondCopyDoesNotCount() {
        joins("bob")
        repeat(20) { brings("bob", 2..5) }
        assertAll({ assertEquals(4 * COST, table.heldBytes) }, { assertEquals(emptyList(), heardFrom("bob")) })
    }

    // ── all runs ──────────────────────────────────────────────────────────────

    /** Three devices hold all they can. Bob holds one frame, and hears everything. */
    @Test
    fun whoeverHoldsTheMostGivesWay() {
        for (name in GREEDY + "bob") joins(name)
        brings("greedy 1", 2..5)
        brings("greedy 2", 2..5)
        brings("bob", 3..3)
        brings("greedy 3", 2..2)
        val atTheLimit = GREEDY.map(::heardFrom)
        brings("greedy 3", 3..5)
        takes("bob", B, 1)
        takes("bob", B, 2)
        assertAll(
            { assertEquals(List(3) { emptyList() }, atTheLimit) },
            { assertEquals(listOf(listOf(2, 3, 4, 5), emptyList(), emptyList()), GREEDY.map(::heardFrom)) },
            { assertEquals(listOf(1, 2, 3), heardFrom("bob")) },
        )
    }

    /** Bob's own frame is the one that is too much, and it is not he who pays. */
    @Test
    fun whoeverComesLastDoesNotPayForTheRest() {
        for (name in GREEDY + "bob") joins(name)
        brings("greedy 1", 2..5)
        brings("greedy 2", 2..5)
        brings("greedy 3", 2..3)
        brings("bob", 2..2)
        assertAll({ assertEquals(emptyList(), heardFrom("bob")) }, { assertTrue(GREEDY.any { heardFrom(it).isNotEmpty() }) })
    }

    @Test
    fun anOversizeFrameGivesWayToTheFirstThatComesAfterIt() {
        for (name in listOf("greedy", "bob")) joins(name)
        takes("greedy", A, 2, size = 100 * COST.toInt())
        val alone = heardFrom("greedy")
        brings("bob", 2..2)
        assertAll(
            { assertEquals(emptyList(), alone) },
            { assertEquals(listOf(2), heardFrom("greedy")) },
            { assertEquals(emptyList(), heardFrom("bob")) },
        )
    }

    /** Whoever holds no more than its share loses nothing, whatever the others do. And nobody gets past the limits. */
    @Test
    fun noScheduleMakesAnyonePayForAnother() {
        var gaveWay = 0
        for (seed in 0 until 3000) {
            val random = Random(seed)
            val rig = PlyLinkTableLimitTest()
            val greedy = List(1 + random.nextInt(6)) { "greedy $it" }
            for (name in (greedy + "bob").shuffled(random)) rig.joins(name)
            // Bob's [A] brings each second frame, and his [B] brings all of them, later. He never holds more than his share.
            val share = 10 * COST / (greedy.size + 1)
            val most = minOf(share / COST, 4).toInt()
            var onA = 0
            var onB = 1
            repeat(200) {
                if (random.nextInt(4) > 0) {
                    rig.takes(greedy.random(random), if (random.nextInt(5) == 0) B else A, 2 + random.nextInt(60), size = 1 + random.nextInt(3 * COST.toInt()))
                } else if ((onB..onA).count { it % 2 == 0 } < most && random.nextBoolean()) {
                    onA += 2
                    rig.takes("bob", A, onA)
                } else if (onB <= onA) {
                    rig.takes("bob", B, onB++)
                }
                assertAll(
                    { assertTrue(rig.table.heldBytes <= 10 * COST || rig.table.heldCount == 1, "seed $seed: ${rig.table.heldBytes} held") },
                    { assertEquals((1 until onB).toList(), rig.heardFrom("bob").filter { it < onB }, "seed $seed: Bob lost a frame") },
                )
            }
            for (name in greedy) {
                val all = rig.heardFrom(name)
                if (all.isNotEmpty()) gaveWay++
                assertEquals(all.sorted().distinct(), all, "seed $seed: $name, once and in order")
            }
        }
        assertTrue(gaveWay > 3000, "somebody gave way: $gaveWay")
    }

    // ── the peers ─────────────────────────────────────────────────────────────

    private fun joins(name: String) {
        names += name
        for (ply in listOf(A, B)) {
            table.update(ply, names.mapTo(mutableSetOf()) { PeerId(it) }, Wakeups()) {}
            table.hear(ply, PeerId(name), PlyFrame.Hello(PeerId(name), 1, 1, PlyFrame.NO_NAME), Wakeups())
            table.take(ply, PeerId(name), PlyFrame.Start(1, 1, ME))
        }
    }

    private val names = mutableSetOf<String>()

    private fun brings(name: String, frames: Iterable<Int>) = frames.forEach { takes(name, A, it) }

    private fun takes(name: String, ply: PlyId, n: Int, size: Int = COST.toInt() - HeldFrames.OVERHEAD) {
        table.take(ply, PeerId(name), PlyFrame.Data(n.toLong(), ME, ByteArray(size) { n.toByte() }))
        for (it in table.takeReleased()) heard[it.sender.value] = heardFrom(it.sender.value) + (it.payload.firstOrNull()?.toUByte()?.toInt() ?: 0)
    }

    private fun heardFrom(name: String) = heard[name].orEmpty()

    private companion object {
        const val ME = 7L
        const val COST = 100L
        val GREEDY = List(3) { "greedy ${it + 1}" }
    }
}
