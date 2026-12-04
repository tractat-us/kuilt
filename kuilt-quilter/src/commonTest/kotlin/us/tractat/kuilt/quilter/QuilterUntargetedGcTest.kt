@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * With no delta targets nobody can ack a delta, so the outbound buffer has to be collected
 * without one (#4108). Nothing needs those deltas: a Resend over a range that is not wholly
 * buffered is answered with a [QuiltMessage.FullState], and every new peer gets one on first
 * contact. Before the fix the buffer grew by one entry per local write until the next joiner
 * acked.
 *
 * Runs on `runTest`'s [kotlinx.coroutines.test.StandardTestDispatcher] with bounded
 * `advanceTimeBy`, never `advanceUntilIdle`: the anti-entropy loop re-arms forever.
 */
class QuilterUntargetedGcTest {

    private val config = QuilterConfig(antiEntropyInterval = 50.milliseconds, expectVirtualTime = true)

    private fun TestScope.quilterOn(seam: Seam, replica: ReplicaId, seed: Int) = Quilter(
        replica = replica,
        seam = seam,
        initial = GCounter.ZERO,
        messageSerializer = QuiltMessage.serializer(GCounter.serializer()),
        scope = backgroundScope,
        config = config,
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed),
    )

    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(10)
        testScheduler.runCurrent()
    }

    /** A replica alone in its room buffers nothing, however many writes it makes. */
    @Test
    fun localWritesWithNoPeerAreNotBuffered() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seamA = InMemoryLoom().host(Pattern("untargeted-solo"))
        val repA = quilterOn(seamA, ReplicaId(seamA.selfId.value), seed = 1)
        settle()

        val writes = 50
        repeat(writes) {
            repA.apply(repA.state.value.inc(repA.replica, 1L))
            settle()
        }

        assertAll(
            { assertEquals(writes.toLong(), repA.state.value.value, "every write applied locally") },
            { assertTrue(repA.knownPeersForTest.isEmpty(), "precondition: no peer, so no delta target") },
            {
                assertEquals(
                    emptySet(),
                    repA.pendingDeltasForTest.keys,
                    "with no delta target, no write may stay buffered",
                )
            },
            { assertEquals(0L, repA.universalAckFlow.value, "nobody acked, so the watermark stays put") },
        )
    }

    /**
     * A target that never acked pins the buffer while it is known; once it is evicted and no
     * target is left, the buffer it pinned is collected.
     */
    @Test
    fun bufferPinnedByAnEvictedTargetIsCollected() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val rawSeamA = loom.host(Pattern("untargeted-evicted"))
        // A phantom peer with no Quilter behind it: a delta target that never acks.
        val phantom = PeerId("phantom")
        val peers = MutableStateFlow(loom.peers.value + phantom)
        val seamA = ControllablePeers(rawSeamA, peers)
        val repA = quilterOn(seamA, ReplicaId(rawSeamA.selfId.value), seed = 2)
        settle()

        val writes = 10
        repeat(writes) {
            repA.apply(repA.state.value.inc(repA.replica, 1L))
            settle()
        }
        val pinned = repA.pendingDeltasForTest.size

        peers.value = loom.peers.value
        testScheduler.advanceTimeBy(config.antiEntropyInterval.inWholeMilliseconds * 2)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(writes, pinned, "precondition: the unacking phantom pinned every write") },
            { assertTrue(repA.knownPeersForTest.isEmpty(), "precondition: the phantom was evicted") },
            {
                assertEquals(
                    emptySet(),
                    repA.pendingDeltasForTest.keys,
                    "with the last target evicted, the buffer it pinned must be collected",
                )
            },
            { assertEquals(0L, repA.universalAckFlow.value, "the phantom never acked, so the watermark stays put") },
        )
    }

    /**
     * A peer that joins after writes that were never buffered still converges, through the
     * [QuiltMessage.FullState] every new peer gets, and then acks later deltas normally.
     */
    @Test
    fun peerJoiningAfterUnbufferedWritesConverges() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("untargeted-late-joiner"))
        val repA = quilterOn(seamA, ReplicaId(seamA.selfId.value), seed = 3)
        settle()

        val early = 20
        repeat(early) {
            repA.apply(repA.state.value.inc(repA.replica, 1L))
            settle()
        }
        val bufferedBeforeJoin = repA.pendingDeltasForTest.size
        val watermarkBeforeJoin = repA.universalAckFlow.value

        val seamB = loom.join(InMemoryTag("b"))
        val repB = quilterOn(seamB, ReplicaId(seamB.selfId.value), seed = 4)
        repeat(5) { settle() }
        val convergedOnJoin = repB.state.value.value

        repA.apply(repA.state.value.inc(repA.replica, 1L))
        repeat(5) { settle() }

        assertAll(
            { assertEquals(0, bufferedBeforeJoin, "precondition: nothing was buffered before B joined") },
            { assertEquals(0L, watermarkBeforeJoin, "nobody acked before B joined, so the watermark stayed put") },
            { assertEquals(early.toLong(), convergedOnJoin, "B converges on the writes it never saw as deltas") },
            { assertEquals(early + 1L, repB.state.value.value, "B applies the next delta") },
            { assertEquals(early + 1L, repA.universalAckFlow.value, "B acks the next delta") },
            { assertEquals(emptySet(), repA.pendingDeltasForTest.keys, "the acked delta is collected") },
        )
    }
}

/** Wraps a real seam but lets a test say who is in [Seam.peers]. */
private class ControllablePeers(
    private val delegate: Seam,
    override val peers: MutableStateFlow<Set<PeerId>>,
) : Seam by delegate
