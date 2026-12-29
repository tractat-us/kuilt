@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * When a mesh ends a link that another has replaced (#4572). `docs/architecture/nw-send.md`, *When a replaced link is cut*,
 * has the rule. The far end is played by hand, so that a test decides what is on the old link and when.
 */
class MeshReplacedLinkTest {

    /** 5 pieces at 3 s each. The far end has said goodbye behind them. */
    @Test
    fun aSlowLinkIsNotCutInTheMiddleOfAFrame(): TestResult = test {
        val rig = rig()
        val frame = ByteArray(4 * MAX_PIECE_BYTES + 100) { 5 }
        rig.sendInPieces(rig.old, frame, every = 3)
        rig.old.send(meshGoodbye())
        runCurrent()
        assertAll(
            { assertEquals(listOf(frame.size), rig.got, "the whole frame") },
            { assertEquals(listOf(MeshDisplacement.Outcome.Goodbye to 12_000L), rig.ended) },
        )
    }

    /** Its peer is there, and a detector has to see that while the last frame on the old link takes its time (#3620). */
    @Test
    fun whatComesOnAReplacedLinkCounts(): TestResult = test {
        val rig = rig()
        val peer = (rig.hub.peers.value - rig.hub.selfId).single()
        val before = checkNotNull(rig.hub.arrivedFrom(peer))
        backgroundScope.launch { rig.sendInPieces(rig.old, ByteArray(4 * MAX_PIECE_BYTES + 100), every = 3) }
        advanceTimeBy(4.seconds)
        runCurrent()
        val grown = checkNotNull(rig.hub.arrivedFrom(peer)) - before
        assertAll(
            { assertEquals(emptyList(), rig.got, "rig: the frame is still on its way") },
            { assertTrue(grown >= 2L * MAX_PIECE_BYTES, "two pieces have come, and it counted $grown bytes") },
        )
    }

    @Test
    fun aFarEndThatStopsInTheMiddleOfAFrameIsLetGoAtTheStallBound(): TestResult = test {
        val rig = rig()
        rig.old.send(PacedFrame.piece(MeshWire.encodeData(ByteArray(2 * MAX_PIECE_BYTES)), 0, MAX_PIECE_BYTES))
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.LinkLoss to 10_000L), rig.ended)
    }

    @Test
    fun aReplacedLinkIsCutAfterThirtySecondsWhateverGoesOnThere(): TestResult = test {
        val rig = rig()
        backgroundScope.launch { rig.sendInPieces(rig.old, ByteArray(40 * MAX_PIECE_BYTES), every = 3) }
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.Bound to 30_000L), rig.ended)
    }

    /** They say that the far end has not heard of the new link. The end of the old one is what tells it. */
    @Test
    fun wholeFramesDoNotKeepAReplacedLink(): TestResult = test {
        val rig = rig()
        backgroundScope.launch {
            while (true) {
                rig.old.send(meshData(byteArrayOf(1)))
                delay(300.milliseconds)
            }
        }
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.Bound to 2_000L), rig.ended)
    }

    /** Both goodbyes are through. A close now could drop what is still on its way. */
    @Test
    fun aReplacedLinkStaysUntilWhatWasSentOnItIsRead(): TestResult = test {
        val rig = rig(sentBefore = 3)
        rig.old.send(meshGoodbye())
        advanceTimeBy(5.seconds)
        runCurrent()
        val before = rig.ended.toList()
        rig.old.send(PacedFrame.report(2))
        advanceTimeBy(1.seconds)
        runCurrent()
        val oneMissing = rig.ended.toList()
        rig.old.send(PacedFrame.report(3))
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "nothing is reported") },
            { assertEquals(emptyList(), oneMissing, "one frame is not reported") },
            { assertEquals(listOf(MeshDisplacement.Outcome.Goodbye to 6_000L), rig.ended, "our own goodbye need not be") },
        )
    }

    /** Nothing was under way on it. The peer's new link is not held back for the whole stall bound. */
    @Test
    fun aDeadLinkIsCutAfterTwoSeconds(): TestResult = test {
        val rig = rig()
        rig.new.send(meshData(byteArrayOf(1, 2)))
        advanceTimeBy(1_999.milliseconds)
        runCurrent()
        val before = rig.got.toList()
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the new link's frame waits") },
            { assertEquals(listOf(2), rig.got) },
            { assertEquals(listOf(MeshDisplacement.Outcome.Bound to 2_000L), rig.ended) },
        )
    }

    /** The peer has said goodbye on the new link. Nothing waits for the app of this peer mesh meanwhile, so the app has not stopped. */
    @Test
    fun aPeerMeshReadsASlowOldLinkToItsEndBeforeItEnds(): TestResult = test {
        val rig = rig(endsWithItsLastPeer = true)
        val frame = ByteArray(4 * MAX_PIECE_BYTES + 100) { 5 }
        backgroundScope.launch {
            rig.sendInPieces(rig.old, frame, every = 3)
            rig.old.close()
        }
        rig.new.send(meshData(byteArrayOf(1, 2)))
        rig.new.close()
        advanceTimeBy(11_999.milliseconds)
        runCurrent()
        val before = rig.hub.state.value
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertAll(
            { assertEquals(SeamState.Woven, before) },
            { assertEquals(listOf(frame.size, 2), rig.got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.hub.state.value) },
        )
    }

    // ── the far end says that it has no link to us that it trusts ──

    /** The peer let us go, and we had written on the old link. Were it kept for the stall bound, the new one would wait for 10 s. */
    @Test
    fun aDeadLinkWithFramesOutIsLetGoAfterTwoSeconds(): TestResult = test {
        val rig = rig(sentBefore = 3, inDoubt = true)
        rig.new.send(meshData(byteArrayOf(1, 2)))
        advanceTimeBy(1_999.milliseconds)
        runCurrent()
        val before = rig.got.toList()
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the new link's frame waits") },
            { assertEquals(listOf(2), rig.got) },
            { assertEquals(listOf(MeshDisplacement.Outcome.LinkLoss to 2_000L), rig.ended) },
        )
    }

    @Test
    fun aDeadLinkHasTheTimeThatTheLimitsSay(): TestResult = test {
        val rig = rig(sentBefore = 3, inDoubt = true, limits = MeshLimits(drainBound = 5.seconds))
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.LinkLoss to 5_000L), rig.ended)
    }

    /** The far end doubted a healthy link. */
    @Test
    fun aSlowLinkThatShowsAReportInTimeIsKept(): TestResult = test {
        val rig = rig(sentBefore = 3, inDoubt = true)
        for (count in 1L..3L) {
            delay(1_800.milliseconds)
            rig.old.send(PacedFrame.report(count))
        }
        rig.old.send(meshGoodbye())
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.Goodbye to 5_400L), rig.ended)
    }

    @Test
    fun oneReportGivesALinkItsFullTimeAgain(): TestResult = test {
        val rig = rig(sentBefore = 3, inDoubt = true)
        delay(1_800.milliseconds)
        rig.old.send(PacedFrame.report(1))
        delay(9.seconds)
        rig.old.send(PacedFrame.report(3))
        rig.old.send(meshGoodbye())
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.Goodbye to 10_800L), rig.ended)
    }

    @Test
    fun reportsDoNotKeepALinkPastThirtySeconds(): TestResult = test {
        val rig = rig(sentBefore = 40, inDoubt = true)
        backgroundScope.launch {
            for (count in 1L..40L) {
                delay(1_800.milliseconds)
                rig.old.send(PacedFrame.report(count))
            }
        }
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.Bound to 30_000L), rig.ended)
    }

    /** Two links are draining when the far end says so. The older one holds back both of the others. */
    @Test
    fun everyOlderLinkHasTwoSeconds(): TestResult = test {
        val rig = rig(sentBefore = 3, newNonce = 1)
        val newest = join(rig.hub, 0, reports = true, inDoubt = true)
        newest.send(meshData(byteArrayOf(1, 2)))
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(listOf(2), rig.got)
    }

    /** The link in between is lost, so the newest replaces nothing. */
    @Test
    fun anOlderLinkHasTwoSecondsWhenTheNewestReplacesNone(): TestResult = test {
        val rig = rig(sentBefore = 3)
        rig.new.close()
        runCurrent()
        assertEquals(emptySet(), rig.hub.peers.value - rig.hub.selfId, "rig: the live link is lost")
        val newest = join(rig.hub, 0, reports = true, inDoubt = true)
        newest.send(meshData(byteArrayOf(1, 2)))
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(listOf(2), rig.got)
    }

    /** The old link has shown that it is alive, and the next link says nothing new. */
    @Test
    fun aLaterLinkThatSaysNothingOfTheKindIsNoNewDoubt(): TestResult = test {
        val rig = rig(sentBefore = 3, inDoubt = true, newNonce = 1)
        rig.old.send(PacedFrame.report(1))
        runCurrent()
        join(rig.hub, 0, reports = true)
        advanceTimeBy(5.seconds)
        runCurrent()
        // The link in between never says goodbye.
        assertEquals(listOf(MeshDisplacement.Outcome.Bound to 2_000L), rig.ended)
    }

    /**
     * Two first links cross. The far end says on the second that it has no link, since the first was not open there yet. That one is
     * healthy, and is not doubted.
     */
    @Test
    fun aFirstLinkThatIsReplacedByOneThatCrossesItIsNotInDoubt(): TestResult = test {
        val ended = mutableListOf<Pair<MeshDisplacement.Outcome, Long>>()
        val hub = testMesh("hub", onEvent = { if (it is MeshDisplacement.Drained) ended += it.outcome to currentTime })
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(PeerId("a"), meshNonce(0), LinkStanding.NEW)
        backgroundScope.launch { hub.addLink(mine) }
        theirs.send(hello)
        runCurrent()
        join(hub, 0xFF, reports = false)
        hub.sendTo(PeerId("a"), byteArrayOf(1))
        theirs.send(open)
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(MeshDisplacement.Outcome.LinkLoss to 10_000L), ended, "it has the full stall bound for its report")
    }

    // ── two links that open at one moment ──

    /**
     * The far end had the losing link first, and wrote 0 and 1 there. The winner's bytes get here before them. Nobody can know by then that
     * the other link has frames, so 2 is with the app already. It is the one case in which frames change places, and `peerMesh` says so.
     */
    @Test
    fun framesOfAFirstLinkThatLosesComeLateIfTheWinnerIsHereFirst(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (loser, winner) = greeting(hub, LinkStanding.NEW, 0x50, 0)
        winner.open(2)
        loser.open(0, 1)
        winner.link.send(meshData(byteArrayOf(3)))
        loser.link.send(meshGoodbye())
        runCurrent()
        assertEquals(listOf(2, 0, 1, 3), got)
    }

    /** The same over an old link that is healthy: both ends doubt it at one moment, and dial. */
    @Test
    fun framesOfARedialThatLosesComeLateIfTheWinnerIsHereFirst(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (old) = greeting(hub, LinkStanding.NEW, 0x50)
        old.open(0)
        val (loser, winner) = greeting(hub, LinkStanding(number = 1, trustsNoLink = true), 0x50, 0)
        old.link.send(meshGoodbye())
        winner.open(3)
        loser.open(1, 2)
        assertEquals(listOf(0, 3, 1, 2), got)
    }

    /** Three links are open. The one that opened last lost to the newest, and is newer than the oldest. So its frames wait for the oldest's. */
    @Test
    fun aLinkThatLosesHasItsPlaceBehindTheOlderOnes(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (oldest) = greeting(hub, TRUSTING, 0x50)
        oldest.open(0)
        val (newest) = greeting(hub, TRUSTING, 0)
        newest.open(3)
        val (between) = greeting(hub, TRUSTING, 0x40)
        between.open(2)
        oldest.link.send(meshData(byteArrayOf(1)))
        oldest.link.send(meshGoodbye())
        runCurrent()
        between.link.send(meshGoodbye())
        runCurrent()
        assertEquals(listOf(0, 1, 2, 3), got)
    }

    /** The far end of a link on which the hub waits for [open]. */
    private class Greeting(private val scope: TestScope, val link: Connection, private val open: ByteArray) {
        /** Lets the link open, with [frames] right behind. */
        suspend fun open(vararg frames: Int) {
            link.send(open)
            frames.forEach { link.send(meshData(byteArrayOf(it.toByte()))) }
            scope.runCurrent()
        }
    }

    /** A link for each of [nonces], and all of them wait at once. */
    private suspend fun TestScope.greeting(hub: Mesh, standing: LinkStanding, vararg nonces: Int): List<Greeting> = nonces.map { nonce ->
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(PeerId("a"), meshNonce(nonce.toByte()), standing)
        backgroundScope.launch { hub.addLink(mine) }
        theirs.send(hello)
        runCurrent()
        Greeting(this, theirs, open)
    }

    private fun TestScope.got(hub: Mesh): List<Int> =
        mutableListOf<Int>().also { got -> backgroundScope.launch { hub.incoming.collect { got += it.toByteArray().single().toInt() } } }

    /**
     * **What the rule can cost.** The far end doubts its old link to us and dials again. That link is healthy and full, and its app takes
     * nothing for 3 s. The link is cut after 2 s, and what had been handed over and not reported is lost. That is a window at most.
     */
    @Test
    fun aHealthyLinkWhoseAppPausesLosesOneWindowAtMost(): TestResult = test {
        val run = pausingApp(inDoubt = true)
        assertAll(
            { assertEquals((1..6).toList(), run.takenOnOld, "what its app had taken before") },
            { assertEquals((7..22).toList(), run.lost, "handed over and never reported") },
            { assertTrue(run.lost.sumOf { run.weight } <= LinkWindow.DEFAULT.bytes, "a window at most") },
            { assertTrue((run.lost.size + 1) * run.weight > LinkWindow.DEFAULT.bytes, "rig: the window was full") },
            { assertEquals((23..30).toList(), run.takenOnNew, "23 was never handed over, so it goes on the new link") },
            { assertEquals(emptyList(), run.refused) },
        )
    }

    /** The same far end, and it doubts nothing. This is what [aHealthyLinkWhoseAppPausesLosesOneWindowAtMost] is to be compared with. */
    @Test
    fun aHealthyLinkWhoseAppPausesLosesNothingWhenNobodyDoubtsIt(): TestResult = test {
        val run = pausingApp(inDoubt = false)
        assertAll(
            { assertEquals((1..23).toList(), run.takenOnOld) },
            { assertEquals(emptyList(), run.lost) },
            { assertEquals(emptyList(), run.refused) },
            { assertEquals((24..30).toList(), run.takenOnNew) },
        )
    }

    /** @property weight what one of its frames counts for in the window. */
    private class PausingApp(val takenOnOld: List<Int>, val takenOnNew: List<Int>, val lost: List<Int>, val refused: List<Int>, val weight: Long)

    /**
     * We send 1 to 30, each once the one before it was handed over. The far app takes six, and then nothing until 3 s after its new link
     * is there. A cut link's frames that it has not taken are gone, as with a transport that throws its buffers away.
     */
    private suspend fun TestScope.pausingApp(inDoubt: Boolean): PausingApp {
        val hub = testMesh("hub")
        val arrived = ArrayDeque<Int>()
        var cut = false
        val old = join(hub, 0xFF, reports = false, onEnd = { cut = true }) { arrived += it }
        val handedOver = mutableListOf<Int>()
        val refused = mutableListOf<Int>()
        val payload = 16 * 1024 - PIECE_OVERHEAD_BYTES - MeshWire.TYPE_BYTES
        val takenOnOld = mutableListOf<Int>()
        suspend fun appTakes(count: Int) = repeat(count) {
            takenOnOld += arrived.removeFirstOrNull() ?: return@repeat
            old.send(PacedFrame.report(takenOnOld.size.toLong()))
            runCurrent()
        }
        val sending = backgroundScope.launch {
            for (n in 1..30) {
                try {
                    hub.sendTo(PeerId("a"), ByteArray(payload) { n.toByte() })
                    handedOver += n
                } catch (_: PeerNotConnected) {
                    refused += n
                }
            }
        }
        runCurrent()
        appTakes(6)
        val takenOnNew = mutableListOf<Int>()
        join(hub, 0, reports = true, inDoubt = inDoubt) { takenOnNew += it }
        delay(3.seconds)
        runCurrent()
        if (!cut) while (arrived.isNotEmpty()) appTakes(1)
        runCurrent()
        assertTrue(sending.isCompleted, "rig: all were sent")
        return PausingApp(takenOnOld, takenOnNew, handedOver - takenOnOld - takenOnNew, refused, pieceWeight(payload + MeshWire.TYPE_BYTES))
    }

    /** A hub that the peer has reached twice: [old] was replaced by [new] at time zero. */
    private class Rig(scope: TestScope, val old: Connection, val new: Connection, val ended: List<Pair<MeshDisplacement.Outcome, Long>>, val hub: Mesh) {
        /** The size of each frame that the app got. */
        val got = mutableListOf<Int>()

        init {
            scope.backgroundScope.launch { hub.incoming.collect { got += it.payloadSize } }
        }

        /** The first piece goes at once. */
        suspend fun sendInPieces(link: Connection, payload: ByteArray, every: Int) {
            val frame = MeshWire.encodeData(payload)
            for (from in frame.indices step MAX_PIECE_BYTES) {
                if (from > 0) delay(every.seconds)
                link.send(PacedFrame.piece(frame, from, minOf(from + MAX_PIECE_BYTES, frame.size)))
            }
        }
    }

    private suspend fun TestScope.rig(sentBefore: Int = 0, inDoubt: Boolean = false, newNonce: Int = 0, endsWithItsLastPeer: Boolean = false, limits: MeshLimits = MeshLimits()): Rig {
        val ended = mutableListOf<Pair<MeshDisplacement.Outcome, Long>>()
        var from = 0L
        val hub = testMesh("hub", endsWithItsLastPeer = endsWithItsLastPeer, limits = limits, onEvent = { if (it is MeshDisplacement.Drained) ended += it.outcome to currentTime - from })
        val old = join(hub, 0xFF, reports = sentBefore == 0)
        repeat(sentBefore) { hub.sendTo(PeerId("a"), byteArrayOf(it.toByte())) }
        val new = join(hub, newNonce, reports = true, inDoubt = inDoubt)
        from = currentTime
        runCurrent()
        assertNull(ended.firstOrNull(), "rig: the old link is still open")
        return Rig(this, old, new, ended, hub).also { runCurrent() }
    }

    /**
     * Opens a link from a peer that draws a nonce of this byte. The lower one wins, unless the peer says that it trusts no link of ours ([inDoubt]).
     * Returns the peer's end, which [reports] what it gets. [onFrame] is given the first byte of each payload.
     */
    private fun TestScope.join(
        hub: Mesh,
        nonce: Int,
        reports: Boolean,
        inDoubt: Boolean = false,
        onEnd: () -> Unit = {},
        onFrame: (Int) -> Unit = {},
    ): Connection {
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        backgroundScope.launch {
            theirs.greetMesh(PeerId("a"), ByteArray(ReplaceableSettings.NONCE_BYTES) { nonce.toByte() }, LinkStanding(number = 0, trustsNoLink = inDoubt))
            var pieces = 0L
            theirs.incoming.collect {
                if (it.first() != PIECE) return@collect
                it.getOrNull(PacedFrame.TAG_BYTES + MeshWire.TYPE_BYTES)?.let { first -> onFrame(first.toInt()) }
                if (reports) theirs.send(PacedFrame.report(++pieces))
            }
            onEnd()
        }
        runCurrent()
        return theirs
    }

    /** The tag of a frame in one piece, which is all that these hubs send. */
    private val PIECE = PacedFrame.piece(byteArrayOf(0), 0, 1).first()

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
