@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlin.random.Random
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Receive-side behaviour of the #1955 digest exchange, driven by injecting frames into a
 * [FakeSeam] and reading back what the [Quilter] sent via [FakeSeam.directed]. What a digest's
 * vector decides is in [QuilterVectorDigestTest].
 *
 * The anti-entropy tick ships a digest too, but nothing here depends on it: every test
 * below drives the clock with `runCurrent()` only, which never reaches the first tick, so the sole
 * frames on the wire are the ones injected and the handler's direct replies.
 */
class QuilterRootDigestTest {

    private val valueSer = GSet.serializer(String.serializer())
    private val msgSer = QuiltCodec(valueSer)
    private val self = PeerId("self")
    private val peer = PeerId("peer-1")
    private val peerReplica = ReplicaId("peer-1")
    private val selfReplica = ReplicaId(self.value)

    /**
     * A **non-zero** own-delta high-water on every injected digest, deliberately.
     * `resyncReceiveCursor` early-returns on `upThrough <= 0L`, so a digest carrying `0L` makes the
     * whole resync inert and the tests below could not tell the match branch's `resyncReceiveCursor`
     * call from its absence — nor from it being hoisted above the root comparison.
     */
    private val digestUpThrough = 5L

    private fun encode(msg: QuiltMessage): ByteArray =
        msgSer.encode(msg)

    private fun decoded(bytes: ByteArray): QuiltMessage =
        msgSer.decode(bytes)

    private fun digest(root: Long): ByteArray =
        encode(
            QuiltMessage.VectorDigest(sender = peerReplica, root = root, seen = VersionVector.of(mapOf(peerReplica to digestUpThrough))),
        )

    /** A request for [target]'s state; [target] is [selfReplica] for a legitimate one. */
    private fun fullStateRequest(target: ReplicaId): ByteArray =
        encode(QuiltMessage.FullStateRequest(requester = peerReplica, sender = target))

    private fun quilterOn(seam: FakeSeam, scope: kotlinx.coroutines.CoroutineScope, initial: GSet<String>) =
        Quilter(
            replica = ReplicaId(seam.selfId.value),
            seam = seam,
            initial = initial,
            stateSerializer = msgSer.stateSerializer,
            scope = scope,
            config = QuilterConfig(expectVirtualTime = true, fullStateRetryLimit = 0),
            clock = virtualClock(scope),
            random = Random(1),
        )

    /**
     * A match means the states agree, so the sender's own high-water may be honoured: the cursor
     * resyncs and it is acked, since no state ships to do so (#1266). No request ships either.
     */
    @Test
    fun matchingRootAcksAndShipsNoState() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
        val quilter = quilterOn(seam, backgroundScope, GSet.of("x"))
        testScheduler.runCurrent()

        val before = seam.directed.size
        // The production root, not a hand-written mirror of its framing (#2015). What pins the
        // framing is `QuilterStateRootGoldenVectorTest`; what this test pins is the match branch.
        seam.deliver(peer, digest(quilter.stateRootForTest()))
        testScheduler.runCurrent()

