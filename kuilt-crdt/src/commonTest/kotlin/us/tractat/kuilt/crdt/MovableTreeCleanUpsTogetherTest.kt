package us.tractat.kuilt.crdt

import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Several members clean up one tree, each when it is ready, and none of it moves a node (#4829). */
class MovableTreeCleanUpsTogetherTest {

    private val r1 = ReplicaId("r1")
    private val r2 = ReplicaId("r2")
    private val r3 = ReplicaId("r3")

    /**
     * A goes under B, which is skipped for two reasons: B is under A by r2, and also by r1, by way of C. Each
     * member could do without one of the two, and not without both.
     */
    @Test
    fun `two members do not each drop another reason why a move was skipped`() {
        val (withA, a) = MovableTree.empty<String>().addNode(r1, ts = 1L, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(r1, ts = 2L, parent = ROOT_ID, value = "B")
        val (withC, c) = withB.addNode(r1, ts = 3L, parent = ROOT_ID, value = "C")
        val byR2 = withC.move(r2, ts = 4L, node = b, newParent = a).first
        val byR1 = withC.move(r1, ts = 5L, node = c, newParent = a).first.move(r1, ts = 6L, node = b, newParent = c).first
        val skipped = byR1.piece(byR2).move(r3, ts = 7L, node = a, newParent = b).first
        val tree = byR1.move(r1, ts = 8L, node = c, newParent = ROOT_ID).first.move(r1, ts = 9L, node = b, newParent = ROOT_ID).first.piece(skipped)
        val all = VersionVector.of(mapOf(r1 to 7L, r2 to 1L, r3 to 1L))

        // One knows that the other lacks only the move of r3, and the other knows that the first may lack that of r2 too.
        val one = tree.cleanedUp(VersionVector.of(mapOf(r1 to 7L, r2 to 1L)), all)
        val other = tree.cleanedUp(VersionVector.of(mapOf(r1 to 7L)), all)

        val places = listOf(a, b, c).associateWith { ROOT_ID }
        assertAll(
            { assertEquals(places, tree.effectiveParentsForTest(), "rig: before") },
            { assertEquals(places, one.effectiveParentsForTest(), "one alone") },
            { assertEquals(places, other.effectiveParentsForTest(), "the other alone") },
            { assertEquals(places, one.piece(other).effectiveParentsForTest(), "both") },
        )
    }

    /** The row of C covers A's own move, so that one looks stable. It also covers a move of C that A has not got, and that sorts before it. */
    @Test
    fun `a member waits for a move of another that it has only heard of`() {
        val a = ReplicaId("a")
        val c = ReplicaId("c")
        val (withX, x) = MovableTree.empty<String>().addNode(a, ts = 1L, parent = ROOT_ID, value = "X")
        val (withY, y) = withX.addNode(a, ts = 2L, parent = x, value = "Y")
        val start = withY.move(a, ts = 3L, node = y, newParent = ROOT_ID).first
        val (_, onItsWay) = start.move(c, ts = 4L, node = x, newParent = y)
        val atA = start.move(a, ts = 5L, node = y, newParent = ROOT_ID).first.move(a, ts = 6L, node = y, newParent = ROOT_ID).first
        val mine = VersionVector.of(mapOf(a to 5L))
        val rowOfC = VersionVector.of(mapOf(a to 5L, c to 1L))

        assertAll(
            { assertNull(atA.compact(stableCut = mine, frontierMax = rowOfC, delivered = mine), "it lacks a move") },
            { assertNotNull(atA.piece(onItsWay).compact(stableCut = rowOfC, frontierMax = rowOfC, delivered = rowOfC), "and goes on once it has it") },
        )
    }

    @Test
    fun `a move that is not stable holds back all that sorts after it and nothing before`() {
        val (withA, a) = MovableTree.empty<String>().addNode(r1, ts = 1L, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(r1, ts = 2L, parent = ROOT_ID, value = "B")
        fun MovableTree<String>.there(by: ReplicaId, ts: Long) = move(by, ts, a, if (ts % 2 == 0L) b else ROOT_ID).first
        val tree = withB.there(r1, 3).there(r1, 4).there(r2, 5).there(r1, 6).there(r1, 7)
        val all = VersionVector.of(mapOf(r1 to 6L, r2 to 1L))

        val waiting = tree.compact(stableCut = VersionVector.of(mapOf(r1 to 6L)), frontierMax = all, delivered = all)
        val ready = tree.compact(stableCut = all, frontierMax = all, delivered = all)

        assertAll(
            { assertEquals(setOf(Dot(r1, 3L)), waiting?.second?.droppedDots) },
            { assertEquals(setOf(Dot(r1, 3L), Dot(r1, 4L), Dot(r2, 1L), Dot(r1, 5L)), ready?.second?.droppedDots) },
        )
    }

    /** So a clean-up may stop anywhere, and one that is too large for a link can be made smaller. */
    @Test
    fun `a shorter front drops a part of what a longer one drops and is right by itself`() {
        var parts = 0
        repeat(1_500) { seed ->
            val log = randomLog(Random(seed), nodes = 3 + seed % 3, moves = 20)
            val whole = droppedFrom(log)
            for (end in log.indices) {
                val part = droppedFrom(log.take(end))
                assertTrue(whole.containsAll(part), "seed $seed, $end")
                assertEquals(replayLog(log), replayLog(log.filter { it.dot !in part }), "seed $seed, $end")
                // Whoever has cleaned up that far, and goes on without having heard more, ends where the others do.
                assertEquals(whole, part + droppedFrom(log.filter { it.dot !in part }), "seed $seed, $end")
                if (part.isNotEmpty() && part != whole) parts++
            }
        }
        assertTrue(parts > 5_000, "only $parts parts")
    }

    /**
     * Two builds in one room have to let go by one rule. With two rules each could drop what the other's result rests on,
     * and both are right alone. So a released vector is never edited. Each tells this rule from others that were tried:
     * - the first, from one that looks at the end of the front only, and from the one of #4840;
     * - the second, from one that forgets a part of what holds an op;
     * - the third, from one that does not let the oldest go first;
     * - the fourth, from one that heeds no skipped op that made a node, and from one that heeds it only if it would count at once.
     */
    @Test
    fun `which moves a clean-up drops`() {
        // wire vectors: what a clean-up of a tree drops
        // Each move is a node and its new parent. The first so many make the nodes, or those with a plus.
        val vectors = listOf(
            CleanUpVector("A- BA CB DA EC BE C- AE CA EC E- BE CA BC C- AC", makers = 5, dropped = mapOf(10 to "6 9", 13 to "6 9 10", 16 to "6 8 9 10 12 13")),
            CleanUpVector("A- B- CA DC EA FD D- CF AC EE C- DA DB BD FC D- CD DA AD EE BB DB AE", makers = 6, dropped = mapOf(23 to "7 8 9 10 11 12 13 14 18 20 21")),
            CleanUpVector("A- B- CB DC E- FA FD AF DE FD DD BB CA BF EE BB D- FA AF FD EE CA AC DE AB DF", makers = 6, dropped = mapOf(26 to "7 8 9 10 11 12 13 15 16 18 19 21 23")),
            CleanUpVector("DC AD A- +CA B- +AD D- BD +DC AB A- +BA", dropped = mapOf(12 to "2 7 8 10")),
        )
        // end of wire vectors
        assertAll(*vectors.map { { check(it) } }.toTypedArray())
    }

    /** [dropped] is by how far the front goes, each op by its place. */
    private class CleanUpVector(moves: String, val makers: Int = 0, val dropped: Map<Int, String>) {
        val moves = moves.split(" ")
    }

    private fun check(vector: CleanUpVector) {
        val isMaker = vector.moves.mapIndexed { n, move -> n < vector.makers || move[0] == '+' }
        // The time of each op is its place, so the id of a node is known before it is made.
        val names = vector.moves.indices.filter { isMaker[it] }.associate { n -> vector.moves[n].takeLast(2)[0].let { it to "$it:${r1.value}:${n + 1}" } } + ('-' to ROOT_ID)
        val tree = vector.moves.foldIndexed(MovableTree.empty<String>()) { n, tree, move ->
            val (node, parent) = move.takeLast(2).toList()
            if (!isMaker[n]) tree.move(r1, node = names.getValue(node), newParent = names.getValue(parent)).first
            else tree.addNode(r1, parent = names.getValue(parent), value = "$node").also { assertEquals(names[node], it.nodeId) }.tree
        }
        fun Set<Dot>.places() = map { it.seq }.sorted().joinToString(" ")
        val all = VersionVector.of(mapOf(r1 to vector.moves.size.toLong()))
        assertAll(
            { assertEquals(vector.dropped, vector.dropped.mapValues { (end, _) ->
                tree.compact(VersionVector.of(mapOf(r1 to end.toLong())), all, all)?.second?.droppedDots.orEmpty().places()
            }) },
            { assertEquals(vector.dropped, vector.dropped.mapValues { (end, _) -> // the last op of the front stays
                tree.logForTest().take(end).let { front -> droppedByTheRule(front) - front.last().dot }.places()
            }, "the rule in its plain form") },
        )
    }

    /** A link that carries little gets a clean-up in parts, and any part may be the last one that arrives. */
    @Test
    fun `the first moves that go can go by themselves`() {
        var parts = 0
        repeat(1_500) { seed ->
            val log = randomLog(Random(seed), nodes = 3 + seed % 3, moves = 20)
            val whole = droppedFrom(log).toList()
            for (size in 1 until whole.size) {
                val rest = whole.take(size).toSet().let { part -> log.filter { it.dot !in part } }
                assertEquals(replayLog(log), replayLog(rest), "seed $seed, $size of ${whole.size}")
                assertEquals(whole.toSet(), whole.take(size).toSet() + droppedFrom(rest), "seed $seed, $size of ${whole.size}, and the others go later")
                parts++
            }
        }
        assertTrue(parts > 10_000, "only $parts parts")
    }

    @Test
    fun `it stops after so many steps and goes on from there`() {
        val log = randomLog(Random(1), nodes = 40, moves = 2_000)
        val whole = droppedFrom(log)
        var left = log
        var rounds = 0
        while (true) {
            val dropped = MoveLogCleanUp(left).run(maxSteps = 5_000)
            if (dropped.isEmpty()) break
            left = left.filter { it.dot !in dropped }
            rounds++
        }
        assertAll(
            { assertTrue(rounds > 5, "only $rounds rounds") },
            { assertEquals(log.filter { it.dot !in whole }.map { it.dot }, left.map { it.dot }) },
        )
    }

    /** The last op of the front stays. If it is a move of the root and nothing else had gone, there would seem to be nothing to do. */
    @Test
    fun `a move of the root does not end a clean-up before another move has gone`() {
        val (withA, a) = MovableTree.empty<String>().addNode(r1, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(r1, parent = a, value = "B")
        // The first two moves of A replace none that can go, and take steps.
        val tree = listOf(a, a, b, b, ROOT_ID).fold(withB) { tree, node -> tree.move(r1, node = node, newParent = ROOT_ID).first }
        val all = VersionVector.of(mapOf(r1 to 7L))
        val gone = MoveLogCleanUp(tree.logForTest()).run(maxSteps = 0)
        assertAll(
            { assertEquals(Dot(r1, 7L), tree.logForTest().last().dot, "rig: the move of the root is the last") },
            { assertTrue((gone - Dot(r1, 7L)).isNotEmpty(), "dropped only $gone") },
            { assertEquals(setOf(Dot(r1, 3L), Dot(r1, 5L)), tree.compact(all, all, all)?.second?.droppedDots, "without a limit") },
        )
    }

    /**
     * Rooms of three or four that write, hear each other in any order between authors, and clean up at what they know
     * of the others, some of it in parts. In half of them the members do not agree on who is here. Then a node can end elsewhere, as with a
     * phone that left, but all copies stay equal.
     */
    @Test
    fun `no node moves in a random room and all copies agree`() {
        var cleanUps = 0
        repeat(12_000) { seed ->
            val room = Room(Random(seed), agree = seed % 2 == 0)
            room.run(steps = 80)
            cleanUps += room.cleanUps
            assertEquals(1, room.trees.toSet().size, "seed $seed: one state")
            assertEquals(1, room.trees.map { it.effectiveParentsForTest() }.toSet().size, "seed $seed: one tree")
            assertTrue(room.trees[0].let { tree -> room.nodes.all(tree::hasPathToRoot) }, "seed $seed: every node hangs from the root")
            if (room.agree) assertEquals(room.never.effectiveParentsForTest(), room.trees[0].effectiveParentsForTest(), "seed $seed")
        }
        assertTrue(cleanUps > 3_000, "only $cleanUps clean-ups")
    }

    private class Room(private val random: Random, val agree: Boolean) {
        private val members = 3 + random.nextInt(2)
        private val ids = List(members) { ReplicaId("m$it") }
        val trees = MutableList(members) { MovableTree.empty<String>() }

        /** The tree of somebody who hears all and never hears of a clean-up. */
        var never = MovableTree.empty<String>()
            private set
        val nodes = mutableListOf<String>()
        var cleanUps = 0
            private set

        private val sent = List(members) { mutableListOf<MovableTree<String>>() }
        private val heard = List(members) { IntArray(members) }
        private val rows = List(members) { mutableListOf(VersionVector.EMPTY) }
        private val rowSeen = List(members) { IntArray(members) }
        private val isHere = List(members) { BooleanArray(members) { true } }
        private val stable = MutableList(members) { VersionVector.EMPTY }

        fun run(steps: Int) {
            repeat(3 + random.nextInt(3)) { n ->
                val added = trees[0].addNode(ids[0], n + 1L, (nodes + ROOT_ID).random(random), "$n")
                nodes += added.nodeId
                write(0, added.patch.delta)
            }
            for (to in 1 until members) while (hear(to, from = 0)) Unit
            repeat(steps) { step() }
            for (to in 0 until members) for (from in 0 until members) while (hear(to, from)) Unit
        }

        private fun step() {
            val at = random.nextInt(members)
            val other = (at + 1 + random.nextInt(members - 1)) % members
            when (random.nextInt(20)) {
                in 0..3 -> {
                    val late = trees[at].logForTest().last().ts + 1
                    write(at, trees[at].move(ids[at], late, nodes.random(random), (nodes + ROOT_ID).random(random)).second.delta)
                }
                in 4..10 -> repeat(1 + random.nextInt(3)) { hear(at, other) }
                in 11..15 -> rowSeen[at][other] = random.nextInt(rowSeen[at][other], rows[other].size)
                in 16..18 -> cleanUp(at)
                else -> if (!agree) isHere[at][other] = !isHere[at][other]
            }
        }

        private fun write(at: Int, delta: MovableTree<String>) {
            never = never.piece(delta)
            send(at, delta)
        }

        private fun send(at: Int, delta: MovableTree<String>) {
            sent[at] += delta
            hear(at, at)
        }

        private fun hear(at: Int, from: Int): Boolean {
            val delta = sent[from].getOrNull(heard[at][from]) ?: return false
            heard[at][from]++
            trees[at] = trees[at].piece(delta)
            rows[at] += VersionVector.contiguous(trees[at].causalDots(), VersionVector.EMPTY)
            return true
        }

        private fun cleanUp(at: Int) {
            val mine = rows[at].last()
            val all = (0 until members).filter { it != at && isHere[at][it] }.map { rows[it][rowSeen[at][it]] } + mine
            stable[at] = stable[at].ceilWith(all.reduce(VersionVector::floorWith))
            val (_, cleanUp) = trees[at].compact(stable[at], all.reduce(VersionVector::ceilWith), mine) ?: return
            cleanUps++
            // Sometimes in parts, and sometimes the rest never follows.
            val parts = cleanUp.droppedDots.chunked(if (random.nextBoolean()) cleanUp.droppedDots.size else 1 + random.nextInt(3))
            parts.take(1 + random.nextInt(parts.size)).forEach { send(at, MovableTree.empty<String>().applyCompact(MoveTreeCompact(it.toSet()))) }
        }
    }

    private fun droppedFrom(front: List<MoveOp<String>>): Set<Dot> = MoveLogCleanUp(front).run(maxSteps = Long.MAX_VALUE)

    private fun randomLog(random: Random, nodes: Int, moves: Int): List<MoveOp<String>> {
        var tree = MovableTree.empty<String>()
        val ids = mutableListOf<String>()
        repeat(nodes) { n -> tree.addNode(r1, n + 1L, (ids + ROOT_ID).random(random), "$n").let { tree = it.tree; ids += it.nodeId } }
        repeat(moves) { n -> tree = tree.move(listOf(r1, r2, r3).random(random), nodes + n + 1L, ids.random(random), (ids + ROOT_ID).random(random)).first }
        return tree.logForTest()
    }

    private fun MovableTree<String>.cleanedUp(stableCut: VersionVector, delivered: VersionVector): MovableTree<String> =
        compact(stableCut, frontierMax = delivered, delivered = delivered)?.first ?: this
}
