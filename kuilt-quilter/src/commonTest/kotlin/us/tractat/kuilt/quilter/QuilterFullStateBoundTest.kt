@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The two bounds on whole-state traffic (#3617). A bee host holding an 8.5 MB board ran out of heap
 * on queued `FullState` frames: a host that lags its inbound frames compares every digest against a
 * state that has moved on, so nearly every round asked for, or shipped, the whole board.
 *
 * - **Requester side**: a replica has at most one `FullStateRequest` in flight, across all its
 *   peers, freed by the asked peer's `FullState`, by the peer leaving, or by
 *   [QuilterConfig.fullStateRequestTimeout]. A mismatched digest from a peer that has not acked our
 *   own deltas is skipped, at most [QuilterConfig.staleDigestSkipLimit] times in a row.
 * - **Sender side**: each peer has one send slot, so a back-pressured link holds one whole state in
 *   flight and at most one more owed, encoded from the state as it is when that send starts.
 *
 * Every test counts whole-state frames on the wire. The anti-entropy tick is an hour away and
 * first-contact retries are off, so the only whole-state traffic is what each test drives. The
 * clock is the test scheduler's, so a write's age is virtual time.
 *
 * The first digest a peer sends on a link is its first-contact announcement, and a request it
 * prompts does not hold the bound. So the requester tests first [announce] each peer with a
 * matched digest, as a real peer does, and only then drive mismatches.
 */
class QuilterFullStateBoundTest {

    private val valueSer = GSet.serializer(String.serializer())
    private val msgSer = QuiltCodec(valueSer)
    private val self = PeerId("self")
    private val selfReplica = ReplicaId(self.value)
    private val peers = listOf(PeerId("peer-1"), PeerId("peer-2"), PeerId("peer-3"))
    private val peer = peers.first()

    private val config = QuilterConfig(
        antiEntropyInterval = 1.hours,
        fullStateRetryLimit = 0,
        expectVirtualTime = true,
        fullStateRequestTimeout = 30.seconds,
        staleDigestSkipLimit = 3,
    )

    private fun encode(msg: QuiltMessage): ByteArray = msgSer.encode(msg)

    private fun decoded(bytes: ByteArray): QuiltMessage = msgSer.decode(bytes)

    private fun isWholeState(bytes: ByteArray): Boolean = decoded(bytes).carriesWholeState()

    /** A digest whose root cannot be ours, so it always mismatches, and which only a whole state can answer. */
    private fun mismatchedDigest(from: PeerId): ByteArray =
        encode(QuiltMessage.VectorDigest(sender = ReplicaId(from.value), root = 0xDEADBEEFL, seen = SEEN_ELSEWHERE))

    private fun requestsSent(seam: FakeSeam): Int =
        seam.directed.count { decoded(it.second) is QuiltMessage.FullStateRequest }

    private fun wholeStatesTo(seam: FakeSeam, to: PeerId): List<GSet<String>> =
        seam.directed.filter { it.first == to }
            .map { decoded(it.second) }.filter { it.carriesWholeState() }.mapNotNull { msgSer.stateIn(it) }

    private fun TestScope.quilterOn(
        seam: Seam,
        initial: GSet<String> = GSet.of("x"),
        config: QuilterConfig = this@QuilterFullStateBoundTest.config,
        deltaTargets: (Set<PeerId>) -> Set<PeerId> = { it },
    ) = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = initial,
        stateSerializer = msgSer.stateSerializer,
        scope = backgroundScope,
        config = config,
        clock = MonotonicMillis { testScheduler.currentTime },
        deltaTargets = deltaTargets,
        random = Random(1),
    )

    /** [from]'s first-contact announcement: a digest that matches, as on a fresh link. */
    private suspend fun TestScope.announce(seam: FakeSeam, quilter: Quilter<GSet<String>>, from: PeerId) {
        seam.deliver(
            from,
            encode(QuiltMessage.VectorDigest(ReplicaId(from.value), root = quilter.stateRootForTest(), seen = VersionVector.EMPTY)),
        )
        testScheduler.runCurrent()
    }

    /**
     * Six mismatched digests, from three peers, inside one timeout. Before #3617 each one asked for
     * a whole state, so a host behind on its inbound frames had one board in flight per round.
     */
    @Test
    fun aLaggingReplicaHasOneRequestInFlightNotOnePerRound() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self) + peers)
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            peers.forEach { announce(seam, quilter, it) }

            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()
            val afterFirst = requestsSent(seam)

            repeat(5) { round ->
                testScheduler.advanceTimeBy(1.seconds)
                val from = peers[(round + 1) % peers.size]
                seam.deliver(from, mismatchedDigest(from))
                testScheduler.runCurrent()
            }

            assertAll(
                { assertEquals(1, afterFirst, "rig: the first mismatched digest must ask for a whole state") },
                {
                    assertEquals(
                        1,
                        requestsSent(seam),
                        "one request in flight per replica — not one per digest and not one per peer",
                    )
                },
            )
        }

    /** The timeout is what heals a lost request or a lost reply: before it, nothing; after it, one more. */
    @Test
    fun aLostReplyFreesTheBoundOnceTheTimeoutRunsOut() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            announce(seam, quilter, peer)

            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()
            val first = requestsSent(seam)

            testScheduler.advanceTimeBy(config.fullStateRequestTimeout - 1.seconds)
            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()
            val beforeTimeout = requestsSent(seam)

            testScheduler.advanceTimeBy(2.seconds)
            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()
            val afterTimeout = requestsSent(seam)

            assertAll(
                { assertEquals(1, first, "rig: the first mismatched digest must ask") },
                { assertEquals(1, beforeTimeout, "inside the timeout the reply may still be coming, so no second ask") },
                { assertEquals(2, afterTimeout, "past the timeout the reply is presumed lost, so ask again") },
            )
        }

    /** The reply itself frees the bound, without waiting out the timeout. */
    @Test
    fun aWholeStateFromTheAskedPeerFreesTheBoundAtOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            announce(seam, quilter, peer)

            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()
            val reply = msgSer.fullState(sender = ReplicaId(peer.value), state = GSet.of("y"), upThrough = 0L)
            seam.deliver(peer, encode(reply))
            testScheduler.runCurrent()
            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(setOf("x", "y"), quilter.state.value.elements, "rig: the reply must have merged") },
                { assertEquals(2, requestsSent(seam), "the reply frees the bound, so the next mismatch asks again") },
            )
        }

    /**
     * Five whole-state requests while the link is holding the first-contact send. Before #3617 each
     * launched its own coroutine holding its own encoded copy, so the sender stacked six whole states
     * behind a slow link. Now the link sees one, then exactly one more carrying every write so far.
     */
    @Test
    fun aNewerStateSupersedesAWholeStateNotYetSent() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = HoldingSeam(fake, ::isWholeState)
            seam.hold.value = true
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()

            repeat(5) { i ->
                quilter.apply(Patch(GSet.of("w$i")))
                quilter.sendDigestForTest(peer) // the grant a real tick would arm
                seam.deliver(peer, encode(QuiltMessage.FullStateRequest(ReplicaId(peer.value), selfReplica)))
                testScheduler.runCurrent()
            }
            val startedWhileHeld = seam.wholeStateSendsStarted

            seam.hold.value = false
            testScheduler.runCurrent()
            val delivered = wholeStatesTo(fake, peer)

            assertAll(
                { assertEquals(1, startedWhileHeld, "one whole state in flight to a peer, however often it is asked") },
                { assertEquals(2, delivered.size, "the held send, then exactly one more for everything asked since") },
                {
                    assertEquals(
                        setOf("x", "w0", "w1", "w2", "w3", "w4"),
                        delivered.lastOrNull()?.elements,
                        "the follow-up carries the state as it is when it starts, not a stale copy",
                    )
                },
            )
        }

    /**
     * A peer that drops and rejoins inside `evictionAfter` is still known, so the rejoin is not first
     * contact and the only thing that heals it is [Quilter]'s push-back on its behind `FullState`. If
     * the old link swallowed a send, the slot must not still be held by it.
     */
    @Test
    fun aPeerThatRejoinsGetsItsWholeStateThoughTheOldLinkSwallowedOne() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = HoldingSeam(fake, ::isWholeState)
            seam.swallow = true
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            val swallowed = seam.wholeStateSendsStarted

            fake.removePeer(peer)
            testScheduler.runCurrent()
            seam.swallow = false
            fake.addPeer(peer)
            testScheduler.runCurrent()
            val stillKnown = peer in quilter.knownPeersForTest

            // The rejoined peer's own first contact: an empty state, behind ours.
            val behind = msgSer.fullState(sender = ReplicaId(peer.value), state = GSet.empty<String>(), upThrough = 0L)
            fake.deliver(peer, encode(behind))
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(1, swallowed, "rig: the old link must have swallowed the first-contact send") },
                { assertTrue(stillKnown, "rig: the rejoin must not be first contact, or the push-back is not on trial") },
                {
                    assertEquals(
                        listOf(setOf("x")),
                        wholeStatesTo(fake, peer).map { it.elements },
                        "the push-back must reach the rejoined peer exactly once",
                    )
                },
            )
        }

    /**
     * A mismatch from a peer that has not acked our latest delta is skipped, but only
     * [QuilterConfig.staleDigestSkipLimit] times in a row: the digest is the only backstop for a lost
     * relayed delta, and persistent lag must not switch it off.
     */
    @Test
    fun theStaleDigestSkipGivesWayAfterItsLimit() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            announce(seam, quilter, peer)
            quilter.apply(Patch(GSet.of("mine"))) // the peer never acks it, and the digests below are no older
            testScheduler.runCurrent()

            val afterEach = (1..config.staleDigestSkipLimit + 1).map {
                seam.deliver(peer, mismatchedDigest(peer))
                testScheduler.runCurrent()
                requestsSent(seam)
            }

            assertEquals(
                List(config.staleDigestSkipLimit) { 0 } + 1,
                afterEach,
                "skipped while the peer is behind on our delta, then asked anyway once the limit is reached",
            )
        }

    /** The skip keys on the ack: a peer that has acked everything we wrote is asked straight away. */
    @Test
    fun aPeerThatHasAckedOurDeltasIsAskedAtOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            announce(seam, quilter, peer)
            quilter.apply(Patch(GSet.of("mine")))
            testScheduler.runCurrent()
            seam.deliver(peer, encode(QuiltMessage.Ack(acker = ReplicaId(peer.value), sender = selfReplica, seq = 1L)))
            testScheduler.runCurrent()

            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()

            assertEquals(1, requestsSent(seam), "a peer level with our deltas is asked on its first mismatch")
        }

    /**
     * The review finding behind the age signal: after a partition an unacked delta is lost, not in
     * flight, and nothing re-sends it until a later write reveals the gap. Both sides wrote while
     * cut off, under the default config. Skipping on "unacked" alone made each side ignore the
     * other's digests three times, which at N = 20 is over an hour; the age signal answers the
     * first digest once the writes are older than the interval.
     */
    @Test
    fun aPartitionWhereBothSidesWroteHealsOnTheFirstDigestAfterTheWindow() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            var cut = false
            val seamA = CutSeam(loom.host(Pattern("partition"))) { cut }
            val seamB = CutSeam(loom.join(InMemoryTag("b"))) { cut }
            val defaults = QuilterConfig(expectVirtualTime = true)
            val a = quilterOn(seamA, initial = GSet.empty(), config = defaults)
            val b = quilterOn(seamB, initial = GSet.empty(), config = defaults)
            testScheduler.runCurrent()

            cut = true
            a.apply(Patch(GSet.of("a")))
            b.apply(Patch(GSet.of("b")))
            // One tick (at 1 min) falls inside the partition, and its digests are lost with it.
            testScheduler.advanceTimeBy(defaults.antiEntropyInterval * 1.5)
            testScheduler.runCurrent()
            val apartA = a.state.value.elements
            val apartB = b.state.value.elements

            cut = false
            // The next tick, at 2 min, is the first digest each way since the partition lifted.
            testScheduler.advanceTimeBy(defaults.antiEntropyInterval * 0.5 + 1.seconds)
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(setOf("a"), apartA, "rig: A must not have seen B's write while cut off") },
                { assertEquals(setOf("b"), apartB, "rig: B must not have seen A's write while cut off") },
                { assertEquals(setOf("a", "b"), a.state.value.elements, "A heals on the first digest after the window") },
                { assertEquals(setOf("a", "b"), b.state.value.elements, "B heals on the first digest after the window") },
            )
        }

    /**
     * The peer's first digest on a link is its grant-free announcement, so it drops the request
     * that digest prompts. Holding the bound for that request would shut every request out until
     * the timeout, once per join. The second digest is a real one, and does hold the bound.
     */
    @Test
    fun theFirstDigestOnALinkDoesNotHoldTheBound() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            quilterOn(seam)
            testScheduler.runCurrent()

            val afterEach = (1..3).map {
                seam.deliver(peer, mismatchedDigest(peer))
                testScheduler.runCurrent()
                requestsSent(seam)
            }

            assertEquals(
                listOf(1, 2, 2),
                afterEach,
                "the announcement asks without holding the bound, the next digest asks and holds it, the third waits",
            )
        }

    /** A peer outside the delta targets never receives our deltas, so never acking them is no reason to skip it. */
    @Test
    fun aPeerOutsideTheDeltaTargetsIsNeverSkipped() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam, deltaTargets = { emptySet() })
            testScheduler.runCurrent()
            announce(seam, quilter, peer)
            quilter.apply(Patch(GSet.of("mine"))) // unacked and young: a delta target would be skipped
            testScheduler.runCurrent()

            seam.deliver(peer, mismatchedDigest(peer))
            testScheduler.runCurrent()

            assertEquals(1, requestsSent(seam), "a peer outside the delta targets is asked on its first mismatch")
        }

    /**
     * Eviction frees a slot that the departure could not. A frame the peer sent
     * before it left can still arrive afterwards, and a behind state is answered with ours, so a send
     * to the dead link can claim the slot *after* the departure freed it. Only the eviction then frees it,
     * and the peer's later first contact needs it free.
     */
    @Test
    fun evictionFreesASlotHeldBySendsToADepartedPeer() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = HoldingSeam(fake, ::isWholeState)
            seam.swallow = true
            val ticking = config.copy(antiEntropyInterval = 1.minutes, evictionAfter = 3.minutes)
            val quilter = quilterOn(seam, config = ticking)
            testScheduler.runCurrent()

            fake.removePeer(peer)
            testScheduler.runCurrent()
            val freedByTheDeparture = peer !in quilter.fullStateSlotsForTest
            fake.deliver(peer, encode(msgSer.fullState(sender = ReplicaId(peer.value), state = GSet.empty())))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(ticking.antiEntropyInterval * 2.5) // ticks at 1 and 2 min
            testScheduler.runCurrent()
            val heldByTheAnswer = peer in quilter.fullStateSlotsForTest

            testScheduler.advanceTimeBy(ticking.antiEntropyInterval) // tick at 3 min evicts
            testScheduler.runCurrent()
            val evicted = peer !in quilter.knownPeersForTest

            seam.swallow = false
            fake.addPeer(peer)
            testScheduler.runCurrent()

            assertAll(
                { assertTrue(freedByTheDeparture, "rig: the departure must have freed the slot") },
                { assertTrue(heldByTheAnswer, "rig: the answer to the late frame must have claimed it again") },
                { assertTrue(evicted, "rig: the peer must have been evicted") },
                {
                    assertEquals(
                        listOf(setOf("x")),
                        wholeStatesTo(fake, peer).map { it.elements },
                        "the rejoined peer's first contact must find the slot free and deliver",
                    )
                },
            )
        }

    /** Close cancels a whole-state send parked on a slow link, and the slot goes with it. */
    @Test
    fun closeCancelsAParkedWholeStateSendAndFreesItsSlot() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = HoldingSeam(fake, ::isWholeState)
            seam.hold.value = true
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            val heldBeforeClose = quilter.fullStateSlotsForTest

            quilter.close()
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(setOf(peer), heldBeforeClose, "rig: the first-contact send must be parked in its slot") },
                { assertEquals(1, seam.wholeStateSendsCancelled, "close must cancel the parked send") },
                { assertEquals(emptySet(), quilter.fullStateSlotsForTest, "and its slot must be free") },
            )
        }

    /**
     * A whole-state encode that throws must not leave the peer holding a slot, or every later request
     * only marks it dirty and the peer never gets a whole state again (#3832). One encode
     * fails; the slot is then free, and a second request is sent.
     */
    @Test
    fun aFailedWholeStateEncodeFreesTheSlotSoTheNextRequestIsSent() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val encoder = FailsOnceOnWholeState()
            // The escaping encode failure is the thing under test, so it must reach a handler here
            // rather than the test's own scope, where it would fail the test for the wrong reason.
            val escaped = mutableListOf<Throwable>()
            // A child of backgroundScope's job, so runTest still cancels it at the end of the body.
            val senderScope = CoroutineScope(
                backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job) +
                    CoroutineExceptionHandler { _, t -> escaped += t },
            )
            val quilter = Quilter(
                replica = ReplicaId(fake.selfId.value),
                seam = fake,
                initial = GSet.of("x"),
                stateSerializer = msgSer.stateSerializer,
                scope = senderScope,
                config = config,
                clock = MonotonicMillis { testScheduler.currentTime },
                binaryFormat = encoder,
                random = Random(2),
            )
            testScheduler.runCurrent()
            // First contact has sent its whole state and freed the slot. Only now does an encode fail,
            // so the failure is certainly the slot sender's.
            val sentBeforeArming = wholeStatesTo(fake, peer).size
            val slotsBeforeArming = quilter.fullStateSlotsForTest
            encoder.armed = true

            quilter.requestFullStateSendForTest(peer)
            testScheduler.runCurrent()
            val failedEncodes = encoder.failures
            val slotsAfterFailure = quilter.fullStateSlotsForTest
            val sentAfterFailure = wholeStatesTo(fake, peer).size

            quilter.requestFullStateSendForTest(peer)
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(1, sentBeforeArming, "rig: first contact must have sent a whole state") },
                { assertEquals(emptySet(), slotsBeforeArming, "rig: and freed its slot before the failure is armed") },
                { assertEquals(1, failedEncodes, "rig: the armed whole-state encode must have thrown") },
                { assertEquals(1, escaped.size, "rig: the failure must have escaped the sender into the handler") },
                { assertEquals(1, sentAfterFailure, "rig: the failed encode sent nothing") },
                { assertEquals(emptySet(), slotsAfterFailure, "a failed encode must free the slot") },
                { assertEquals(2, wholeStatesTo(fake, peer).size, "the second request must find the slot free and be sent") },
            )
        }
}

