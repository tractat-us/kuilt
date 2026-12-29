package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * An author whose deltas can be read and whose whole states cannot (#4572). A gap in its deltas can be
 * closed by nothing else, and when it is evicted and comes back, how far they were heard is all that
 * can tell the ones that are gone from the ones that were missed.
 */
class UnreadableAuthorTest {

    private val codec = QuiltCodec(GSet.serializer(String.serializer()))
    private val self = PeerId("old")
    private val author = PeerId("author")

    private inner class Rig(private val test: TestScope) {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, author))
        private val quilter = Quilter(
            replica = ReplicaId(self.value),
            seam = seam,
            initial = GSet.empty<String>(),
            stateSerializer = codec.stateSerializer,
            scope = test.backgroundScope,
            config = QuilterConfig(expectVirtualTime = true),
            clock = virtualClock(test.backgroundScope),
            random = Random(1),
        )
        val holds: Set<String> get() = quilter.state.value.elements

        /** For how many authors it remembers a place. */
        val remembered: Int get() = quilter.rememberedCursorsForTest.size

        private val sent: List<QuiltMessage> get() = seam.directed.map { codec.decode(it.second) }

        /** The deltas it asked for, one range for each Resend. */
        val asked: List<LongRange> get() = sent.filterIsInstance<QuiltMessage.Resend>().map { it.fromSeq..it.toSeq }

        /** The deltas it said it had. */
        val acked: List<Long> get() = sent.filterIsInstance<QuiltMessage.Ack>().map { it.seq }

        suspend fun hears(message: QuiltMessage, from: PeerId = author) {
            seam.deliver(from, codec.encode(message))
            test.testScheduler.runCurrent()
        }

        suspend fun delta(seq: Long, note: String) =
            hears(QuiltMessage.Delta(ReplicaId(author.value), seq, codec.encodeState(GSet.of(note))))

        suspend fun state(upThrough: Long, collectedThrough: Long) = hears(
            QuiltMessage.FullState(
                ReplicaId(author.value),
                codec.encodeState(GSet.of("new thing")),
                upThrough,
                needs = KNOWN_NEEDS + 1,
                collectedThrough = collectedThrough,
            ),
        )

        fun away(peer: PeerId = author) {
            seam.removePeer(peer)
            test.testScheduler.advanceTimeBy(8.minutes)
            test.testScheduler.runCurrent()
        }

        fun back() {
            seam.addPeer(author)
            test.testScheduler.runCurrent()
        }
    }

    private suspend fun TestScope.heardFiveThenAway(): Rig = Rig(this).apply {
        testScheduler.runCurrent()
        (1L..5L).forEach { delta(it, "before $it") }
        state(upThrough = 5, collectedThrough = 0)
        away()
        back()
    }

    @Test
    fun itGoesOnWhereItWasWhenItsOldDeltasAreGone() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = heardFiveThenAway()
        rig.state(upThrough = 5, collectedThrough = 5)
        rig.delta(6, "after")

        assertEquals((1..5).map { "before $it" }.toSet() + "after", rig.holds)
    }

    /** Also when the delta comes before the state. */
    @Test
    fun aDeltaMayOvertakeTheStateThatSaysWhatIsGone() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = heardFiveThenAway()
        rig.delta(6, "after")
        rig.state(upThrough = 6, collectedThrough = 5)

        assertEquals((1..5).map { "before $it" }.toSet() + "after", rig.holds)
    }

    /** One that was missed while they were apart, and is gone: nothing can bring it, so its author stops there. */
    @Test
    fun aDeltaThatWasMissedAndIsGoneIsStillMissed() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = heardFiveThenAway()
        rig.state(upThrough = 6, collectedThrough = 6)
        rig.delta(7, "after")

        assertEquals((1..5).map { "before $it" }.toSet(), rig.holds)
    }

    /** An ack for deltas that it has not written yet would have it throw them away unheard. */
    @Test
    fun anAuthorThatHasWrittenLessThanWasHeardIsNotToldThatItWasHeard() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = heardFiveThenAway()
        val before = rig.acked
        rig.state(upThrough = 2, collectedThrough = 2)

        assertAll(
            { assertEquals(5L, before.lastOrNull(), "rig: it had acked them") },
            { assertEquals(before, rig.acked) },
        )
    }

    /**
     * Each delta behind a gap shows it again. It is asked about once at once, and then every half
     * minute, also while further ones come and show further gaps.
     */
    @Test
    fun aGapIsAskedAboutOnceAndThenNowAndThen() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig(this)
        testScheduler.runCurrent()
        rig.state(upThrough = 5, collectedThrough = 0)
        suspend fun asksFor(vararg seqs: Long): List<LongRange> {
            val before = rig.asked.size
            seqs.forEach { rig.delta(it, "$it") }
            testScheduler.advanceTimeBy(9.seconds)
            testScheduler.runCurrent()
            return rig.asked.drop(before)
        }

        assertAll(
            asksFor(3, 4, 5).let { { assertEquals(listOf(1L..2L), it, "a gap") } },
            asksFor(8, 9).let { { assertEquals(listOf(6L..7L), it, "another one") } },
            asksFor(10).let { { assertEquals(emptyList(), it, "no other") } },
            asksFor(11).let { { assertEquals(listOf(1L..7L), it, "half a minute after the first, for both") } },
            asksFor(1, 2, 6, 7).let { { assertEquals(emptyList(), it, "all here") } },
            { assertEquals((1..11).map { "$it" }.toSet(), rig.holds) },
        )
    }

    /** It restarted while it was away. Its deltas begin at 1 again, and the old place says nothing about them. */
    @Test
    fun anAuthorThatNumbersAgainFromOneIsHeardFromOne() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val fewer = heardFiveThenAway()
        fewer.state(upThrough = 0, collectedThrough = 0)
        (1L..8L).forEach { fewer.delta(it, "again $it") }

        val more = heardFiveThenAway()
        more.state(upThrough = 8, collectedThrough = 0) // it has them all, so nothing is taken for heard
        more.delta(9, "again 9")
        val asked = more.asked.last()
        (1L..8L).forEach { more.delta(it, "again $it") }

        val before = (1..5).map { "before $it" }.toSet()
        assertAll(
            { assertEquals(before + (1..8).map { "again $it" }, fewer.holds, "fewer than it had written before") },
            { assertEquals(1L..8L, asked, "more than that: all of them are asked for") },
            { assertEquals(before + (1..9).map { "again $it" }, more.holds, "and taken") },
        )
    }

    /** A server may see thousands come and go. */
    @Test
    fun onlySoManyPlacesAreRemembered() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig(this)
        testScheduler.runCurrent()
        val visitors = (1..REMEMBERED_CURSORS + 20).map { PeerId("visitor-$it") }
        visitors.forEach { visitor ->
            rig.seam.addPeer(visitor)
            val replica = ReplicaId(visitor.value)
            rig.hears(QuiltMessage.FullState(replica, codec.encodeState(GSet.of(visitor.value)), upThrough = 1L), visitor)
        }
        visitors.forEach { rig.seam.removePeer(it) }
        rig.away(visitors.first())

        assertEquals(REMEMBERED_CURSORS, rig.remembered)
    }
}
