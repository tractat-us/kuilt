package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What a caller sees, and what each peer hears, while one of two plies is slow, stuck or failing (#4516, #4518). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeStalledPlyTest {

    // ── when a call returns ───────────────────────────────────────────────────

    @Test
    fun aCallReturnsAtOnceWhenOnePlyIsStalledWhicheverComesFirst(): TestResult = test {
        for (stalled in listOf(A, B)) {
            val rig = rig()
            val both = rig.join(listOf(A, B))
            rig.ply(stalled).beforeSend = { NEVER.await() }
            val before = currentTime
            rig.host.broadcast(frame(1))
            val took = currentTime - before
            runCurrent()
            assertAll(
                { assertEquals(0, took, "$stalled stalled: the call does not wait for it") },
                { assertEquals(listOf(1), both.heard, "$stalled stalled") },
            )
        }
    }

    @Test
    fun aPeerOnTheStalledPlyAloneHoldsTheCallUntilThatPlyLosesItAndNobodyElse(): TestResult = test {
        for (stalled in listOf(A, B)) {
            val rig = rig()
            val both = rig.join(listOf(A, B))
            val alone = rig.join(listOf(stalled))
            rig.ply(stalled).beforeSend = { NEVER.await() }
            val sending = async { rig.host.broadcast(frame(1)) }
            runCurrent()
            val waited = sending.isActive
            alone.seam.close()
            runCurrent()
            assertAll(
                { assertEquals(listOf(1), both.heard, "$stalled stalled: the peer on both") },
                { assertTrue(waited, "$stalled stalled: no ply has taken the frame for the other peer") },
                { assertTrue(sending.isCompleted, "$stalled stalled: its peer has gone") },
                { assertNull(sending.getCompletionExceptionOrNull(), "$stalled stalled") },
            )
        }
    }

    @Test
    fun aStalledPeerHoldsUpNobodyElseOnItsPly(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A))
        val y = rig.join(listOf(A))
        rig.ply(A).beforeSend = { if (it == x.transportId) NEVER.await() }
        for (n in 1..3) backgroundScope.launch { rig.host.broadcast(frame(n)) }
        runCurrent()
        assertAll({ assertEquals(emptyList(), x.heard) }, { assertEquals(listOf(1, 2, 3), y.heard) })
    }

    @Test
    fun aFullQueueHoldsTheCallUntilThereIsRoomAndNotTheOtherPly(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A, B))
        val stall = CompletableDeferred<Unit>()
        rig.ply(A).beforeSend = { stall.await() }
        // With their headers, three of these fit in the queue and a fourth does not.
        for (n in 1..3) rig.host.broadcast(frame(n, PlyLink.MAX_QUEUED_BYTES / 4))
        val fourth = async { rig.host.broadcast(frame(4, PlyLink.MAX_QUEUED_BYTES / 4)) }
        runCurrent()
        val waited = fourth.isActive
        val heard = member.heard.toList()
        stall.complete(Unit)
        runCurrent()
        assertAll(
            { assertTrue(waited, "no room for the fourth") },
            { assertEquals(listOf(1, 2, 3, 4), heard, "the other ply has them all") },
            { assertTrue(fourth.isCompleted, "there is room now") },
            { assertEquals(listOf(1, 2, 3, 4), rig.ply(A).taken) },
        )
    }

    @Test
    fun aFrameLargerThanTheWholeQueueStillGoes(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A))
        rig.host.broadcast(frame(1, PlyLink.MAX_QUEUED_BYTES + 1))
        rig.host.broadcast(frame(2))
        runCurrent()
        assertEquals(listOf(1, 2), member.heard)
    }

    /** #542, and the failure comes after the other ply has the frame, or while it is still sending. */
    @Test
    fun aPlyThatFailsNeitherFailsTheCallNorEndsTheOtherPlysSend(): TestResult = test {
        val failures = listOf(IllegalStateException("the ply tore"), CancellationException("the ply's own"))
        for (failing in listOf(A, B)) for (failure in failures) for (late in listOf(false, true)) {
            val rig = rig()
            val member = rig.join(listOf(A, B))
            val fail = CompletableDeferred<Unit>()
            val send = CompletableDeferred<Unit>()
            val case = "$failing, $failure, late $late"
            rig.ply(failing).beforeSend = {
                fail.await()
                throw failure
            }
            rig.ply(if (failing == A) B else A).beforeSend = { send.await() }
            val sending = async { rig.host.broadcast(frame(1)) }
            (if (late) send else fail).complete(Unit)
            runCurrent()
            val returned = sending.isCompleted
            (if (late) fail else send).complete(Unit)
            runCurrent()
            assertAll(
                { assertEquals(late, returned, "$case: returned before the second ply answered") },
                { assertNull(sending.getCompletionExceptionOrNull(), case) },
                { assertEquals(listOf(1), member.heard, case) },
            )
        }
    }

    @Test
    fun whenEveryPlyRefusesABroadcastReturnsAndASendToThrows(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A, B))
        for (ply in listOf(A, B)) rig.ply(ply).beforeSend = { error("refused") }
        val broadcast = runCatchingCancellable { rig.host.broadcast(frame(1)) }
        val sendTo = runCatchingCancellable { rig.host.sendTo(member.id, frame(2)) }
        for (ply in listOf(A, B)) rig.ply(ply).beforeSend = {}
        rig.host.broadcast(frame(3))
        runCurrent()
        assertAll(
            { assertNull(broadcast.exceptionOrNull()) },
            { assertEquals(member.id, (sendTo.exceptionOrNull() as? PeerNotConnected)?.peer) },
            { assertEquals(listOf(3), rig.ply(A).taken, "the ply is still in use") },
        )
    }

    // ── a caller that is cancelled ────────────────────────────────────────────

    @Test
    fun cancellingACallWithdrawsOnlyTheCopiesNoPlyHasTaken(): TestResult = test {
        val rig = rig()
        val both = rig.join(listOf(A, B))
        rig.join(listOf(A))
        rig.ply(A).beforeSend = { NEVER.await() }
        val started = launch { rig.host.broadcast(frame(1)) }
        val queued = launch { rig.host.broadcast(frame(2)) }
        runCurrent()
        started.cancel()
        queued.cancel()
        runCurrent()
        rig.ply(A).beforeSend = {}
        rig.host.broadcast(frame(3))
        runCurrent()
        assertAll(
            { assertTrue(started.isCompleted && queued.isCompleted, "the callers are let go") },
            { assertEquals(listOf(3, 3), rig.ply(A).taken, "the stalled ply never sends the withdrawn frames") },
            { assertEquals(listOf(1, 2, 3), rig.ply(B).taken) },
            { assertEquals(listOf(1, 2, 3), both.heard) },
        )
    }

    /** Once the call has returned, the copies still queued are out of the caller's hands. */
    @Test
    fun cancellingTheCallerAfterTheCallReturnedWithdrawsNothing(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val stall = CompletableDeferred<Unit>()
        rig.ply(A).beforeSend = { stall.await() }
        val caller = launch {
            rig.host.broadcast(frame(1))
            NEVER.await()
        }
        runCurrent()
        caller.cancel()
        runCurrent()
        stall.complete(Unit)
        runCurrent()
        assertEquals(listOf(1), rig.ply(A).taken)
    }

    @Test
    fun cancellingACallThatWaitsForRoomGivesItsPlaceUp(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val stall = CompletableDeferred<Unit>()
        rig.ply(A).beforeSend = { stall.await() }
        rig.host.broadcast(frame(1, PlyLink.MAX_QUEUED_BYTES / 2))
        val large = launch { rig.host.broadcast(frame(2, PlyLink.MAX_QUEUED_BYTES / 2)) }
        val small = launch { rig.host.broadcast(frame(3)) }
        runCurrent()
        val bothWaited = large.isActive && small.isActive
        large.cancel()
        runCurrent()
        val smallWent = small.isCompleted
        stall.complete(Unit)
        runCurrent()
        assertAll(
            { assertTrue(bothWaited, "the small one keeps its place behind the large one") },
            { assertTrue(smallWent) },
            { assertEquals(listOf(1, 3), rig.ply(A).taken) },
        )
    }

    @Test
    fun aWithdrawnFrameGivesItsRoomBack(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val alone = rig.join(listOf(A))
        rig.ply(A).beforeSend = { NEVER.await() }
        val large = PlyLink.MAX_QUEUED_BYTES / 4 * 3
        // The peer on A alone keeps both calls waiting, so the second can still be withdrawn.
        val first = launch { rig.host.broadcast(frame(1)) }
        val second = launch { rig.host.broadcast(frame(2, large)) }
        runCurrent()
        second.cancel()
        alone.seam.close()
        runCurrent()
        val third = async { rig.host.broadcast(frame(3, large)) }
        runCurrent()
        assertAll({ assertTrue(first.isCompleted) }, { assertTrue(third.isCompleted, "there is room for it") })
    }

    // ── order ─────────────────────────────────────────────────────────────────

    @Test
    fun everyPlyIsGivenFramesInTheOrderOfTheCalls(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val gate = CompletableDeferred<Unit>()
        rig.ply(A).beforeSend = { gate.await() }
        for (n in 1..3) backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.host.broadcast(frame(n)) }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertAll({ assertEquals(listOf(1, 2, 3), rig.ply(A).taken) }, { assertEquals(listOf(1, 2, 3), rig.ply(B).taken) })
    }

    /** More frames than the inbound gate buffers, so a copy that is far behind cannot be delivered or skip anything. */
    @Test
    fun copiesThatArriveLateOnTheSlowerPlyAreDroppedWhicheverPlyThatIs(): TestResult = test {
        for (slow in listOf(A, B)) {
            val rig = rig()
            val member = rig.join(listOf(A, B))
            val transit = CompletableDeferred<Unit>()
            rig.ply(slow).inTransit = transit
            val frames = (1..40).toList()
            frames.forEach { rig.host.broadcast(frame(it)) }
            runCurrent()
            val beforeTheSlowCopies = member.heard.toList()
            transit.complete(Unit)
            runCurrent()
            assertAll(
                { assertEquals(frames, beforeTheSlowCopies, "$slow slow: heard without the slow ply") },
                { assertEquals(frames, member.heard, "$slow slow: and heard once") },
            )
        }
    }

    /** A `sendTo` travels on one ply, so a later broadcast can overtake it on another. */
    @Test
    fun aBroadcastThatOvertakesASendToWaitsForIt(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A, B))
        rig.host.broadcast(frame(1))
        runCurrent()
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.sendTo(member.id, frame(2))
        rig.host.broadcast(frame(3))
        runCurrent()
        val overtaken = member.heard.toList()
        transit.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(listOf(1), overtaken, "the broadcast is held for the frame before it") },
            { assertEquals(listOf(1, 2, 3), member.heard) },
        )
    }

    // ── announcements ─────────────────────────────────────────────────────────

    /** The roster changes with every join. Only one announcement waits behind the one that is stuck. */
    @Test
    fun announcementsDoNotPileUpOnAStalledLinkAndComeBeforeItsFrames(): TestResult = test {
        val rig = rig()
        val stall = CompletableDeferred<Unit>()
        rig.ply(A).beforeAnnouncement = { stall.await() }
        rig.joinUnseen(listOf(A))
        backgroundScope.launch { rig.host.broadcast(frame(1)) }
        repeat(5) { rig.joinUnseen(listOf(A)) }
        val whileStalled = rig.ply(A).announced.toList()
        stall.complete(Unit)
        runCurrent()
        val firstPeer = rig.ply(A).sent.first().first
        val toFirstPeer = rig.ply(A).sent.filter { it.first == firstPeer }.map { it.second }
        assertAll(
            { assertEquals(6, whileStalled.toSet().size, "one for each link") },
            { assertEquals(whileStalled.toSet().size, whileStalled.size, "and only one begun on each") },
            { assertIs<PlyFrame.Announce>(toFirstPeer.first(), "who we are, before what we say") },
            { assertEquals(2, toFirstPeer.count { it is PlyFrame.Announce }, "the later five are one") },
        )
    }

    // ── flush, detach and close ───────────────────────────────────────────────

    @Test
    fun aFlushWaitsForTheCopiesThatNobodyElseWaitsFor(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val stall = CompletableDeferred<Unit>()
        rig.ply(A).beforeSend = { stall.await() }
        rig.host.broadcast(frame(1))
        val timedOut = rig.host.flush(1.seconds)
        val flush = async { rig.host.flush(Duration.INFINITE) }
        runCurrent()
        val waited = flush.isActive
        rig.ply(A).beforeSend = {}
        stall.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(FlushOutcome.TimedOut, timedOut) },
            { assertTrue(waited, "the stalled ply still holds a copy") },
            { assertEquals(FlushOutcome.Drained, flush.getCompleted()) },
            { assertEquals(listOf(1), rig.ply(A).taken) },
        )
    }

    @Test
    fun aPlyThatIsDetachedLetsItsCallersGo(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A))
        rig.ply(A).beforeSend = { NEVER.await() }
        val sending = async { rig.host.broadcast(frame(1)) }
        val flush = async { rig.host.flush(Duration.INFINITE) }
        runCurrent()
        val waited = sending.isActive && flush.isActive
        rig.plies.value = listOf(B)
        runCurrent()
        assertAll({ assertTrue(waited) }, { assertTrue(sending.isCompleted) }, { assertTrue(flush.isCompleted) })
    }

    @Test
    fun closingLetsItsCallersGoAndDoesNotBlameThePeer(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A, B))
        for (ply in listOf(A, B)) rig.ply(ply).beforeSend = { NEVER.await() }
        val broadcast = async { runCatchingCancellable { rig.host.broadcast(frame(1)) } }
        val sendTo = async { runCatchingCancellable { rig.host.sendTo(member.id, frame(2)) } }
        runCurrent()
        rig.host.close()
        runCurrent()
        val refusal = sendTo.getCompleted().exceptionOrNull()
        assertAll(
            { assertTrue(broadcast.isCompleted) },
            { assertIs<IllegalStateException>(refusal) },
            { assertFalse(refusal is PeerNotConnected, "the seam closed, and the peer did not leave") },
        )
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun TestScope.rig(): Rig = Rig(this).apply { open() }

    private class Member(val seam: Seam) {
        val id: PeerId get() = seam.selfId
        val heard = mutableListOf<Int>()

        /** Its id on ply A, when that is its only ply. */
        val transportId: PeerId get() = PeerId(id.value.removePrefix("composite-"))
    }

    /** One host on plies [A] and [B]. The test holds, fails or records what the host sends on each. */
    private class Rig(private val test: TestScope) {
        private val fabrics = listOf(A, B).associateWith { InMemoryLoom() }
        private val hosts = fabrics.mapValues { (_, loom) -> HostPly(loom, test) }
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val plies = MutableStateFlow(listOf(A, B))
        lateinit var host: Seam
            private set

        fun ply(id: PlyId): HostPly = hosts.getValue(id)

        suspend fun open() {
            val desired = MutableStateFlow(plies.value.map { it to ply(it) })
            test.backgroundScope.launch { plies.collect { ids -> desired.value = ids.map { it to ply(it) } } }
            host = CompositeLoom(desired, dispatcher = dispatcher).host(Pattern("host"))
            test.runCurrent()
        }

        suspend fun join(on: List<PlyId>): Member = joinUnseen(on).also {
            check(it.id in host.peers.value) { "rig: the host never saw the joiner" }
        }

        suspend fun joinUnseen(on: List<PlyId>): Member {
            val seam = CompositeLoom(on.map { it to fabrics.getValue(it) }, dispatcher = dispatcher).join(InMemoryTag("join"))
            val member = Member(seam)
            test.backgroundScope.launch { seam.incoming.collect { member.heard += it.toByteArray().last().toInt() } }
            test.runCurrent()
            return member
        }
    }

    private class HostPly(private val loom: InMemoryLoom, private val test: TestScope) : Loom by loom {
        var beforeSend: suspend (PeerId) -> Unit = {}
        var beforeAnnouncement: suspend () -> Unit = {}
        var inTransit: CompletableDeferred<Unit>? = null

        /** Every frame this ply took, and for whom. */
        val sent = mutableListOf<Pair<PeerId, PlyFrame>>()

        /** Whom this ply was asked to give an announcement. */
        val announced = mutableListOf<PeerId>()

        /** The data frames this ply took, by their last byte. */
        val taken: List<Int> get() = sent.mapNotNull { (_, frame) -> (frame as? PlyFrame.Data)?.payload?.last()?.toInt() }

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val seam = loom.weave(rendezvous)
            return object : Seam by seam {
                override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                    val frame = PlyFrame.decode(payload)
                    if (frame is PlyFrame.Data) {
                        beforeSend(peer)
                    } else {
                        announced += peer
                        beforeAnnouncement()
                    }
                    sent += peer to frame
                    val transit = inTransit.takeIf { frame is PlyFrame.Data } ?: return seam.sendTo(peer, payload)
                    test.backgroundScope.launch {
                        transit.await()
                        seam.sendTo(peer, payload)
                    }
                }
            }
        }
    }

    private companion object {
        val A = PlyId("a")
        val B = PlyId("b")
        val NEVER = CompletableDeferred<Unit>()
        fun frame(n: Int, size: Int = 1) = ByteArray(size).also { it[size - 1] = n.toByte() }
    }
}
