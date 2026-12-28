@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A peer's state that this build reads and then cannot merge, as a filter of another size. It counts
 * as one that cannot be read: nothing of it is taken or acked, and the replica goes on (#4572). There
 * is one case for each place where a peer's state is merged.
 */
class UnmergeableStateTest {

    private val self = PeerId("self")
    private val peer = PeerId("peer")
    private val other = PeerId("other")
    private val codec = QuiltCodec(Entries.Serializer())

    /** One replica that throws [failure] when it merges a [BAD] note, and what it was sent. */
    private inner class Rig(private val test: TestScope, scope: CoroutineScope, failure: (String) -> Throwable) {
        private val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer, other))
        private val build = Entries.build(Entries.Rules(failure = { note -> failure(note).takeIf { note == BAD } }))
        val quilter = Quilter(
            replica = ReplicaId(self.value),
            seam = seam,
            initial = build.initial,
            stateSerializer = build.serializer,
            scope = scope,
            config = QuilterConfig(antiEntropyInterval = 60.minutes, expectVirtualTime = true),
            clock = virtualClock(test.backgroundScope),
            random = Random(1),
        )
        val notes get() = quilter.state.value.notes.values.toSet()

        /** Every ack sent to [peer] for its own deltas. */
        val acked get() = seam.directed.filter { it.first == peer }.map { codec.decode(it.second) }
            .filterIsInstance<QuiltMessage.Ack>().map { it.seq }.toSet()

        /** How often [peer] was asked for deltas again. */
        val asked get() = seam.directed.filter { it.first == peer }.count { codec.decode(it.second) is QuiltMessage.Resend }

        suspend fun hears(from: PeerId, message: QuiltMessage) {
            seam.deliver(from, codec.encode(message))
            test.testScheduler.runCurrent()
        }
    }

    private fun state(vararg notes: Pair<Long, String>, author: PeerId = peer): ByteArray =
        codec.encodeState(Entries.build().initial.with(notes.associate { (seq, note) -> Dot(ReplicaId(author.value), seq) to note }))

    private fun delta(seq: Long, note: String, author: PeerId = peer) =
        QuiltMessage.Delta(ReplicaId(author.value), seq, state(seq to note, author = author))

    private class Case(val frames: List<QuiltMessage>, val taken: Set<String>, val acked: Set<Long>, val takesLater: Boolean = false)

    private val cases = mapOf(
        "a delta" to Case(listOf(delta(1, BAD)), taken = emptySet(), acked = emptySet()),
        "a delta that waited for the one before it" to Case(listOf(delta(2, BAD), delta(1, "one")), taken = setOf("one"), acked = setOf(1L)),
        // Its number was used before, so the cursor is past it and the next one follows on.
        "a delta of a new numbering" to Case(listOf(delta(1, "one"), delta(1, BAD)), taken = setOf("one"), acked = setOf(1L), takesLater = true),
        "a whole state" to Case(listOf(QuiltMessage.FullState(ReplicaId(peer.value), state(1L to BAD), upThrough = 1L)), emptySet(), emptySet()),
        "a reply" to Case(listOf(QuiltMessage.StateReply(ReplicaId(peer.value), state(1L to BAD), upThrough = 1L)), emptySet(), emptySet()),
    )

    @Test
    fun aStateThatCannotBeMergedIsNeitherTakenNorAckedAndTheReplicaGoesOn() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val results = cases.map { (name, case) ->
            val rig = Rig(this, backgroundScope) { IllegalArgumentException("cannot merge $it") }
            case.frames.forEach { rig.hears(peer, it) }
            val before = rig.notes
            val acked = rig.acked
            rig.hears(peer, delta(3, "a later one"))
            rig.hears(peer, delta(2, "the next"))
            rig.hears(other, delta(1, "from another", author = other))
            Result(name, case, before, acked, rig.notes)
        }

        assertAll(
            *results.flatMap { result ->
                listOf(
                    { assertEquals(result.case.taken, result.before, "${result.name}: what was taken") },
                    { assertEquals(result.case.acked, result.acked, "${result.name}: what was acked") },
                    { assertTrue("from another" in result.after, "${result.name}: the replica goes on") },
                    { assertEquals(result.case.takesLater, "a later one" in result.after, "${result.name}: its author's later ones") },
                )
            }.toTypedArray(),
        )
    }

    private class Result(val name: String, val case: Case, val before: Set<String>, val acked: Set<Long>, val after: Set<String>)

    /**
     * The author started again under the same name while we waited for a delta of its earlier
     * numbering. That delta never comes, and each time we ask we would get the whole state again.
     */
    @Test
    fun aGapInANumberingThatHasEndedIsNotAskedAboutForEver() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun asksAfter(upThrough: Long): Int {
            val rig = Rig(this, backgroundScope) { IllegalArgumentException("cannot merge $it") }
            rig.hears(peer, delta(1, "one"))
            rig.hears(peer, delta(2, "two"))
            rig.hears(peer, delta(5, "five"))
            rig.hears(peer, QuiltMessage.FullState(ReplicaId(peer.value), state(1L to BAD), upThrough = upThrough))
            val before = rig.asked
            testScheduler.advanceTimeBy(10.minutes)
            testScheduler.runCurrent()
            return rig.asked - before
        }

        val whenEnded = asksAfter(upThrough = 1L)
        val whenReal = asksAfter(upThrough = 5L)

        assertAll(
            { assertEquals(0, whenEnded, "the author has not got as far as the gap") },
            { assertTrue(whenReal >= 10, "rig: a gap that is real is asked about until it closes") },
        )
    }

    /** The whole state that came says nothing about our Resend. The deltas are still on their way, and are taken. */
    @Test
    fun deltasThatComeAfterAWholeStateThatCannotBeMergedAreStillTaken() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig(this, backgroundScope) { IllegalArgumentException("cannot merge $it") }
        rig.hears(peer, delta(2, "two")) // and asks for the first
        rig.hears(peer, QuiltMessage.FullState(ReplicaId(peer.value), state(3L to BAD), upThrough = 3L))
        rig.hears(peer, delta(1, "one"))
        rig.hears(peer, delta(2, "two"))

        assertAll(
            { assertEquals(setOf("one", "two"), rig.notes) },
            { assertEquals(2L, rig.acked.max()) },
        )
    }

    /** An [Error] is no fault of the peer's state, and a cancellation is an order to stop. Neither is hidden. */
    @Test
    fun anErrorOrACancellationWhileMergingIsNotHidden() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        class Broken : Error("broken")

        suspend fun endsWith(failure: Throwable): Pair<Throwable?, Boolean> {
            var escaped: Throwable? = null
            val job = SupervisorJob(backgroundScope.coroutineContext[Job])
            val rig = Rig(this, backgroundScope + job + CoroutineExceptionHandler { _, thrown -> escaped = thrown }) { failure }
            rig.hears(peer, delta(1, BAD))
            rig.hears(other, delta(1, "from another", author = other))
            return escaped to ("from another" in rig.notes)
        }
        val broken = Broken()

        val onError = endsWith(broken)
        val onCancellation = endsWith(CancellationException("stop"))

        assertAll(
            { assertEquals<Throwable?>(broken, onError.first, "the error reaches the app's handler") },
            { assertTrue(!onError.second && !onCancellation.second, "and the replica ends") },
        )
    }

    private companion object {
        const val BAD = "bad"
    }
}