/**
 * A [Seam] that drops every outbound frame, broadcast and directed alike, while [cut] is true:
 * a partition between two peers whose links both stay up.
 */
private class CutSeam(private val delegate: Seam, private val cut: () -> Boolean) : Seam by delegate {
    override suspend fun broadcast(payload: ByteArray) {
        if (!cut()) delegate.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (!cut()) delegate.sendTo(peer, payload)
    }
}

/**
 * A [Seam] whose whole-state sends can be held back ([hold], released by setting it `false`) or lost
 * with the link ([swallow]: a send started then parks until cancelled, as one on a dead socket does).
 * Every other frame passes straight through. Counts the whole-state sends it was asked to make.
 */
private class HoldingSeam(
    private val delegate: FakeSeam,
    private val isWholeState: (ByteArray) -> Boolean,
) : Seam by delegate {
    val hold = MutableStateFlow(false)
    var swallow = false
    var wholeStateSendsStarted = 0
        private set
    var wholeStateSendsCancelled = 0
        private set

    suspend fun deliver(from: PeerId, payload: ByteArray) = delegate.deliver(from, payload)

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (isWholeState(payload)) {
            wholeStateSendsStarted++
            try {
                if (swallow) awaitCancellation()
                hold.first { !it }
            } catch (e: CancellationException) {
                wholeStateSendsCancelled++
                throw e
            }
        }
        delegate.sendTo(peer, payload)
    }
}

/** Cbor, except that the first state it is asked to encode once [armed] throws. */
private class FailsOnceOnWholeState(private val delegate: BinaryFormat = Cbor) : BinaryFormat by delegate {
    var armed = false
    var failures = 0
        private set

    override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray {
        if (armed && failures == 0) {
            failures++
            error("rigged: the armed whole-state encode fails")
        }
        return delegate.encodeToByteArray(serializer, value)
    }
}
