package us.tractat.kuilt.heddle

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A reservation reads the ledger as the replicator holds it, not as it was last published (#4128).
 *
 * Thread A's `complete` charges g1 and releases its earmark under the node's lock, lets the lock go,
 * and is parked before it publishes. A `reserve` on this thread then lands in that window. Read off
 * the published ledger, it would see the earmark gone and the charge not yet there, and reserve the
 * spent units a second time: an overspend. Read off the replicator's own state, it sees the charge.
 */
class HeddleNodeReservesOnTheUnpublishedLedgerTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val e1 = AttachmentId("e1")

    @Test
    fun aReserveBetweenAChargeAndItsPublicationSeesTheCharge() {
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "unpublished-ledger-node").apply { isDaemon = true } }
        val scope = RealThreadTestScope(pool.asCoroutineDispatcher())
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("reserves-on-the-unpublished-ledger")) }
            val self = ReplicaId(seam.selfId.value)
            val minted = buildInitialLedger(root, mapOf(self to 100L), listOf(AttachmentRecord(e1, root, g1, Weight.ONE)))
            val funded = minted.piece(checkNotNull(minted.delegate(self, e1, 10L)) { "rig: the delegation refused" })
            val config = HeddleConfig(
                policy = PolicyConfig(quantum = 10L),
                maxHoldingsPerPeer = 1_000L,
                demandTtl = 30.seconds,
                random = Random(1),
            )
            val node = HeddleNode(scope, seam, self, funded, { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config, epoch = 1L)
            val first = assertIs<ReserveOutcome.Reserved>(node.reserve(g1, 10L), "the rig: g1's 10 reserved").id

            val parked = CountDownLatch(1)
            val resume = CountDownLatch(1)
            // Built before the hook goes in: the hook runs on every ledger publication from any thread,
            // so it must never read a thread that does not exist yet.
            val charger = Thread { node.complete(first, actualCost = 10L) }.apply { isDaemon = true; name = "charger" }
            var publishedWhenParked = -1L
            node.beforeLedgerPublishForTest = {
                if (Thread.currentThread() === charger) {
                    publishedWhenParked = node.ledger.value.holdings(g1, self)
                    parked.countDown()
                    resume.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                }
            }
            // The node's own thread publishes too, when it handles a frame or a tick, and would publish the charge
            // for the parked thread. So it is held for the length of the window.
            val nodeThreadHeld = CountDownLatch(1)
            pool.execute {
                nodeThreadHeld.countDown()
                resume.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            }
            assertTrue(nodeThreadHeld.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS), "the rig: the node's thread is held")
            charger.start()
            assertTrue(parked.await(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS), "the rig: the charger parked before publishing")
            val earmarkedInTheWindow = node.earmarked(g1)
            val second = node.reserve(g1, 10L)
            resume.countDown()
            charger.join(TEST_WEDGE_BACKSTOP.inWholeMilliseconds)
            assertAll(
                { assertEquals(10L, publishedWhenParked, "the rig: the published ledger did not show the charge yet") },
                { assertEquals(0L, earmarkedInTheWindow, "the rig: the earmark was already released") },
                { assertEquals(ReserveOutcome.NoHoldings, second, "the reserve saw the charge, and did not spend g1's 10 again") },
                { assertEquals(0L, node.ledger.value.holdings(g1, self), "at rest the charge is published") },
                { assertEquals(0L, node.earmarked(g1), "and nothing is earmarked") },
                { scope.assertNoneEscaped() },
            )
        } finally {
            scope.cancel()
            pool.shutdownNow()
        }
    }
}
