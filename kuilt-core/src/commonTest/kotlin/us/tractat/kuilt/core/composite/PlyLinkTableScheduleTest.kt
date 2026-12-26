package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two real [PlyLinkTable]s on two plies, driven by random schedules. The moves are those of the TLA+ model beside
 * `composite-order.md`, and so is what must hold. A failure names its seed.
 *
 * It goes past the model in two ways. Data goes both ways at once. And what an end had queued when a link broke may still go
 * out on the link that replaces it, if that end never saw the change. The far end may have given such a frame up by then,
 * as it may any frame that was on a link when it broke. So it need not be heard, but the rest must still hold.
 */
class PlyLinkTableScheduleTest {
    @Test
    fun noScheduleLosesRepeatsReordersOrHoldsBackAFrame() {
        val seen = Seen()
        for (seed in 0 until SEEDS) Schedule(seed, seen).run()
        // Otherwise the schedules never went where the rules matter.
        assertAll(
            { assertTrue(seen.givenUp > 0, "a frame was given up: $seen") },
            { assertTrue(seen.restarts > 0, "an end restarted: $seen") },
            { assertTrue(seen.unevenSwaps > 0, "one end alone saw a link replaced: $seen") },
            { assertTrue(seen.dropped > 0, "a count was dropped: $seen") },
            { assertTrue(seen.heard > 3 * SEEDS, "much was heard: $seen") },
        )
    }

    private data class Seen(var heard: Int = 0, var givenUp: Int = 0, var restarts: Int = 0, var unevenSwaps: Int = 0, var dropped: Int = 0, var unseenReturns: Int = 0)

    /** One life of a composite. */
    private class End(val id: PeerId, val run: Long, listsNow: (PlyId) -> Boolean, maxHeard: Int) {
        private var names = run * 1000
        val table = PlyLinkTable(id, run, { ++names }, { ply, _ -> listsNow(ply) }, maxHeard)
        val heard = mutableListOf<Int>()

        /** What was read here, and was meant for this run. */
        val owed = mutableSetOf<Int>()

        fun link(ply: PlyId, peer: PeerId) = table.links(ply).singleOrNull { it.transportId == peer }

        fun collect() {
            heard += table.takeReleased().map { it.payload.last().toInt() }
        }
    }

    private class Side(val name: String) {
        val up = mutableMapOf(A to false, B to false)

        /** What is on its way or delivered, and not read yet. */
        val inbox = mapOf(A to ArrayDeque<ByteArray>(), B to ArrayDeque())
        lateinit var end: End
        var lives = 0
        val transportId = PeerId("$name's radio")

        /** Every call, and the runs it was meant for. */
        val calls = mutableListOf<Set<Long>>()

        /** The life that made each call. */
        val madeBy = mutableListOf<Long>()

        /** Which of a ply's links each call was queued on. */
        val madeOn = mutableListOf<Map<PlyId, Int>>()
        val copies = mutableListOf<Pair<PlyLink, PlyLink.Copy>>()
    }

    private class Schedule(private val seed: Int, private val seen: Seen) {
        private val random = Random(seed)
        private val left = Side("left")
        private val right = Side("right")
        private var runs = 0L

        /** How many times each ply has joined the two. */
        private val joins = mutableMapOf(A to 0, B to 0)

        /** Calls that may be given up: they came by a later link than they were queued on, or on one that was never seen. */
        private val late = mutableMapOf(left to mutableSetOf<Int>(), right to mutableSetOf())

        private val unseenReturn = mutableSetOf<Side>()

        /** The left end also sends to others, which raises where its next count begins. Then the right one only listens. */
        private val strangers = seed % 4 < 2

        /** And so many of them come and go that it forgets the right one. */
        private val forgetful = seed % 4 == 0
        private var stranger = 0

        init {
            for (side in listOf(left, right)) start(side)
        }

        private fun start(side: Side) {
            side.lives++
            side.end = End(PeerId(side.name), ++runs, { side.up.getValue(it) }, if (forgetful && side === left) 3 else PlyLinkTable.MAX_HEARD)
        }

        private fun other(side: Side) = if (side === left) right else left

        private fun joined(ply: PlyId) = left.up.getValue(ply) && right.up.getValue(ply)

