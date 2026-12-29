@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.LWWMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * What becomes of the writes a [Quilter] holds back while earlier sends wait (#4452): each one is
 * sent in the end, and nothing said meanwhile makes a peer skip it.
 *
 * Every write adds an element of its own to a [GSet], and a delta carries only its own elements, so
 * a lost write shows. The seam's broadcasts wait until the test ends them. The anti-entropy tick is
 * an hour away unless a test says otherwise, so nothing else can repair a loss. Each test asserts
 * that writes really were held.
 */
class QuilterHeldWritesTest {
    private val setMessages = QuiltCodec(GSet.serializer(String.serializer()))
    private val self = ReplicaId("self")

    @Test
    fun `held writes reach nobody until a waiting send ends and then all of them go`() =
        test { rig ->
            writeUntilHeld(rig)
            val writes = rig.quilter.state.value.elements
            val before = rig.seam.sentElements(setMessages)
            rig.seam.endAll()
            runCurrent()
            assertAll(
                { assertTrue(before.size < writes.size, "rig: ${before.size} of ${writes.size} writes had been handed over") },
                { assertEquals(writes, rig.seam.sentElements(setMessages), "every write was sent") },
                { assertEquals(emptyList(), rig.quilter.heldForTest) },
            )
        }

    /** The first to end leaves the rest still heavier than the state, so the writes stay held. */
    @Test
    fun `held writes stay held while what waits still outweighs the state`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = fake()
            val seam = WaitingBroadcasts(fake)
            val quilter = quilterOn(seam, LWWMap.empty(), MAP_MESSAGES)
            fun write(at: Long, value: String) = quilter.mutate { it.set(self, at, "k", value) }
            write(1L, "small")
            write(2L, "b".repeat(5_000))
            write(3L, "small again")
            runCurrent()
            val heldAtFirst = quilter.heldForTest.size
            seam.end(0)
            runCurrent()
            val heldAfterTheSmallOne = quilter.heldForTest.size
            seam.end(0)
            runCurrent()
            assertAll(
                { assertEquals(1, heldAtFirst, "rig: the third write is held") },
                { assertEquals(1, heldAfterTheSmallOne, "5,000 bytes still wait for a state far smaller") },
                { assertEquals(0, quilter.heldForTest.size, "and the last one to end releases it") },
            )
        }

    /**
     * A joiner's first whole state has the writes held so far, under a high-water that names only
     * numbered deltas. Writes held after that are in no message the joiner has, so if the high-water
     * had named the delta to come, the joiner would drop it as a duplicate and lose them.
     */
    @Test
    fun `a late joiner gets the writes held before it came and those held after`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seam = WaitingBroadcasts(loom.host(Pattern("held")))
            val a = quilterOn(seam, GSet.empty(), setMessages)
            val b = quilterOn(loom.join(InMemoryTag("b")), GSet.empty(), setMessages)
            runCurrent()
            repeat(20) { i -> a.mutate { it.add("before-$i") } }
            runCurrent()
            val heldBefore = a.heldForTest.size
            val late = quilterOn(loom.join(InMemoryTag("late")), GSet.empty(), setMessages)
            runCurrent()
            val atFirstContact = late.state.value.elements
            repeat(20) { i -> a.mutate { it.add("after-$i") } }
            runCurrent()
            seam.endAll()
            runCurrent()
            assertAll(
                { assertEquals(1, heldBefore, "rig: writes were held when the joiner came") },
                { assertEquals(20, atFirstContact.size, "first contact brings the held writes too") },
                { assertEquals(40, a.state.value.elements.size, "rig: every write landed") },
                { assertEquals(a.state.value, b.state.value, "the peer that was there") },
                { assertEquals(a.state.value, late.state.value, "the late joiner") },
                { assertEquals(emptySet(), a.pendingDeltasForTest.keys.toSet(), "both acked everything") },
            )
        }

    @Test
    fun `a Resend answered while writes are held names no delta that was not sent`() =
        test { rig ->
            writeUntilHeld(rig)
            val sent = rig.quilter.pendingDeltasForTest.keys.max()
            rig.receive(QuiltMessage.Resend(PEER_REPLICA, self, fromSeq = 1L, toSeq = sent + 5))
            runCurrent()
            val answer = rig.directed().filterIsInstance<QuiltMessage.FullState>().last()
            rig.write("one more")
            rig.seam.endAll()
            runCurrent()
            val next = rig.seam.sent.map { decode(it) }.filterIsInstance<QuiltMessage.Delta>().first { it.seq > sent }
            assertAll(
                { assertEquals(sent, answer.upThrough, "the whole state covers the numbered deltas only") },
                { assertEquals(sent + 1, next.seq, "so the held delta is the next the peer expects") },
                { assertTrue("one more" in setMessages.decodeState(next.delta).elements, "and it has the write the state had not") },
            )
        }

    /** The stalled peer is the only one. Once it is evicted nobody can ack, so nothing may be kept. */
    @Test
    fun `writes held when the last peer is evicted are sent and not kept`() =
        test(QuilterConfig(antiEntropyInterval = 1.minutes, evictionAfter = 2.minutes, fullStateRetryLimit = 0, expectVirtualTime = true)) { rig ->
            writeUntilHeld(rig)
            rig.fake.removePeer(PEER)
            advanceTimeBy(5.minutes)
            runCurrent()
            val known = rig.quilter.knownPeersForTest.toSet()
            val heldAfterEviction = rig.quilter.heldForTest.size
            rig.seam.endAll()
            runCurrent()
            assertAll(
                { assertEquals(emptySet(), known, "rig: the peer was evicted") },
                { assertEquals(1, heldAfterEviction, "rig: with writes still held") },
                { assertEquals(rig.quilter.state.value.elements, rig.seam.sentElements(setMessages), "they were sent") },
                { assertEquals(emptySet(), rig.quilter.pendingDeltasForTest.keys.toSet(), "and nobody is left to keep them for") },
            )
        }

    @Test
    fun `held writes go although the send before them failed`() = heldSurvives { error("the link refused the frame") }

    /** A seam's own time limit reaches the replicator as a cancellation, with nothing cancelled. */
    @Test
    fun `held writes go although the send before them timed out inside the seam`() =
        heldSurvives { withTimeout(Duration.ZERO) { awaitCancellation() } }

    private fun heldSurvives(end: suspend () -> Unit) =
        test { rig ->
            writeUntilHeld(rig)
            val held = rig.quilter.heldForTest.single().elements
            rig.seam.endAll(end)
            runCurrent()
            assertTrue(rig.seam.sentElements(setMessages).containsAll(held), "every held write was sent")
        }

    /** `apply` hands its caller what the consumer's selector throws. A send has no caller to hand it to. */
    @Test
    fun `a delta target selector that throws as held writes are released ends nothing`(): TestResult {
        var broken = false
        return test(deltaTargets = { if (broken) error("selector") else it }) { rig ->
            writeUntilHeld(rig)
            broken = true
            rig.seam.endAll()
            runCurrent()
            broken = false
            rig.write("afterwards")
            runCurrent()
            assertEquals(rig.quilter.state.value.elements, rig.seam.sentElements(setMessages))
        }
    }

    /** [Quilter.close] cancels a send that waits, and promises nothing for what waited behind it. */
    @Test
    fun `a plain close sends no held write`() =
        test { rig ->
            writeUntilHeld(rig)
            rig.quilter.close()
            rig.seam.endAll()
            runCurrent()
            assertEquals(emptySet(), rig.seam.sentElements(setMessages))
        }

    @Test
    fun `a drain waits for held writes and sends them before it closes`() =
        test { rig ->
            writeUntilHeld(rig)
            val drain = launch { rig.quilter.drainAndClose() }
            runCurrent()
            val waited = drain.isActive
            rig.seam.endAll()
            runCurrent()
            assertAll(
                { assertTrue(waited, "the drain waits") },
                { assertTrue(drain.isCompleted, "then finishes") },
                { assertEquals(rig.quilter.state.value.elements, rig.seam.sentElements(setMessages), "with every write sent") },
            )
        }

    /**
     * A seam drops a broadcast over its limit without a word, so joining past it would lose every
     * write in the delta. The burst here is written before the limit has been read even once.
     */
    @Test
    fun `held writes are joined only as far as one frame can carry them`() =
        test(limit = 200) { rig ->
            repeat(100) { rig.write("burst-$it") }
            runCurrent()
            repeat(100) { rig.write("later-$it") }
            runCurrent()
            val held = rig.quilter.heldForTest.size
            rig.seam.endAll()
            runCurrent()
            assertAll(
                { assertTrue(held > 0, "rig: writes were held") },
                { assertTrue(rig.seam.sent.all { it.size <= 200 }, "largest frame: ${rig.seam.sent.maxOf { it.size }}") },
                { assertEquals(rig.quilter.state.value.elements, rig.seam.sentElements(setMessages), "every write was sent") },
                { assertTrue(rig.seam.sent.size < 100, "200 writes were joined, yet took ${rig.seam.sent.size} frames") },
            )
        }

    /** What is behind a frame waits for all of it. So a seam that carries more, or does not say, gets no larger frame for it. */
    @Test
    fun `held writes are joined to no more than 256 KiB where a frame may be 16 MiB`() = joinedTo256KiB(limit = 16 * 1024 * 1024)

    @Test
    fun `held writes are joined to no more than 256 KiB where the seam names no limit`() = joinedTo256KiB(limit = null)

    /** Forty values of 10 kB are written three times over, so that what waits outweighs the state. One alone may be larger, since it cannot be split. */
    private fun joinedTo256KiB(limit: Int?) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = WaitingBroadcasts(fake(), limit)
            val quilter = quilterOn(seam, LWWMap.empty(), MAP_MESSAGES)
            runCurrent()
            repeat(120) { i -> quilter.mutate { it.set(self, i.toLong(), "key-${i % 40}", "$i".padEnd(10_000, 'x')) } }
            quilter.mutate { it.set(self, 120L, "large", "x".repeat(400_000)) }
            runCurrent()
            seam.endAll()
            runCurrent()

            val arrived = seam.sent.map { MAP_MESSAGES.decode(it) }.filterIsInstance<QuiltMessage.Delta>()
                .fold(LWWMap.empty<String, String>()) { all, delta -> all.piece(MAP_MESSAGES.decodeState(delta.delta)) }
            val sizes = seam.sent.map { it.size }
            assertAll(
                { assertEquals(1, sizes.count { it > 256 * 1024 }, "only the large one: $sizes") },
                { assertTrue(sizes.count { it in 200 * 1024..256 * 1024 } > 1, "rig: the others were joined: $sizes") },
                { assertEquals(quilter.state.value, arrived, "every write was sent") },
            )
        }

    /** Overwrites replace each other, so far more of them fit one frame than their sizes add up to. */
    @Test
    fun `overwrites past the frame limit are still held as one delta`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = WaitingBroadcasts(fake(), limit = 500)
            val quilter = quilterOn(seam, LWWMap.empty(), MAP_MESSAGES)
            repeat(200) { i ->
                quilter.mutate { it.set(self, i.toLong(), "k", "v".repeat(100)) }
                runCurrent()
            }
            assertEquals(1, quilter.heldForTest.size)
        }

    /**
     * The peer has all we have numbered and lacks what we hold. Its digest then has our newest seq
     * and another root, which would otherwise mean that somebody else's writes are missing here.
     * More digests come than the few that a recent write of ours excuses.
     */
    @Test
    fun `a peer that lacks only held writes is not asked for its state`() =
        assertNothingAskedAfter(digests = 2 * QUIET.staleDigestSkipLimit) { sent ->
            QuiltMessage.VectorDigest(PEER_REPLICA, root = 1L, seen = VersionVector.of(mapOf(self to sent)))
        }

    /** A digest that shows somebody else's write is worth a whole state. A held write is as recent as any other. */
    @Test
    fun `a held write excuses a digest that shows more as a sent one does`() =
        assertNothingAskedAfter(digests = 1) { QuiltMessage.VectorDigest(PEER_REPLICA, root = 1L, seen = SEEN_ELSEWHERE) }

    private fun assertNothingAskedAfter(digests: Int, digest: (sent: Long) -> QuiltMessage) =
        test { rig ->
            writeUntilHeld(rig)
            val sent = rig.quilter.pendingDeltasForTest.keys.max()
            rig.receive(QuiltMessage.Ack(PEER_REPLICA, self, seq = sent))
            runCurrent()
            val unacked = rig.quilter.pendingDeltasForTest.keys.toSet()
            repeat(digests) { rig.receive(digest(sent)) }
            runCurrent()
            assertAll(
                { assertEquals(emptySet(), unacked, "rig: the peer has acked every numbered delta") },
                { assertFalse(rig.directed().any { it is QuiltMessage.FullStateRequest }) },
            )
        }

    /** The state outgrows what waits, so a new write alone would be light enough to go. */
    @Test
    fun `a write does not overtake the ones held before it`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = WaitingBroadcasts(fake())
            val quilter = quilterOn(seam, LWWMap.empty(), MAP_MESSAGES)
            fun write(at: Long, key: String, value: String) = quilter.mutate { it.set(self, at, key, value) }
            write(1L, "k", "b".repeat(5_000))
            write(2L, "k", "small")
            write(3L, "k", "held")
            runCurrent()
            val heldFirst = quilter.heldForTest.size
            write(4L, "large", "b".repeat(20_000))
            runCurrent()
            assertAll(
                { assertEquals(1, heldFirst, "rig: the write before is held") },
                { assertEquals("held", quilter.heldForTest.single()["k"], "and still is") },
                { assertEquals(20_000, quilter.heldForTest.single()["large"]?.length, "with the new one") },
            )
        }

    private fun test(
        config: QuilterConfig = QUIET,
        limit: Int? = null,
        deltaTargets: (Set<PeerId>) -> Set<PeerId> = { it },
        body: suspend TestScope.(Rig) -> Unit,
    ) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val fake = fake()
        val seam = WaitingBroadcasts(fake, limit)
        val quilter = quilterOn(seam, GSet.empty(), setMessages, config, deltaTargets)
        runCurrent()
        body(Rig(quilter, seam, fake))
    }

    private fun fake() = FakeSeam(selfId = PeerId(self.value), initialPeers = setOf(PeerId(self.value), PEER))

    private fun decode(bytes: ByteArray): QuiltMessage = setMessages.decode(bytes)

    private fun <S : Quilted<S>> TestScope.quilterOn(
        seam: Seam,
        initial: S,
        messages: QuiltCodec<S>,
        config: QuilterConfig = QUIET,
        deltaTargets: (Set<PeerId>) -> Set<PeerId> = { it },
    ) = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = initial,
        stateSerializer = messages.stateSerializer,
        scope = backgroundScope,
        config = config,
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(1),
        deltaTargets = deltaTargets,
    )

    /** Twenty writes: the first few outweigh the state and the rest are held as one delta. */
    private fun TestScope.writeUntilHeld(rig: Rig) {
        rig.write("first")
        runCurrent() // the first send reads the seam's frame limit, which joining writes needs
        repeat(19) { rig.write("w$it") }
        runCurrent()
        assertEquals(1, rig.quilter.heldForTest.size, "rig: writes are held")
    }

    private inner class Rig(val quilter: Quilter<GSet<String>>, val seam: WaitingBroadcasts, val fake: FakeSeam) {
        fun write(element: String) = quilter.apply(Patch(GSet.of(element)))

        suspend fun receive(message: QuiltMessage) = fake.deliver(PEER, setMessages.encode(message))

        fun directed(): List<QuiltMessage> = fake.directed.map { decode(it.second) }
    }

    /** Broadcasts wait until the test ends them, or [endAll] lets every later one straight through. */
    private class WaitingBroadcasts(private val inner: Seam, private val limit: Int? = null) : Seam by inner {
        private val waiting = mutableListOf<CompletableDeferred<suspend () -> Unit>>()
        private var open = false

        /** What was handed on, in order. */
        val sent = mutableListOf<ByteArray>()

        override val maxPayloadBytes: Int? get() = limit

        fun sentElements(messages: QuiltCodec<GSet<String>>): Set<String> =
            sent.map { messages.decode(it) }
                .filterIsInstance<QuiltMessage.Delta>()
                .flatMap { messages.decodeState(it.delta).elements }
                .toSet()

        fun end(index: Int) {
            waiting.removeAt(index).complete {}
        }

        /** Ends what waits now with [how], which may throw. Later broadcasts do not wait. */
        fun endAll(how: suspend () -> Unit = {}) {
            open = true
            waiting.forEach { it.complete(how) }
            waiting.clear()
        }

        override suspend fun broadcast(payload: ByteArray) {
            if (!open) CompletableDeferred<suspend () -> Unit>().also { waiting += it }.await()()
            sent += payload
            inner.broadcast(payload)
        }
    }

    private companion object {
        val PEER = PeerId("peer")
        val PEER_REPLICA = ReplicaId("peer")
        val MAP_MESSAGES = QuiltCodec(LWWMap.serializer(String.serializer(), String.serializer()))
        val QUIET = QuilterConfig(antiEntropyInterval = 1.hours, fullStateRetryLimit = 0, expectVirtualTime = true)
    }
}
