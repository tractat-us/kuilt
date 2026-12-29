@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private typealias Msg = QuiltMessage

private val VALUE_SER = GSet.serializer(String.serializer())
private val MSG_SER = QuiltCodec(VALUE_SER)

private fun encodeMsg(msg: Msg): ByteArray = MSG_SER.encode(msg)

private fun decodeMsg(bytes: ByteArray): Msg = MSG_SER.decode(bytes)

/**
 * The vector digest (#3622). A hash alone says only whether two states differ, so a
 * replica behind a lagging link could not tell a digest that is stale from one that shows something
 * it lacks, and asked for the whole state either way: on bee's rig, at least 1125 of 1207 such
 * states changed nothing. A [QuiltMessage.VectorDigest] also says what its sender has seen of every
 * replica's deltas, so the receiver asks for nothing, for a [QuiltMessage.Resend], or for the whole
 * state, according to what is actually missing.
 *
 * Every Quilter here reads the test scheduler's clock and a seeded [Random].
 */
class QuilterVectorDigestTest {

    private val self = PeerId("self")
    private val selfReplica = ReplicaId(self.value)
    private val peer = PeerId("peer-1")
    private val peerReplica = ReplicaId(peer.value)

    /**
     * No tick inside a test unless it sets one, no first-contact retries, and no ack-age skip, so
     * that every request a test sees was decided by the vector.
     */
    private val quiet = QuilterConfig(
        antiEntropyInterval = 1.hours,
        fullStateRetryLimit = 0,
        expectVirtualTime = true,
        staleDigestSkipLimit = 0,
        dominatedDigestBackstop = 30.seconds,
    )