        private fun sees(side: Side, ply: PlyId) = side.end.link(ply, other(side).transportId) != null

        fun run() {
            for (ply in listOf(A, B)) if (random.nextInt(4) > 0) up(ply)
            repeat(STEPS) { step() }
            settle()
            for (side in unseenReturn.filter { it.end.table.heldCount > 0 }) {
                seen.unseenReturns++
                if (listOf(A, B).none(::joined)) {
                    up(A)
                    settle()
                }
                send(other(side), last = true)
                settle()
            }
            // Only what a life that has ended sent may still wait: it has no next frame.
            val stuck = listOf(left, right).filter { side ->
                val table = side.end.table
                table.heldFrom(other(side).end.run) > 0 || (side !in unseenReturn && table.heldCount > 0)
            }.map { it.name }
            val idle = listOf(left, right).flatMap { side -> listOf(A, B).filter { joined(it) && side.end.link(it, other(side).transportId)?.far == null } }
            assertAll(
                { assertEquals(emptyList(), stuck, "seed $seed: held for ever") },
                { assertEquals(emptyList(), idle, "seed $seed: links that never came up") },
                { check(left) },
                { check(right) },
            )
        }

        private fun step() {
            val side = if (random.nextBoolean()) left else right
            val ply = if (random.nextBoolean()) A else B
            when (random.nextInt(100)) {
                in 0..34 -> read(side, ply)
                in 35..69 -> write(side, ply, taken = random.nextInt(12) > 0)
                in 70..79 -> see(side, ply)
                in 80..88 -> send(side)
                89 -> down(side, ply)
                in 90..93 -> up(ply)
                in 94..95 -> withdraw(side)
                96 -> if (random.nextInt(if (forgetful) 8 else 2) == 0) restart(side)
                97 -> side.end.link(ply, other(side).transportId)?.ask(Wakeups())
                else -> if (strangers) strangerCalls()
            }
        }

        // ── the plies ─────────────────────────────────────────────────────────

        private fun cut(inbox: ArrayDeque<ByteArray>) = repeat(random.nextInt(inbox.size + 1)) { inbox.removeLast() }

        private fun down(side: Side, ply: PlyId) {
            if (!side.up.getValue(ply)) return
            side.up[ply] = false
            for (it in listOf(left, right)) cut(it.inbox.getValue(ply))
            // The peer came back and has left again, and this end had not heard of either. What came may be given up, and what
            // it holds back for that link waits for the next frame.
            if (!sees(side, ply)) {
                late.getValue(side) += side.inbox.getValue(ply).mapNotNull(::callIn)
                unseenReturn += side
            }
        }

        private fun callIn(bytes: ByteArray) = (PlyFrame.decode(bytes) as? PlyFrame.Data)?.payload?.last()?.toInt()

        /** A new link, also when one end has not noticed that the old one has gone. */
        private fun up(ply: PlyId) {
            val (l, r) = sees(left, ply) to sees(right, ply)
            if (joined(ply) || (l && r)) return
            if (l != r) seen.unevenSwaps++
            joins[ply] = joins.getValue(ply) + 1
            for (side in listOf(left, right)) {
                cut(side.inbox.getValue(ply))
                side.up[ply] = true
            }
        }

        /** An end learns whom its ply lists, and that a link has gone only once it has read what the link brought. */
        private fun see(side: Side, ply: PlyId) {
            val up = side.up.getValue(ply)
            if (!up && side.inbox.getValue(ply).isNotEmpty()) return
            side.end.table.update(ply, if (up) setOf(other(side).transportId) else emptySet(), Wakeups()) {}
            side.end.collect()
        }

        private fun write(side: Side, ply: PlyId, taken: Boolean) {
            val link = side.end.link(ply, other(side).transportId) ?: return
            val bytes = link.next(Wakeups()) ?: return
            val there = joined(ply)
            // A ply may take a frame for a link that is dead already.
            link.finished(taken, Wakeups())
            if (!taken || !there) return
            other(side).inbox.getValue(ply).addLast(bytes)
            val call = callIn(bytes) ?: return
            if (side.madeOn[call][ply] != joins[ply]) late.getValue(other(side)) += call
        }

