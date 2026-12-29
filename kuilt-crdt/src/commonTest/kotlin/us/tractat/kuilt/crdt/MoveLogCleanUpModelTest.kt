package us.tractat.kuilt.crdt

import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [MoveLogCleanUp] against its rule in the slowest and plainest form ([droppedByTheRule]), also for logs that move a node
 * before the op that makes it. An app gets one by guessing an id, or from two nodes whose ids are the same.
 */
class MoveLogCleanUpModelTest {

    private val writers = List(4) { ReplicaId("r$it") }

    /** N is moved before it is made. So the op that makes it can be skipped, and it stays in the log. */
    @Test
    fun `a clean-up does not wake a skipped op that made a node`() {
        val r0 = writers[0]
        val n = "N:r0:4"
        val (withP, p) = MovableTree.empty<String>().addNode(r0, parent = ROOT_ID, value = "P")
        val made = withP.move(r0, node = n, newParent = ROOT_ID).first.move(r0, node = p, newParent = n).first.addNode(r0, parent = p, value = "N")
        val tree = made.tree.move(r0, node = p, newParent = ROOT_ID).first.move(r0, node = p, newParent = ROOT_ID).first
        val all = VersionVector.contiguous(tree.causalDots(), VersionVector.EMPTY)

        val (after, op) = checkNotNull(tree.compact(all, all, all))

        val places = mapOf(p to ROOT_ID, n to ROOT_ID)
        assertAll(
            { assertEquals(n, made.nodeId, "rig: the id was guessed right") },
            { assertEquals(places, tree.effectiveParentsForTest(), "rig: before") },
            { assertEquals(places, after.effectiveParentsForTest(), "here") },
            { assertEquals(places, replayLog(after.logForTest()), "after a restart") },
            { assertEquals(places, tree.piece(MovableTree.empty<String>().applyCompact(op)).effectiveParentsForTest(), "at a peer") },
        )
    }

    @Test
    fun `it drops what the rule drops and no node moves`() {
        var held = 0
        repeat(6_000) { seed ->
            val random = Random(seed)
            val log = randomLog(random, moveBeforeMaking = seed % 3 != 0)
            val whole = dropped(log)
            assertEquals(droppedByTheRule(log), whole, "seed $seed")
            assertEquals(replayLog(log), replayLog(log.filter { it.dot !in whole }), "seed $seed")
            if (whole != droppedByTheRule(log, heedSkippedMakers = false)) held++

            val part = dropped(log.take(random.nextInt(log.size + 1)))
            assertTrue(whole.containsAll(part), "seed $seed")
            assertEquals(replayLog(log), replayLog(log.filter { it.dot !in part }), "seed $seed")
            assertEquals(whole, part + dropped(log.filter { it.dot !in part }), "seed $seed")
        }
        assertTrue(held > 100, "rig: only $held logs in which a skipped op that made a node holds another")
    }

    private fun dropped(front: List<MoveOp<String>>): Set<Dot> = MoveLogCleanUp(front).run(maxSteps = Long.MAX_VALUE)

    /** In log order, with equal times. With [moveBeforeMaking] also moves of the root, and nodes made late or twice. */
    private fun randomLog(random: Random, moveBeforeMaking: Boolean): List<MoveOp<String>> {
        val seqs = LongArray(writers.size)
        val names = List(3 + random.nextInt(3)) { "n$it" }
        val log = mutableListOf<MoveOp<String>>()
        fun add(ts: Int, by: Int, node: String, parent: String, value: String?) {
            log += MoveOp(ts.toLong(), writers[by], node, parent, value, ++seqs[by])
        }
        if (!moveBeforeMaking || random.nextBoolean()) {
            names.forEachIndexed { n, name -> add(ts = n, by = random.nextInt(4), name, (names.take(n) + ROOT_ID).random(random), name) }
        }
        repeat(8 + random.nextInt(16)) { n ->
            val together = if (random.nextInt(3) == 0) 1 + random.nextInt(3) else 1
            writers.indices.shuffled(random).take(together).sorted().forEach { by ->
                val node = if (moveBeforeMaking && random.nextInt(15) == 0) ROOT_ID else names.random(random)
                val value = if (moveBeforeMaking && random.nextInt(8) == 0) "late" else null
                add(ts = names.size + n, by, node, (names + ROOT_ID).random(random), value)
            }
        }
        return log
    }
}

/**
 * The rule of [MoveLogCleanUp], step by step and with no notes: after each op of the [front], the oldest op that can go
 * goes, until none can. [heedSkippedMakers] is off to show what the last condition is for.
 */
internal fun droppedByTheRule(front: List<MoveOp<String>>, heedSkippedMakers: Boolean = true): Set<Dot> {
    val kept = mutableListOf<MoveOp<String>>()
    val gone = mutableSetOf<Dot>()
    for (op in front) {
        kept += op
        while (true) {
            val next = kept.firstOrNull { canGo(it, kept, heedSkippedMakers) } ?: break
            kept -= next
            gone += next.dot
        }
    }
    return gone
}

private fun canGo(op: MoveOp<String>, kept: List<MoveOp<String>>, heedSkippedMakers: Boolean): Boolean {
    if (op.node == ROOT_ID) return true
    if (op.value != null) return false
    val counts = applied(kept)
    if (op.dot !in counts) return true
    val later = kept.drop(kept.indexOf(op) + 1)
    val replacedBy = later.indexOfFirst { it.node == op.node && it.dot in counts }
    if (replacedBy < 0) return false
    val between = later.take(replacedBy)
    if (heedSkippedMakers && between.any { it.value != null && it.dot !in counts }) return false
    val without = applied(kept - op)
    return between.filter { it.dot in counts }.all { it.dot in without }
}

/** The ops that [replayLog] applies. */
private fun applied(log: List<MoveOp<String>>): Set<Dot> {
    val parents = mutableMapOf<String, String>()
    return log.filter { op ->
        val counts = op.node != ROOT_ID && generateSequence(op.newParent) { parents[it] }.none { it == op.node }
        if (counts) parents[op.node] = op.newParent
        counts
    }.mapTo(mutableSetOf()) { it.dot }
}
