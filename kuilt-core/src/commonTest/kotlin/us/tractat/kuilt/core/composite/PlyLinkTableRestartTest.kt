package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The counterexample that the TLA+ model beside `composite-order.md` gives for `noRunInData othersBRestart Once`, played on
 * the real tables.
 *
 * Bob's phone answers on [A] and restarts, and Ann reads that answer afterwards. She counts for his dead run there, and for
 * his new run on [B]. She has also sent to somebody else, so the two counts give one call two numbers.
 */
class PlyLinkTableRestartTest {
    private val wakes = Wakeups()

    @Test
    fun aDeviceThatRestartsHearsOneCallOnce() {
        val ann = End("ann", run = 1)
        val before = End("bob", run = 2)
        val bob = End("bob", run = 3)
        val carol = End("carol", run = 4)
        for ((one, other) in listOf(ann to before, before to ann)) one.lists(A, other)
        before.reads(A, ann, ann.gives(A, before))
        val lateAnswer = before.gives(A, ann)
        ann.reads(A, bob, lateAnswer)
        bob.lists(A, ann)
        bob.reads(A, ann, ann.gives(A, bob))

        meet(ann, carol, ELSEWHERE)
        ann.sends(1, carol)
        ann.gives(ELSEWHERE, carol)
        val unread = meet(ann, bob, B)

        val numbers = ann.sends(7, bob)
        bob.reads(A, ann, ann.gives(A, bob))
        bob.reads(B, ann, unread + ann.gives(B, bob))
        assertAll(
            { assertEquals(2, numbers.distinct().size, "the call has two numbers, or this shows nothing: $numbers") },
            { assertEquals(listOf(7), bob.heard) },
        )
    }

    /** @return what [other] has not read yet: all but the hellos. */
    private fun meet(one: End, other: End, ply: PlyId): List<PlyFrame> {
        one.lists(ply, other)
        other.lists(ply, one)
        return List(3) {
            val (hellos, rest) = one.gives(ply, other).partition { it is PlyFrame.Hello }
            other.reads(ply, one, hellos)
            one.reads(ply, other, other.gives(ply, one))
            rest
        }.flatten()
    }

    private inner class End(name: String, run: Long) {
        val id = PeerId(name)
        val radio = PeerId("$name's radio")
        val heard = mutableListOf<Int>()
        private var names = run * 1000
        private val table = PlyLinkTable(id, run, { ++names }, { _, _ -> true })

        fun lists(ply: PlyId, other: End) = table.update(ply, setOf(other.radio), wakes) {}

        /** All that waits on the link to [other], as the ply takes it. */
        fun gives(ply: PlyId, other: End): List<PlyFrame> {
            val link = table.links(ply).single { it.transportId == other.radio }
            return generateSequence { link.next(wakes)?.also { link.finished(takenByPly = true, wakes) } }.map(PlyFrame::decode).toList()
        }

        fun reads(ply: PlyId, from: End, frames: List<PlyFrame>) {
            for (frame in frames) when (frame) {
                is PlyFrame.Hello -> table.hear(ply, from.radio, frame, wakes)
                is PlyFrame.Numbered -> table.take(ply, from.radio, frame)
            }
            heard += table.takeReleased().map { it.payload.last().toInt() }
        }

        /** @return the number of each copy. */
        fun sends(n: Int, to: End): List<Long> = table.send(frame(n), to.id, SendCall(), wakes).map { it.second.number }
    }

    private companion object {
        val ELSEWHERE = PlyId("elsewhere")
    }
}