        private fun read(side: Side, ply: PlyId) {
            val from = other(side)
            val bytes = side.inbox.getValue(ply).removeFirstOrNull() ?: return
            when (val frame = PlyFrame.decode(bytes)) {
                is PlyFrame.Hello -> side.end.table.hear(ply, from.transportId, frame, Wakeups())
                is PlyFrame.Numbered -> {
                    side.end.table.take(ply, from.transportId, frame)
                    if (frame is PlyFrame.Data) {
                        val call = frame.payload.last().toInt()
                        if (from.calls[call] == setOf(side.end.run)) side.end.owed += call
                    }
                }
            }
            side.end.collect()
        }

        // ── the ends ──────────────────────────────────────────────────────────

        private fun send(side: Side, last: Boolean = false) {
            if (!last && (side.calls.size >= MOST_CALLS || (strangers && side === right))) return
            val copies = side.end.table.send(frame(side.calls.size), other(side).end.id, SendCall(), Wakeups()).ifEmpty { return }
            side.calls += copies.mapTo(mutableSetOf()) { it.second.far }
            side.madeBy += side.end.run
            side.madeOn += joins.toMap()
            side.copies += copies
        }

        private fun withdraw(side: Side) {
            val (link, copy) = side.copies.randomOrNull(random) ?: return
            link.withdraw(copy, Wakeups())
        }

        private fun restart(side: Side) {
            seen.restarts++
            check(side)
            for (ply in listOf(A, B)) {
                down(side, ply)
                side.inbox.getValue(ply).clear()
            }
            // A new life numbers its calls on from the last, so that the test can tell them apart.
            side.copies.clear()
            start(side)
        }

        private fun strangerCalls() {
            val table = left.end.table
            val runsBefore = table.knownRuns
            val peer = PeerId("stranger ${++stranger}")
            table.update(ELSEWHERE, setOf(peer), Wakeups()) {}
            val name = table.links(ELSEWHERE).single().name
            table.hear(ELSEWHERE, peer, PlyFrame.Hello(peer, 1, 1, name), Wakeups())
            table.send(frame(0), peer, SendCall(), Wakeups())
            table.update(ELSEWHERE, emptySet(), Wakeups()) {}
            if (table.knownRuns <= runsBefore) seen.dropped++
            left.end.collect()
        }

        /** Both ends learn all there is, a dead link included, and everything that can arrive does. */
        private fun settle() {
            for (ply in listOf(A, B)) if (!joined(ply)) for (side in listOf(left, right)) down(side, ply)
            repeat(MOST_ROUNDS) {
                for (side in listOf(left, right)) for (ply in listOf(A, B)) {
                    while (side.inbox.getValue(ply).isNotEmpty()) read(side, ply)
                    see(side, ply)
                    side.end.link(ply, other(side).transportId)?.let { if (it.far == null) it.ask(Wakeups()) else it.retry(Wakeups()) }
                    repeat(MOST_CALLS + MOST_ROUNDS) { write(side, ply, taken = true) }
                }
            }
        }

        private fun check(side: Side) {
            val heard = side.end.heard
            seen.heard += heard.size
            seen.givenUp += (0..(heard.maxOrNull() ?: 0)).count { it !in heard }
            // What one life sent and still waits holds up nothing of another's.
            val missing = (side.end.owed - heard.toSet() - late.getValue(side)).filter { side.end.table.heldFrom(other(side).madeBy[it]) == 0 }
            assertAll(
                { assertEquals(heard.distinct(), heard, "seed $seed: ${side.name} heard a frame twice") },
                {
                    for ((run, calls) in heard.groupBy { other(side).madeBy[it] }) {
                        assertEquals(calls.sorted(), calls, "seed $seed: ${side.name} heard run $run out of order")
                    }
                },
                { assertEquals(emptyList(), missing, "seed $seed: ${side.name} read these and dropped them") },
            )
        }
    }

    private companion object {
        val ELSEWHERE = PlyId("elsewhere")
        const val SEEDS = 12000
        const val STEPS = 300

        /** Fewer than [PlyLinkTable.MAX_HELD], past which a frame is dropped by design. */
        const val MOST_CALLS = PlyLinkTable.MAX_HELD - 1
        const val MOST_ROUNDS = 8
    }
}