        val sentAfter = seam.directed.drop(before).map { it.first to decoded(it.second) }
        val acks = sentAfter.filter { it.second is QuiltMessage.Ack }
        // `singleOrNull`, not `single`: assertAll propagates non-AssertionError throwables
        // immediately, so a `single()` on an empty list would abort the block and discard the
        // legible "must ack exactly once" failure that explains it.
        val ack = acks.singleOrNull()
        assertAll(
            {
                assertTrue(
                    sentAfter.none { it.second is QuiltMessage.FullState },
                    "a matched root must not ship state",
                )
            },
            {
                assertTrue(
                    sentAfter.none { it.second is QuiltMessage.FullStateRequest },
                    "a matched root must not request state",
                )
            },
            { assertEquals(1, acks.size, "a matched root must ack the digest's high-water exactly once") },
            { assertEquals(peer, ack?.first, "the ack goes to the digest's sender") },
            {
                assertEquals(
                    digestUpThrough,
                    (ack?.second as? QuiltMessage.Ack)?.seq,
                    "the ack must carry the digest's own-delta high-water",
                )
            },
        )
    }

    /**
     * A mismatch must ask for what is missing and **must not ack**. `resyncReceiveCursor` acks, and an ack
     * here would claim absorption of history not yet received — and drop the buffered inbound
     * deltas covering it. The no-ack half is what forbids hoisting the resync above the comparison.
     *
     * The sender's own deltas are missing, so the first digest asks for them by Resend. The second
     * finds that still open, and asks for the whole state.
     */
    @Test
    fun mismatchedRootAsksWithoutAcking() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
        quilterOn(seam, backgroundScope, GSet.of("x"))
        testScheduler.runCurrent()

        val before = seam.directed.size
        seam.deliver(peer, digest(root = 0xDEADBEEFL))
        testScheduler.runCurrent()
        val first = seam.directed.drop(before).map { decoded(it.second) }
        seam.deliver(peer, digest(root = 0xDEADBEEFL))
        testScheduler.runCurrent()

        val sentAfter = seam.directed.drop(before).map { it.first to decoded(it.second) }
        val requests = sentAfter.filter { it.second is QuiltMessage.FullStateRequest }
        val request = requests.singleOrNull() // see matchingRootAcksAndShipsNoState on why not `single`
        assertAll(
            { assertEquals(listOf(digestUpThrough), first.map { (it as? QuiltMessage.Resend)?.toSeq }, "the first asks for the deltas") },
            { assertEquals(1, requests.size, "a mismatched root must request exactly one full state") },
            { assertEquals(peer, request?.first, "the request goes to the digest's sender") },
            {
                assertTrue(
                    sentAfter.none { it.second is QuiltMessage.Ack },
                    "a mismatched root must not ack — that would claim history we have not received",
                )
            },
        )
    }

    @Test
    fun solicitedRequestShipsStateAndUnsolicitedDoesNot() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam, backgroundScope, GSet.of("x"))
            testScheduler.runCurrent()

            // Unsolicited: we have sent this peer no digest but the first-contact one, which arms nothing, so the request is a no-op.
            var before = seam.directed.size
            seam.deliver(peer, fullStateRequest(selfReplica))
            testScheduler.runCurrent()
            val unsolicited = seam.directed.drop(before).map { decoded(it.second) }

            // Solicited: arm the grant the way the anti-entropy tick does, then request.
            quilter.sendDigestForTest(peer)
            testScheduler.runCurrent()
            before = seam.directed.size
            seam.deliver(peer, fullStateRequest(selfReplica))
            testScheduler.runCurrent()
            val solicited = seam.directed.drop(before).map { decoded(it.second) }

            assertAll(
                {
                    assertTrue(
                        unsolicited.none { it is QuiltMessage.FullState },
                        "an unsolicited FullStateRequest must not pull state — that is a 3.5 MB amplification lever",
                    )
                },
                { assertTrue(solicited.any { it is QuiltMessage.FullState }, "a solicited request must ship state") },
            )
        }

    /**
     * The grant is **consumed**, not merely consulted. Without this, one digest licenses unbounded
     * on-demand full-state pulls instead of the one-per-interval ceiling that predates #1955 — the
     * amplification lever the guard exists to close.
     */
    @Test
    fun grantIsConsumedSoASecondRequestShipsNothing() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
        val quilter = quilterOn(seam, backgroundScope, GSet.of("x"))
        testScheduler.runCurrent()

        quilter.sendDigestForTest(peer)
        testScheduler.runCurrent()
        seam.deliver(peer, fullStateRequest(selfReplica))
        testScheduler.runCurrent()

        val before = seam.directed.size
        seam.deliver(peer, fullStateRequest(selfReplica))
        testScheduler.runCurrent()

        val second = seam.directed.drop(before).map { decoded(it.second) }
        assertTrue(
            second.none { it is QuiltMessage.FullState },
            "one digest grants one full state — a second request on the same grant must ship nothing",
        )
    }

    /**
     * A request naming a third party's replica is not ours to answer, and — because that guard runs
     * *before* the grant is taken — it must not burn the grant either. Otherwise any peer could
     * silently disarm a pending grant with a frame naming someone else.
     */
    @Test
    fun requestNamingAnotherReplicaShipsNothingAndLeavesGrantIntact() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam, backgroundScope, GSet.of("x"))
            testScheduler.runCurrent()

            quilter.sendDigestForTest(peer)
            testScheduler.runCurrent()

            var before = seam.directed.size
            seam.deliver(peer, fullStateRequest(ReplicaId("someone-else")))
            testScheduler.runCurrent()
            val thirdParty = seam.directed.drop(before).map { decoded(it.second) }

            before = seam.directed.size
            seam.deliver(peer, fullStateRequest(selfReplica))
            testScheduler.runCurrent()
            val legitimate = seam.directed.drop(before).map { decoded(it.second) }

            assertAll(
                {
                    assertTrue(
                        thirdParty.none { it is QuiltMessage.FullState },
                        "a request naming another replica is not ours to answer",
                    )
                },
                {
                    assertTrue(
                        legitimate.any { it is QuiltMessage.FullState },
                        "it must not consume the grant either — the next legitimate request still gets state",
                    )
                },
            )
        }
}
