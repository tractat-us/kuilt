package us.tractat.kuilt.gossip

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * [RelayPolicy.NewestPerAuthor] on one device with three neighbours, any of which may lie (#4390).
 * The device is a real [GossipSeam] over a [FakeSeam], so a test writes the very frames a liar would,
 * header included. The multi-device half is `NewestPerAuthorMeshTest` in `:kuilt-gossip-test`.
 *
 * Where the default policy fails the same way, a control runs the same frames through
 * [RelayPolicy.InOrder] and asserts that it does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewestPerAuthorRelayTest {
    private val self = PeerId("self")
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val c = PeerId("c")

    // ── What a header can no longer do ────────────────────────────────────────

    /** The forged frame carries the highest number a header can, and names the author as its origin. */
    private suspend fun TestScope.muteThenSpeak(rig: Rig) {
        rig.deliver(b, entry(1, Long.MAX_VALUE, genuine = false), origin = a, seq = Long.MAX_VALUE)
        advanceTimeBy(3.seconds)
        rig.deliver(a, entry(1, 1), origin = a, seq = 1)
        advanceTimeBy(3.seconds)
        runCurrent()
    }

    @Test
    fun aForgedHeaderMutesNobody() =
        relayTest {
            val rig = rig()
            muteThenSpeak(rig)
            assertEquals(listOf("1:1"), rig.delivered(), "the author is heard, and the forgery is not")
        }

    @Test
    fun control_underInOrderAForgedHeaderMutesItsOrigin() =
        relayTest {
            val rig = rig(relay = RelayPolicy.InOrder)
            muteThenSpeak(rig)
            assertEquals(listOf("1:${Long.MAX_VALUE}"), rig.delivered(), "only the forgery is delivered")
        }

    @Test
    fun aHopLimitOfOneIsReplacedByAWholeOne() =
        relayTest {
            val rig = rig()
            rig.deliver(a, entry(1, 1), ttl = 1)
            runCurrent()
            assertEquals(listOf(b to 16, c to 16), rig.relayed().map { (to, frame) -> to to frame.ttl })
        }

    /**
     * A liar passes a genuine entry on with a hop limit of 1, down a line of three honest devices. It
     * arrives first and counts as seen, so if it stopped there the far end would never hear it.
     */
    private suspend fun TestScope.farEndOfALineHears(relay: () -> RelayPolicy): List<String> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ends = List(3) { connectionPair() }
        val liarEnds: List<Connection> = listOf(ends[0].first)
        val honest = List(3) { i -> listOfNotNull(ends[i].second, ends.getOrNull(i + 1)?.first) }
        val meshes = mutableListOf<Seam>()
        val jobs = (listOf(liarEnds) + honest).mapIndexed { i, links ->
            backgroundScope.launch { meshes += peerMesh(PeerId("line-$i"), links, dispatcher, Random(i)) }
        }
        runCurrent()
        jobs.forEach { assertTrue(it.isCompleted, "rig: every device linked") }
        val line = meshes.sortedBy { it.selfId.value }
        val seams = line.drop(1).map { start(it, relay()) }
        val farEnd = seams.last().collected(this)
        runCurrent()
        line.first().sendTo(PeerId("line-1"), GossipFrame.origin(a, 1, ttl = 1, entry(1, 1)).encode())
        advanceTimeBy(5.seconds)
        runCurrent()
        return farEnd.map { describe(it.toByteArray()) }
    }

    @Test
    fun anEntryRelayedWithAHopLimitOfOneStillReachesTheFarEnd() =
        relayTest { assertEquals(listOf("1:1"), farEndOfALineHears { Check().policy() }) }

    @Test
    fun control_underInOrderAHopLimitOfOneStopsAtTheFirstDevice() =
        relayTest { assertEquals(emptyList(), farEndOfALineHears { RelayPolicy.InOrder }) }

    /** The author sent 500 frames, restarted, and numbers its frames from 1 again. */
    private suspend fun TestScope.restart(rig: Rig): List<String> {
        rig.deliver(a, entry(1, 10), origin = a, seq = 500)
        advanceTimeBy(5.seconds)
        rig.deliver(a, entry(1, 11), origin = a, seq = 1)
        runCurrent()
        return rig.delivered()
    }

    @Test
    fun aRestartedDeviceWithAHigherCounterIsHeardAtOnce() =
        relayTest { assertEquals(listOf("1:10", "1:11"), restart(rig())) }

    @Test
    fun control_underInOrderARestartedDeviceIsIgnored() =
        relayTest { assertEquals(listOf("1:10"), restart(rig(relay = RelayPolicy.InOrder))) }

    @Test
    fun aNewcomerWaitsForNoMissingFrames() =
        relayTest {
            val newest = rig()
            val inOrder = rig(relay = RelayPolicy.InOrder)
            for (rig in listOf(newest, inOrder)) rig.deliver(a, entry(1, 100), origin = a, seq = 100)
            runCurrent()
            assertAll(
                { assertEquals(listOf("1:100"), newest.delivered(), "delivered in no time at all") },
                { assertEquals(emptyList(), inOrder.delivered(), "control: InOrder holds it for the earlier ones") },
            )
        }

    // ── What the check decides ────────────────────────────────────────────────

    @Test
    fun aForgedPayloadGoesNoFurtherAndChangesNothing() =
        relayTest {
            val rig = rig()
            rig.deliver(a, entry(1, Long.MAX_VALUE, genuine = false))
            runCurrent()
            val afterForgery = rig.relayed().size
            rig.deliver(a, entry(1, 1))
            runCurrent()
            assertAll(
                { assertEquals(2, rig.check.verified.size, "rig: the forgery was checked") },
                { assertEquals(0, afterForgery, "and not passed on") },
                { assertEquals(listOf("1:1"), rig.delivered(), "and the author's own first entry still counts") },
            )
        }

    @Test
    fun anAcceptedEntryGoesToEveryNeighbourButTheOneItCameFrom() =
        relayTest {
            val rig = rig()
            rig.deliver(b, entry(1, 1), origin = a)
            runCurrent()
            val got = rig.incoming.single()
            assertAll(
                { assertEquals(listOf(a, c), rig.relayed().map { it.first }) },
                { assertEquals(self, rig.relayed().first().second.origin, "under a header of its own") },
                { assertEquals(b, got.sender, "attributed to the link, the only sender that was not just claimed") },
            )
        }

    @Test
    fun repeatsAndOlderEntriesAreNotChecked() =
        relayTest {
            val rig = rig()
            rig.deliver(a, entry(1, 5))
            runCurrent()
            for (link in listOf(a, b, c)) {
                rig.deliver(link, entry(1, 5))
                rig.deliver(link, entry(1, 4))
            }
            runCurrent()
            assertEquals(listOf("1:5"), rig.check.verified)
        }

    @Test
    fun copiesThatWaitedTogetherAreCheckedOnce() =
        relayTest {
            val rig = rig(check = Check { delay(100.milliseconds) })
            for (link in listOf(a, b, c)) rig.deliver(link, entry(1, 1))
            advanceTimeBy(1.seconds)
            assertAll(
                { assertEquals(listOf("1:1"), rig.check.verified, "one check for three copies") },
                { assertEquals(listOf("1:1"), rig.delivered()) },
            )
        }

    @Test
    fun aFrameWithNoGossipHeaderIsDropped() =
        relayTest {
            val newest = rig()
            val inOrder = rig(relay = RelayPolicy.InOrder)
            for (rig in listOf(newest, inOrder)) rig.base.deliver(a, entry(1, 1))
            runCurrent()
            assertAll(
                { assertEquals(emptyList(), newest.check.read, "not even read") },
                { assertEquals(emptyList(), newest.delivered()) },
                { assertEquals(listOf("1:1"), inOrder.delivered(), "control: InOrder delivers it") },
            )
        }

    /**
     * Counters 1 to 40 arrive over three links, shuffled, and each check takes a different time. An
     * older one that finishes late must never be delivered after a newer one.
     */
    @Test
    fun oneAuthorsEntriesNeverSwap() =
        relayTest {
            for (seed in 0 until 20) {
                val random = Random(seed)
                val rig = rig(check = Check { delay(random.nextInt(1, 50).milliseconds) })
                (1L..40L).shuffled(random).forEach { counter ->
                    rig.deliver(listOf(a, b, c)[random.nextInt(3)], entry(1, counter))
                    advanceTimeBy(random.nextInt(0, 30).milliseconds)
                }
                advanceTimeBy(5.seconds)
                val counters = rig.incoming.map { counterOf(it.toByteArray()) }
                assertAll(
                    { assertTrue(counters.size > 1, "rig: several were accepted, seed $seed") },
                    { assertEquals(counters.distinct().sorted(), counters, "in rising order, seed $seed") },
                    { assertEquals(40, counters.last(), "ending with the newest, seed $seed") },
                )
            }
        }

    // ── What may not wait for what ────────────────────────────────────────────

    @Test
    fun aSlowCheckHoldsUpNoPing() =
        relayTest {
            val rig = rig(check = Check { delay(1.hours) })
            rig.deliver(a, entry(1, 1))
            runCurrent()
            rig.base.deliver(b, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
            runCurrent()
            assertAll(
                { assertEquals(listOf("1:1"), rig.check.verified, "rig: a check is under way") },
                { assertEquals(listOf(b), rig.pongs(), "and the ping is answered meanwhile") },
            )
        }

    /** A check that never suspends would hold a single thread for as long as frames are waiting. */
    @Test
    fun aRunOfChecksThatNeverSuspendStillLetsAPingThrough() =
        relayTest {
            lateinit var rig: Rig
            var pongsByLastCheck = -1
            val check = Check { entry ->
                if (entry == "1:1") rig.base.deliver(b, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
                if (entry == "1:40") pongsByLastCheck = rig.pongs().size
            }
            rig = rig(check = check)
            for (counter in 1L..40L) rig.deliver(a, entry(1, counter))
            runCurrent()
            assertEquals(1, pongsByLastCheck, "answered before the last of 40 waiting frames was checked")
        }

    @Test
    fun aFloodOnOneLinkLeavesTheOthersTheirTurn() =
        relayTest {
            val rig = rig(check = Check { delay(1.seconds) })
            val flood = 200L
            for (counter in 1..flood) rig.deliver(a, entry(9, counter, genuine = false))
            runCurrent()
            rig.deliver(b, entry(1, 1))
            rig.deliver(c, entry(2, 1))
            advanceTimeBy(4.seconds)
            val firstFour = rig.check.verified.toList()
            advanceTimeBy(1.hours)
            assertAll(
                { assertEquals(setOf("1:1", "2:1"), firstFour.take(4).filter { !it.startsWith("9:") }.toSet(), "$firstFour") },
                { assertEquals(listOf("1:1", "2:1"), rig.delivered().sorted()) },
                // The one being checked when the flood landed, then the newest 64.
                { assertTrue(rig.check.verified.count { it.startsWith("9:") } in 64..65, "the rest were dropped") },
                { assertEquals("9:$flood", rig.check.verified.last(), "and it was the oldest that went") },
            )
        }

    @Test
    fun aCollectorThatStopsReadingHoldsUpNoRelay() =
        relayTest {
            val rig = rig(collect = false, delivery = DeliveryPolicy(capacity = 2))
            for (counter in 1L..10L) {
                rig.deliver(a, entry(1, counter))
                runCurrent()
            }
            val late = rig.seam.collected(this)
            runCurrent()
            assertAll(
                { assertEquals(20, rig.relayed().size, "all ten went on to both other neighbours") },
                { assertEquals(listOf("1:9", "1:10"), late.map { describe(it.toByteArray()) }, "it finds the newest") },
            )
        }

    /** The app may leave as soon as it has an entry, and one passed on first still reaches the others. */
    @Test
    fun anEntryIsPassedOnBeforeItIsDelivered() =
        relayTest {
            val rig = rig(onSend = { if (it == c) delay(5.seconds) })
            rig.deliver(a, entry(1, 1))
            advanceTimeBy(4.seconds)
            val whileSending = rig.delivered().toList()
            advanceTimeBy(2.seconds)
            assertAll(
                { assertEquals(emptyList(), whileSending, "not delivered while a neighbour is still to be sent it") },
                { assertEquals(listOf("1:1"), rig.delivered()) },
                { assertEquals(listOf(b, c), rig.relayed().map { it.first }) },
            )
        }

    /** A send that is cut short from inside the fabric throws a cancellation, though nobody cancelled us. */
    @Test
    fun aSendThatThrowsACancellationOfItsOwnStopsNothing() =
        relayTest {
            var failures = 1
            val rig = rig(onSend = { if (it == b && failures-- > 0) throw CancellationException("the fabric's own") })
            for (counter in 1L..3L) {
                rig.deliver(a, entry(1, counter))
                runCurrent()
            }
            assertAll(
                { assertEquals(listOf("1:1", "1:2", "1:3"), rig.delivered()) },
                { assertEquals(listOf(c, b, c, b, c), rig.relayed().map { it.first }, "only the one send is lost") },
            )
        }

    // ── Sending ───────────────────────────────────────────────────────────────

    @Test
    fun ourOwnEchoIsNotDelivered() =
        relayTest {
            val rig = rig()
            rig.seam.broadcast(entry(7, 3))
            runCurrent()
            rig.deliver(a, entry(7, 3))
            runCurrent()
            assertAll(
                { assertEquals(listOf(a, b, c), rig.relayed().map { it.first }, "sent once to each") },
                { assertEquals(emptyList(), rig.check.verified, "our own entry is never checked") },
                { assertEquals(emptyList(), rig.delivered()) },
            )
        }

    /** After a restart a device has no counter, and its old entry may still be going round. */
    @Test
    fun ourOwnOlderSelfIsHeardAndPassed() =
        relayTest {
            val rig = rig()
            rig.deliver(a, entry(7, 50))
            runCurrent()
            val heard = rig.delivered().toList()
            val sent = rig.relayed().size
            rig.seam.broadcast(entry(7, 50))
            val afterStale = rig.relayed().size
            rig.seam.broadcast(entry(7, 51))
            assertAll(
                { assertEquals(listOf("7:50"), heard, "the app learns which counter to pass") },
                { assertEquals(sent, afterStale, "a counter not above it is not sent") },
                { assertEquals(sent + 3, rig.relayed().size, "and the next one is") },
            )
        }

    @Test
    fun aBroadcastThatIsCancelledGoesNoFurther() =
        relayTest {
            val rig = rig(onSend = { if (it == b) awaitCancellation() })
            val broadcast = backgroundScope.launch { rig.seam.broadcast(entry(7, 1)) }
            runCurrent()
            broadcast.cancel()
            runCurrent()
            assertAll(
                { assertTrue(broadcast.isCompleted) },
                { assertEquals(listOf(a), rig.relayed().map { it.first }, "c came after b, and is not sent to") },
            )
        }

    @Test
    fun aBroadcastNobodyIsThereForUsesUpNoCounter() =
        relayTest {
            val rig = rig(neighbours = emptySet())
            rig.seam.broadcast(entry(7, 1))
            rig.base.addPeer(a)
            runCurrent()
            rig.seam.broadcast(entry(7, 1))
            assertEquals(listOf(a), rig.relayed().map { it.first })
        }

    @Test
    fun whatTheCheckCannotCoverIsRefusedToTheCaller() =
        relayTest {
            val rig = rig()
            assertFailsWith<IllegalArgumentException> { rig.seam.broadcast(byteArrayOf(1, 2, 3)) }
            assertFailsWith<ReadFailed> { rig.seam.broadcast(READ_THROWS) }
            assertFailsWith<UnsupportedOperationException> { rig.seam.sendTo(a, entry(7, 1)) }
            assertEquals(emptyList(), rig.base.directed, "nothing was sent")
        }

    // ── An app whose check fails ──────────────────────────────────────────────

    @Test
    fun aCheckThatThrowsRefusesTheFrameAndTheRelayGoesOn() =
        relayTest {
            val rig = rig(
                check = Check { entry ->
                    when (entry) {
                        "1:1" -> throw ReadFailed()
                        // Minted by the app's own code: nobody cancelled this seam.
                        "1:2" -> throw CancellationException("the app's own timeout")
                    }
                },
            )
            rig.deliver(a, READ_THROWS)
            rig.deliver(a, READ_CANCELS)
            rig.deliver(a, byteArrayOf(1, 2, 3))
            for (counter in 1L..3L) rig.deliver(a, entry(1, counter))
            runCurrent()
            assertAll(
                { assertEquals(listOf("1:1", "1:2", "1:3"), rig.check.verified) },
                { assertEquals(listOf("1:3"), rig.delivered()) },
                { assertEquals(2, rig.relayed().size, "only the good one went on") },
            )
        }

    @Test
    fun closingDropsWhatIsStillWaiting() =
        relayTest {
            val gate = CompletableDeferred<Unit>()
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            val rig = rig(check = Check { gate.await() }, scope = scope)
            for (counter in 1L..5L) rig.deliver(a, entry(1, counter))
            runCurrent()
            rig.seam.close()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertAll(
                { assertEquals(listOf("1:1"), rig.check.verified, "only the check under way had begun") },
                { assertEquals(emptyList(), rig.relayed()) },
                { assertEquals(emptyList(), rig.delivered()) },
                { assertTrue(rig.collector?.isCompleted == true, "incoming completes") },
                { assertEquals(emptyList(), scope.coroutineContext[Job]?.children?.toList(), "no worker is left") },
            )
        }

    @Test
    fun theSampleRelaysWhatItsCheckPasses() =
        relayTest {
            val base = FakeSeam(self, setOf(self, a, b))
            val seam = relayNewestPerAuthorSample(
                lobby = base,
                scope = backgroundScope,
                random = Random(0),
                clock = { Instant.fromEpochMilliseconds(0) },
                parse = { entry -> entry.takeIf { it.size == ENTRY_BYTES }?.let { byteArrayOf(it[0]) to counterOf(it) } },
                signatureHolds = { entry -> entry[1] == GENUINE },
            )
            val incoming = seam.collected(this)
            for (payload in listOf(entry(1, 1), entry(1, 2, genuine = false), byteArrayOf(0))) {
                base.deliver(a, GossipFrame.origin(a, 1, 16, payload).encode())
            }
            advanceTimeBy(1.seconds)
            assertEquals(listOf("1:1"), incoming.map { describe(it.toByteArray()) })
        }

    // ── Bounded memory ────────────────────────────────────────────────────────

    @Test
    fun aFullTableRefusesNewcomersOnlyUntilSomeoneIsForgotten() =
        relayTest {
            val rig = rig(check = Check(maxAuthors = 2, forgetAfter = 10.seconds))
            rig.deliver(a, entry(1, 1))
            rig.deliver(a, entry(2, 1))
            runCurrent()
            rig.deliver(a, entry(3, 1))
            runCurrent()
            val whenFull = rig.check.verified.toList()
            val sentWhenFull = rig.relayed().size
            rig.seam.broadcast(entry(7, 1))
            val ourOwn = rig.relayed().size - sentWhenFull

            // Author 1 goes on rising; author 2 falls silent.
            for (counter in 2L..10L) {
                advanceTimeBy(1.seconds)
                rig.deliver(a, entry(1, counter))
            }
            advanceTimeBy(900.milliseconds)
            rig.deliver(a, entry(2, 1))
            runCurrent()
            val before = rig.delivered().count { it == "2:1" }
            advanceTimeBy(3.seconds)
            rig.deliver(a, entry(3, 1))
            rig.deliver(a, entry(1, 10))
            runCurrent()

            assertAll(
                { assertEquals(listOf("1:1", "2:1"), whenFull, "a third author is refused before its check") },
                { assertEquals(4, sentWhenFull, "and not passed on") },
                { assertEquals(3, ourOwn, "our own author is admitted all the same") },
                { assertEquals(1, before, "a counter outlasts forgetAfter") },
                { assertTrue("3:1" in rig.delivered(), "a forgotten author makes room") },
                { assertEquals(1, rig.delivered().count { it == "1:10" }, "an author still rising is not forgotten") },
                { assertEquals(2, rig.seam.trackedAuthors) },
            )
        }

    /**
     * Time is counted in one-second ticks, and these two rise just before one: the first of all, and a
     * later one. Counted from the tick before, each would be forgotten almost a second too soon.
     */
    @Test
    fun aCounterIsNeverForgottenEarly() =
        relayTest {
            for (roseAt in listOf(950.milliseconds, 5950.milliseconds)) {
                val rig = rig(check = Check(forgetAfter = 10.seconds))
                advanceTimeBy(roseAt)
                rig.deliver(a, entry(1, 1))
                advanceTimeBy(9900.milliseconds)
                rig.deliver(a, entry(1, 1))
                runCurrent()
                val justBefore = rig.delivered().size
                advanceTimeBy(3.seconds)
                rig.deliver(a, entry(1, 1))
                runCurrent()
                assertAll(
                    { assertEquals(1, justBefore, "still remembered after 9.9 s, having risen at $roseAt") },
                    { assertEquals(2, rig.delivered().size, "control: forgotten by 12.9 s") },
                )
            }
        }

    /**
     * The inbound loop waits 8 s for a send, and the entry is accepted meanwhile. Time must go on being
     * counted as it passes. Counted by that loop, the 8 s would arrive all at once, after the counter rose.
     */
    @Test
    fun aCounterIsNotForgottenEarlyWhenTheInboundLoopWaits() =
        relayTest {
            val rig = rig(
                check = Check(forgetAfter = 10.seconds) { delay(7500.milliseconds) },
                topology = WatchesAllBut(b),
                onSend = { if (it == b) delay(8.seconds) },
            )
            advanceTimeBy(5100.milliseconds)
            rig.deliver(a, entry(1, 1))
            runCurrent()
            rig.base.deliver(b, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
            advanceTimeBy(7600.milliseconds)
            val rose = rig.delivered().toList()
            repeat(9) {
                advanceTimeBy(1.seconds)
                rig.deliver(a, entry(1, 1))
            }
            advanceTimeBy(800.milliseconds)
            runCurrent()
            val withinTen = rig.check.verified.size
            advanceTimeBy(3.seconds)
            rig.deliver(a, entry(1, 1))
            runCurrent()
            assertAll(
                { assertEquals(listOf("1:1"), rose, "rig: accepted at 12.6 s") },
                { assertEquals(1, withinTen, "still remembered 9.9 s later") },
                { assertEquals(2, rig.check.verified.size, "control: forgotten by 13 s") },
            )
        }

    /** Repeats are dropped before the queue, so they can't push out an entry that is waiting there. */
    @Test
    fun repeatsTakeNoPlaceInTheQueue() =
        relayTest {
            val rig = rig(check = Check { delay(1.seconds) })
            rig.deliver(a, entry(1, 1))
            advanceTimeBy(2.seconds)
            rig.deliver(b, entry(2, 1))
            runCurrent()
            rig.deliver(a, entry(3, 1))
            repeat(100) { rig.deliver(a, entry(1, 1)) }
            advanceTimeBy(10.seconds)
            assertEquals(listOf("1:1", "2:1", "3:1"), rig.delivered())
        }

    @Test
    fun aDepartedLinksLastWordIsHeardAndSuchLinksStayBounded() =
        relayTest {
            val visitors = (1..30).map { PeerId("visitor-$it") }
            val rig = rig(check = Check { delay(1.seconds) }, neighbours = setOf(b) + visitors)
            rig.deliver(b, entry(100, 1))
            runCurrent()
            visitors.forEachIndexed { i, visitor ->
                rig.base.removePeer(visitor)
                rig.deliver(visitor, entry(i + 1, 1))
                runCurrent()
            }
            advanceTimeBy(1.hours)
            assertAll(
                { assertEquals("30:1", rig.check.verified.last(), "the last to go is still heard") },
                { assertEquals(9, rig.check.verified.size, "eight departed links, and the frame under way") },
            )
        }

    /** The first to go is waiting with two frames. Served once, it moves behind the others in turn. */
    @Test
    fun theLinkThatDepartedFirstIsTheFirstForgotten() =
        relayTest {
            val visitors = (1..9).map { PeerId("visitor-$it") }
            val rig = rig(check = Check { delay(1.seconds) }, neighbours = setOf(b) + visitors)
            rig.deliver(b, entry(100, 1))
            runCurrent()
            suspend fun leave(visitor: PeerId, vararg entries: ByteArray) {
                rig.base.removePeer(visitor)
                entries.forEach { rig.deliver(visitor, it) }
                runCurrent()
            }
            leave(visitors[0], entry(1, 1), entry(1, 2))
            for (i in 1..7) leave(visitors[i], entry(i + 1, 1))
            advanceTimeBy(1.seconds)
            runCurrent()
            leave(visitors[8], entry(9, 1))
            advanceTimeBy(1.hours)
            assertEquals(listOf("100:1", "1:1") + (2..9).map { "$it:1" }, rig.check.verified)
        }

    @Test
    fun anAuthorIsComparedByItsBytesAndBounded() {
        val bytes = byteArrayOf(1, 2)
        val author = RelayAuthor(bytes)
        bytes[0] = 9
        assertAll(
            { assertEquals(RelayAuthor(byteArrayOf(1, 2)), author, "and keeps its own copy") },
            { assertEquals(RelayAuthor(byteArrayOf(1, 2)).hashCode(), author.hashCode()) },
            { assertTrue(RelayAuthor(byteArrayOf(1, 3)) != author) },
            { assertFailsWith<IllegalArgumentException> { RelayAuthor(ByteArray(0)) } },
            { assertFailsWith<IllegalArgumentException> { RelayAuthor(ByteArray(RelayAuthor.MAX_BYTES + 1)) } },
            { assertFailsWith<IllegalArgumentException> { Check(maxAuthors = 0).policy() } },
            { assertFailsWith<IllegalArgumentException> { Check(forgetAfter = Duration.ZERO).policy() } },
        )
    }

    // ── InOrder is as it was ──────────────────────────────────────────────────

    /** `gsp1`, version 1, 16 hops, a 4-byte origin `self`, number 1, then the payload. */
    @Test
    fun theDefaultPolicyPutsTheSameBytesOnTheWire() =
        relayTest {
            val base = FakeSeam(self, setOf(self, a))
            val seam = GossipSeam(base, Random(0), { Instant.fromEpochMilliseconds(0) }, jitter = Duration.ZERO..Duration.ZERO)
            seam.start(backgroundScope)
            runCurrent()
            seam.broadcast(byteArrayOf(0x55))
            seam.sendTo(a, byteArrayOf(0x66))
            val sent = base.directed.map { it.second }.filterNot { HeartbeatPartitionDetector.isHeartbeatFrame(it) }
            assertAll(
                { assertEquals(2, sent.size) },
                { assertContentEquals("677370310110000473656c66000000000000000155".hexToByteArray(), sent[0]) },
                { assertContentEquals(byteArrayOf(0x66), sent[1], "sendTo is unwrapped") },
            )
        }

    // ── Rig ───────────────────────────────────────────────────────────────────

    private class ReadFailed : RuntimeException("the app's check failed")

    /** The app's half: what it was asked, in order. [during] runs inside each `verify`. */
    private class Check(
        private val maxAuthors: Int = 1024,
        private val forgetAfter: Duration = 1.hours,
        private val during: suspend (String) -> Unit = {},
    ) {
        val read = mutableListOf<String>()
        val verified = mutableListOf<String>()

        fun policy() =
            RelayPolicy.NewestPerAuthor(
                read = { payload ->
                    if (payload.contentEquals(READ_THROWS)) throw ReadFailed()
                    if (payload.contentEquals(READ_CANCELS)) throw CancellationException("minted by read")
                    if (payload.size != ENTRY_BYTES) {
                        null
                    } else {
                        read += describe(payload)
                        RelayEntry(RelayAuthor(byteArrayOf(payload[0])), counterOf(payload))
                    }
                },
                verify = { payload ->
                    verified += describe(payload)
                    during(describe(payload))
                    payload[1] == GENUINE
                },
                maxAuthors = maxAuthors,
                forgetAfter = forgetAfter,
            )
    }

    /** Runs [onSend] before each send, heartbeats included: a slow fabric, or one that fails. */
    private class HookedSends(
        private val base: FakeSeam,
        private val onSend: suspend (PeerId) -> Unit,
    ) : Seam by base {
        override suspend fun sendTo(
            peer: PeerId,
            payload: ByteArray,
        ) {
            onSend(peer)
            base.sendTo(peer, payload)
        }
    }

    /** Leaves [unwatched] to `answerUnwatchedPing`, which the inbound loop runs itself. */
    private class WatchesAllBut(private val unwatched: PeerId) : TopologyPolicy {
        override fun activeView(
            self: PeerId,
            roster: Set<PeerId>,
        ): Set<PeerId> = roster - self - unwatched

        override fun antiEntropyPool(
            self: PeerId,
            roster: Set<PeerId>,
        ): Set<PeerId> = roster - self
    }

    private class Rig(
        val base: FakeSeam,
        val seam: GossipSeam,
        val check: Check,
        val incoming: List<Swatch>,
        val collector: Job?,
    ) {
        suspend fun deliver(
            link: PeerId,
            payload: ByteArray,
            origin: PeerId = link,
            seq: Long = 1,
            ttl: Int = 16,
        ) = base.deliver(link, GossipFrame.origin(origin, seq, ttl, payload).encode())

        fun delivered(): List<String> = incoming.map { describe(it.toByteArray()) }

        /** Every gossip frame this device sent, and to whom. */
        fun relayed(): List<Pair<PeerId, GossipFrame>> =
            base.directed.mapNotNull { (to, bytes) -> GossipFrame.tryDecode(Swatch(bytes))?.let { to to it } }

        fun pongs(): List<PeerId> =
            base.directed
                .filter { it.second.decodeToString() == HeartbeatPartitionDetector.PONG_PREFIX }
                .map { it.first }
    }

    private fun TestScope.rig(
        check: Check = Check(),
        relay: RelayPolicy = check.policy(),
        neighbours: Set<PeerId> = setOf(a, b, c),
        collect: Boolean = true,
        delivery: DeliveryPolicy = DeliveryPolicy.Reliable,
        scope: CoroutineScope = backgroundScope,
        topology: TopologyPolicy = FullFanout,
        onSend: suspend (PeerId) -> Unit = {},
    ): Rig {
        val base = FakeSeam(self, neighbours + self)
        val seam = start(HookedSends(base, onSend), relay, delivery, scope, topology)
        val incoming = mutableListOf<Swatch>()
        val collector = if (collect) backgroundScope.launch { seam.incoming.collect { incoming += it } } else null
        runCurrent()
        return Rig(base, seam, check, incoming, collector)
    }

    private fun TestScope.start(
        base: Seam,
        relay: RelayPolicy,
        delivery: DeliveryPolicy = DeliveryPolicy.Reliable,
        scope: CoroutineScope = backgroundScope,
        topology: TopologyPolicy = FullFanout,
    ): GossipSeam =
        GossipSeam(
            base = base,
            random = Random(0),
            clock = { Instant.fromEpochMilliseconds(0) },
            jitter = Duration.ZERO..Duration.ZERO,
            policy = delivery,
            relay = relay,
            topology = topology,
        ).also { it.start(scope) }

    private fun GossipSeam.collected(scope: TestScope): List<Swatch> {
        val frames = mutableListOf<Swatch>()
        scope.backgroundScope.launch { incoming.collect { frames += it } }
        return frames
    }

    private fun relayTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        const val GENUINE: Byte = 1
        const val ENTRY_BYTES = 10
        val READ_THROWS = byteArrayOf(0x7F)
        val READ_CANCELS = byteArrayOf(0x7E)

        /** `author ‖ genuine ‖ counter`: a stand-in for a signed statement. */
        fun entry(
            author: Int,
            counter: Long,
            genuine: Boolean = true,
        ): ByteArray =
            byteArrayOf(author.toByte(), if (genuine) GENUINE else 0) +
                ByteArray(8) { (counter ushr (56 - 8 * it)).toByte() }

        fun counterOf(payload: ByteArray): Long =
            (2 until ENTRY_BYTES).fold(0L) { acc, i -> (acc shl 8) or (payload[i].toLong() and 0xFF) }

        fun describe(payload: ByteArray): String = "${payload[0]}:${counterOf(payload)}"
    }
}