    private fun TestScope.quilterOn(
        seam: Seam,
        initial: GSet<String> = GSet.of("x"),
        config: QuilterConfig = quiet,
        deltaTargets: (Set<PeerId>) -> Set<PeerId> = { it },
    ) = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = initial,
        stateSerializer = VALUE_SER,
        scope = backgroundScope,
        config = config,
        clock = MonotonicMillis { testScheduler.currentTime },
        deltaTargets = deltaTargets,
        random = Random(7),
    )

    private fun FakeSeam.sentTo(to: PeerId): List<Msg> = directed.filter { it.first == to }.map { decodeMsg(it.second) }

    private fun FakeSeam.requests(): Int = directed.count { decodeMsg(it.second) is QuiltMessage.FullStateRequest }

    private fun FakeSeam.resends(): List<QuiltMessage.Resend> =
        directed.mapNotNull { decodeMsg(it.second) as? QuiltMessage.Resend }

    private fun vectorDigest(root: Long, vararg seen: Pair<ReplicaId, Long>): ByteArray =
        encodeMsg(QuiltMessage.VectorDigest(sender = peerReplica, root = root, seen = VersionVector.of(seen.toMap())))

    /**
     * The measured case. We wrote twice; the peer's digest shows it has seen only the first, so it
     * is stale or behind, and it carries nothing we lack. Five such digests over five seconds, a
     * lag five times the interval, ask for nothing. The ack-age skip is off, so the vector is what
     * decides.
     */
    @Test
    fun aStaleVectorDigestRequestsNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
        val config = quiet.copy(antiEntropyInterval = 1.seconds)
        val quilter = quilterOn(seam, config = config)
        testScheduler.runCurrent()
        quilter.apply(Patch(GSet.of("a")))
        quilter.apply(Patch(GSet.of("b")))
        testScheduler.runCurrent()
        val ourRoot = quilter.stateRootForTest()

        repeat(5) {
            seam.deliver(peer, vectorDigest(root = 0xBADL, selfReplica to 1L))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(1.seconds)
        }

        assertAll(
            { assertTrue(ourRoot != 0xBADL, "rig: the digests must mismatch") },
            { assertEquals(0, seam.requests(), "a stale digest asks for no whole state") },
            { assertEquals(emptyList(), seam.resends(), "and for no resend") },
        )
    }

    /**
     * Equal vectors with different roots show a difference no vector records, such as two
     * different `initial` states, and are answered at once with a request. This is the control the
     * stale test needs: the same rig, one component changed, and a request goes out.
     */
    @Test
    fun equalVectorsWithDifferentRootsAskAtOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
        val quilter = quilterOn(seam)
        testScheduler.runCurrent()
        quilter.apply(Patch(GSet.of("a")))
        testScheduler.runCurrent()

        seam.deliver(peer, vectorDigest(root = 0xBADL, selfReplica to 1L))
        testScheduler.runCurrent()

        assertEquals(1, seam.requests(), "equal vectors and different roots: the difference is outside the vector")
    }

    /**
     * The backstop. Our vector dominates the peer's, so each mismatch is presumed stale, but here
     * the peer really holds something we lack, which only its whole state can bring. After
     * [QuilterConfig.dominatedDigestBackstop] of such digests, one asks.
     */
    @Test
    fun aDominatedMismatchAsksOnceTheBackstopRunsOut() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam, config = quiet.copy(fullStateRequestTimeout = 1.hours))
            testScheduler.runCurrent()
            quilter.apply(Patch(GSet.of("a")))
            testScheduler.runCurrent()

            val requestsBySecond = (0..31).map {
                seam.deliver(peer, vectorDigest(root = 0xBADL))
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(1.seconds)
                seam.requests()
            }

            assertAll(
                { assertEquals(0, requestsBySecond[29], "inside the backstop, a dominated mismatch asks nothing") },
                { assertEquals(1, requestsBySecond[30], "at the backstop, one request") },
                { assertEquals(1, requestsBySecond[31], "and the one-in-flight bound holds the next") },
            )
        }

    /**
     * The peer's own component is ahead of what we have received from it, and no later write of its
     * reveals the gap: its last write was lost. The digest asks for the range by Resend, and the
     * write heals with no whole state crossing either way.
     */
    @Test
    fun aLostLastWriteHealsByResendWithoutAWholeState() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            var dropBroadcasts = false
            val seamA = RecordingSeam(loom.host(Pattern("lost-write"))) { dropBroadcasts }
            val seamB = RecordingSeam(loom.join(InMemoryTag("b"))) { false }
            val config = quiet.copy(antiEntropyInterval = 1.seconds)
            val a = quilterOn(seamA, initial = GSet.empty(), config = config)
            val b = quilterOn(seamB, initial = GSet.empty(), config = config)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(3.seconds)
            testScheduler.runCurrent()
            val markA = seamA.sent.size
            val markB = seamB.sent.size

            dropBroadcasts = true
            a.apply(Patch(GSet.of("w")))
            testScheduler.runCurrent()
            dropBroadcasts = false
            val lost = b.state.value.elements

            testScheduler.advanceTimeBy(5.seconds)
            testScheduler.runCurrent()
            val frames = (seamA.sent.drop(markA) + seamB.sent.drop(markB)).map { decodeMsg(it.second) }

            assertAll(
                { assertEquals(emptySet(), lost, "rig: the write must have been lost to B") },
                { assertEquals(setOf("w"), b.state.value.elements, "the lost write heals") },
                { assertTrue(frames.any { it is QuiltMessage.Resend }, "by Resend") },
                { assertEquals(0, frames.count { it is QuiltMessage.FullState }, "with no whole state either way") },
            )
        }

    /**
     * The GC'd-range fallback. A has GC'd seq 1 against its only delta target, so a Resend for it
     * from another peer is answered with the whole state, through that peer's send slot and without
     * the first-contact retry machine: three retry intervals later nothing more has shipped.
     */
    @Test
    fun aResendForAGcdRangeShipsOneWholeStateAndArmsNoRetry() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val target = PeerId("target")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer, target))
            val config = quiet.copy(fullStateRetryLimit = 10, fullStateRetryInterval = 30.seconds)
            val quilter = quilterOn(seam, config = config, deltaTargets = { it.filterTo(mutableSetOf()) { p -> p == target } })
            testScheduler.runCurrent()
            // Both peers speak so the first-contact retries stop, as they do on any live link.
            seam.deliver(target, encodeMsg(QuiltMessage.Ack(acker = ReplicaId(target.value), sender = selfReplica, seq = 0L)))
            seam.deliver(peer, encodeMsg(QuiltMessage.Ack(acker = peerReplica, sender = selfReplica, seq = 0L)))
            testScheduler.runCurrent()
            quilter.apply(Patch(GSet.of("a")))
            testScheduler.runCurrent()
            seam.deliver(target, encodeMsg(QuiltMessage.Ack(acker = ReplicaId(target.value), sender = selfReplica, seq = 1L)))
            testScheduler.runCurrent()
            val gcd = quilter.pendingDeltasForTest.isEmpty()
            val before = seam.sentTo(peer).count { it is QuiltMessage.FullState }

            seam.deliver(peer, encodeMsg(QuiltMessage.Resend(requester = peerReplica, sender = selfReplica, fromSeq = 1L, toSeq = 1L)))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(config.fullStateRetryInterval * 3 + 1.seconds)
            testScheduler.runCurrent()
            val shipped = seam.sentTo(peer).count { it is QuiltMessage.FullState } - before

            assertAll(
                { assertTrue(gcd, "rig: seq 1 must have been GC'd against the delta target") },
                { assertEquals(1, shipped, "one whole state, and no retries behind it") },
            )
        }

    /**
     * A root match raises a third party's lagging cursor to the sender's vector and drains what was
     * buffered behind it, and acks only the sender's own component.
     */
    @Test
    fun aRootMatchRaisesAThirdPartyCursorAndDrainsItsBuffer() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val third = ReplicaId("third")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            // Third's seq 3 arrives through the peer; seqs 1 and 2 never do. The peer holds all three,
            // so states that match mean ours holds 1 and 2 already, here through the same element.
            seam.deliver(peer, encodeMsg(MSG_SER.delta(sender = third, seq = 3L, delta = GSet.of("t3"))))
            testScheduler.runCurrent()
            val buffered = quilter.state.value.elements

            seam.deliver(peer, vectorDigest(root = quilter.stateRootForTest(), peerReplica to 4L, third to 2L))
            testScheduler.runCurrent()
            val acks = seam.sentTo(peer).filterIsInstance<QuiltMessage.Ack>()

            assertAll(
                { assertEquals(setOf("x"), buffered, "rig: third's seq 3 must be buffered behind a gap") },
                { assertEquals(setOf("x", "t3"), quilter.state.value.elements, "the match drains the buffer") },
                { assertTrue(acks.any { it.sender == peerReplica && it.seq == 4L }, "the sender's component is acked") },
                { assertTrue(acks.none { it.sender == third && it.seq == 2L }, "the third party's high-water is not") },
            )
        }

    /**
     * Eviction prunes the evicted replica from the vector, so it does not grow with every replica
     * that ever joined: a digest announced after the eviction no longer carries it.
     */
    @Test
    fun evictionPrunesTheEvictedReplicaFromTheVector() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val config = quiet.copy(antiEntropyInterval = 1.minutes, evictionAfter = 3.minutes)
            quilterOn(seam, config = config)
            testScheduler.runCurrent()
            seam.deliver(peer, encodeMsg(MSG_SER.delta(sender = peerReplica, seq = 1L, delta = GSet.of("p"))))
            seam.deliver(peer, vectorDigest(root = 0xBADL, peerReplica to 1L))
            testScheduler.runCurrent()

            val early = PeerId("early")
            seam.addPeer(early)
            testScheduler.runCurrent()
            val announcedBefore = seam.sentTo(early).filterIsInstance<QuiltMessage.VectorDigest>().first().seen

            seam.removePeer(peer)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(config.evictionAfter + config.antiEntropyInterval)
            testScheduler.runCurrent()

            val late = PeerId("late")
            seam.addPeer(late)
            testScheduler.runCurrent()
            val announcedAfter = seam.sentTo(late).filterIsInstance<QuiltMessage.VectorDigest>().first().seen

            assertAll(
                { assertEquals(1L, announcedBefore[peerReplica], "rig: the vector must carry the peer before eviction") },
                { assertEquals(0L, announcedAfter[peerReplica], "eviction prunes it") },
                { assertTrue(peerReplica !in announcedAfter.entries, "the component is gone, not zeroed") },
            )
        }

    /** A replica that this side has evicted, after five deltas, while [peer] still names it in its digests. */
    private inner class Forgotten(private val test: TestScope) {
        val gone = PeerId("gone")
        val goneReplica = ReplicaId(gone.value)
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer, gone))
        val quilter = test.quilterOn(seam, config = quiet.copy(antiEntropyInterval = 1.minutes, evictionAfter = 3.minutes))

        suspend fun hears(from: PeerId, frame: ByteArray) {
            seam.deliver(from, frame)
            test.testScheduler.runCurrent()
        }

        suspend fun goneWrites(seqs: LongRange, through: PeerId) =
            seqs.forEach { hears(through, encodeMsg(MSG_SER.delta(sender = goneReplica, seq = it, delta = GSet.of("g$it")))) }

        suspend fun evict() {
            test.testScheduler.runCurrent()
            hears(gone, encodeMsg(QuiltMessage.VectorDigest(goneReplica, 0xBADL, VersionVector.EMPTY)))
            goneWrites(1L..5L, through = gone)
            seam.removePeer(gone)
            test.testScheduler.advanceTimeBy(5.minutes)
            hears(peer, vectorDigest(quilter.stateRootForTest(), peerReplica to 0L))
            assertEquals(6L, quilter.rememberedCursorsForTest[goneReplica], "rig: evicted, and its place remembered")
        }

        /** What this side says it has seen of the replica, in a digest to a peer that has just come. */
        fun announced(to: String): Long? {
            seam.addPeer(PeerId(to))
            test.testScheduler.runCurrent()
            return seam.sentTo(PeerId(to)).filterIsInstance<QuiltMessage.VectorDigest>().first().seen.entries[goneReplica]
        }
    }

    /** Taking it back would hand it to the next peer that forgets it, and so on for good (#4821). */
    @Test
    fun aMatchingDigestDoesNotBringBackAReplicaThatWasForgotten() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()

        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 7L))

        assertAll(
            { assertEquals(null, rig.announced("late")) },
            { assertEquals(8L, rig.quilter.rememberedCursorsForTest[rig.goneReplica], "its place is kept up") },
        )
    }

    /** The peer may name it for good, so each time the two states differ would cost a whole state. */
    @Test
    fun aDigestThatNamesAForgottenReplicaShowsNothingWeLack() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.quilter.apply(Patch(GSet.of("ours"))) // so the peer, which has not heard it, is behind us
        val before = rig.seam.requests()

        rig.hears(peer, vectorDigest(0xBADL, rig.goneReplica to 5L))
        val heard = rig.seam.requests() - before
        rig.hears(peer, vectorDigest(0xBADL, rig.goneReplica to 6L))
        val notHeard = rig.seam.requests() - before - heard

        assertAll(
            { assertEquals(0, heard, "all five deltas were heard") },
            { assertEquals(1, notHeard, "a sixth was not") },
        )
    }

    /** It was away, and wrote where [peer] heard it. Its next delta is taken in its turn, and none before it is sent again. */
    @Test
    fun aForgottenReplicaGoesOnFromWhereAMatchingDigestSaysItIs() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.quilter.apply(Patch(GSet.of("g6", "g7")))
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 7L))

        rig.goneWrites(8L..8L, through = rig.gone)

        assertAll(
            { assertEquals(emptyList(), rig.seam.resends().map { it.fromSeq..it.toSeq }) },
            { assertEquals(8L, rig.announced("late")) },
            { assertEquals(setOf("x") + (1..8).map { "g$it" }, rig.quilter.state.value.elements) },
        )
    }

    /** Its own digest shows one delta more than the place a matching digest gave it, so that one is all we ask for. */
    @Test
    fun aForgottenReplicaThatNamesItselfIsAskedOnlyForWhatIsNew() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 7L))

        rig.seam.addPeer(rig.gone)
        testScheduler.runCurrent()
        rig.hears(rig.gone, encodeMsg(QuiltMessage.VectorDigest(rig.goneReplica, 0xBADL, VersionVector.of(mapOf(rig.goneReplica to 8L)))))

        assertEquals(listOf(8L..8L), rig.seam.resends().map { it.fromSeq..it.toSeq })
    }

    /** A delta that cannot be read stops it, until a match shows that we have what the delta held. */
    @Test
    fun aMatchingDigestFreesAForgottenReplicaThatCameBackWithADeltaWeCannotRead() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.hears(peer, encodeMsg(QuiltMessage.Delta(rig.goneReplica, 6L, byteArrayOf(0x7F))))
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 6L))

        rig.goneWrites(7L..7L, through = peer)

        assertTrue("g7" in rig.quilter.state.value.elements)
    }

    /** [peer] had some of the replica's writes from someone's whole state, so it names less than another peer, or than we heard. */
    @Test
    fun aLowerMatchDoesNotTakeBackAHigherOne() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 7L))
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 3L))

        rig.goneWrites(8L..8L, through = rig.gone)

        assertAll(
            { assertEquals(emptyList(), rig.seam.resends().map { it.fromSeq..it.toSeq }) },
            { assertEquals(8L, rig.announced("late")) },
        )
    }

    /** The match says that the replica is at 3. We heard five of its deltas, the last two are gone, and its whole state says nothing to us. */
    @Test
    fun aForgottenReplicaGoesOnBehindAStateWeCannotReadAlsoAfterALowerMatch() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 3L))

        rig.hears(rig.gone, encodeMsg(QuiltMessage.FullState(rig.goneReplica, byteArrayOf(0x7F), upThrough = 5L, collectedThrough = 5L)))
        rig.goneWrites(6L..8L, through = rig.gone)

        assertEquals(setOf("x") + (1..8).map { "g$it" }, rig.quilter.state.value.elements)
    }

    /** No number that a peer sends may make our cursor a negative one, which would ask for deltas from before the first. */
    @Test
    fun aMatchThatNamesTheHighestNumberLeavesAPlace() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, rig.quilter.rememberedCursorsForTest[rig.goneReplica])

        listOf(1L, 2L, 3L, 6L).forEach { rig.hears(peer, encodeMsg(MSG_SER.delta(sender = rig.goneReplica, seq = it, delta = GSet.of("again$it")))) }

        assertAll(
            { assertEquals(listOf(4L..5L), rig.seam.resends().map { it.fromSeq..it.toSeq }, "it has started again") },
            { assertEquals(3L, rig.announced("late")) },
        )
    }

    /** It lives behind [peer], and has written nothing since we came. Were it in our digest, nothing would ever take it out. */
    @Test
    fun aReplicaWeOnlyHeardOfIsNotNamedAndIsHeardFromItsPlace() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        testScheduler.runCurrent()
        val far = ReplicaId("far")
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), far to 5L))
        rig.quilter.apply(Patch(GSet.of("ours"))) // so the peer, which has not heard it, is behind us
        val before = rig.seam.requests()

        rig.hears(peer, vectorDigest(0xBADL, far to 5L))
        val asked = rig.seam.requests() - before
        rig.seam.addPeer(PeerId("late"))
        testScheduler.runCurrent()
        val named = rig.seam.sentTo(PeerId("late")).filterIsInstance<QuiltMessage.VectorDigest>().first().seen.entries[far]
        rig.hears(peer, encodeMsg(MSG_SER.delta(sender = far, seq = 6L, delta = GSet.of("f6"))))

        assertAll(
            { assertEquals(0, asked, "its five deltas are no lack") },
            { assertEquals(null, named) },
            { assertEquals(emptyList(), rig.seam.resends().map { it.fromSeq..it.toSeq }) },
            { assertTrue("f6" in rig.quilter.state.value.elements) },
        )
    }

    /** More than are kept otherwise. If each pushed another out, whoever is missing would look like a lack in every digest. */
    @Test
    fun aMatchThatNamesHundredsKeepsThePlaceOfEach() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()
        val authors = List(REMEMBERED_CURSORS + 50) { ReplicaId("author-$it") }
        val named = authors.map { it to 5L }.toTypedArray()
        repeat(2) { rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), *named)) }
        val all = rig.quilter.rememberedCursorsForTest
        rig.quilter.apply(Patch(GSet.of("ours"))) // so the peer, which has not heard it, is behind us
        val before = rig.seam.requests()

        rig.hears(peer, vectorDigest(0xBADL, *named))
        val asked = rig.seam.requests() - before
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), peerReplica to 0L))

        assertAll(
            { assertEquals(authors.associateWith { 6L }, all, "and the one that nobody names any more went") },
            { assertEquals(0, asked) },
            { assertEquals(REMEMBERED_CURSORS, rig.quilter.rememberedCursorsForTest.size, "once no digest names them") },
        )
    }

    /** It was never gone, only its link to us. What it writes next comes through a peer. */
    @Test
    fun aForgottenReplicaThatWritesAgainIsHeardAndNamedAgain() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Forgotten(this)
        rig.evict()

        rig.goneWrites(6L..6L, through = peer)
        rig.hears(peer, vectorDigest(rig.quilter.stateRootForTest(), rig.goneReplica to 5L))

        assertAll(
            { assertEquals(6L, rig.announced("late")) },
            { assertEquals(setOf("x") + (1..6).map { "g$it" }, rig.quilter.state.value.elements) },
        )
    }
}

/** Records every frame sent, and drops broadcasts while [dropBroadcasts] is true. */
private class RecordingSeam(private val delegate: Seam, private val dropBroadcasts: () -> Boolean) : Seam by delegate {
    val sent = mutableListOf<Pair<PeerId?, ByteArray>>()

    override suspend fun broadcast(payload: ByteArray) {
        sent += null to payload
        if (!dropBroadcasts()) delegate.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        sent += peer to payload
        delegate.sendTo(peer, payload)
    }
}
