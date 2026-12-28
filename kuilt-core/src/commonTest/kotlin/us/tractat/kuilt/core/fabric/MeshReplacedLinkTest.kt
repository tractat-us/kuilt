@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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

    /** A hub that the peer has reached twice: [old] was replaced by [new] at time zero. */
    private class Rig(scope: TestScope, val old: Connection, val new: Connection, val ended: List<Pair<MeshDisplacement.Outcome, Long>>, hub: Mesh) {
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

    private suspend fun TestScope.rig(sentBefore: Int = 0): Rig {
        val ended = mutableListOf<Pair<MeshDisplacement.Outcome, Long>>()
        var from = 0L
        val hub = hubMesh(
            LinkMemory(PeerId("hub")), emptyList(), StandardTestDispatcher(testScheduler), Random(0),
            onDisplacement = { if (it is MeshDisplacement.Drained) ended += it.outcome to currentTime - from },
        )
        val old = join(hub, 0xFF, reports = sentBefore == 0)
        repeat(sentBefore) { hub.broadcast(byteArrayOf(it.toByte())) }
        val new = join(hub, 0, reports = true)
        from = currentTime
        runCurrent()
        assertNull(ended.firstOrNull(), "rig: the old link is still open")
        return Rig(this, old, new, ended, hub).also { runCurrent() }
    }

    /** Opens a link from a peer that draws a nonce of this byte. The lower one wins. Returns the peer's end, which [reports] what it gets. */
    private fun TestScope.join(hub: Mesh, nonce: Int, reports: Boolean): Connection {
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        backgroundScope.launch {
            theirs.greetMesh(PeerId("a"), ByteArray(ReplaceableSettings.NONCE_BYTES) { nonce.toByte() })
            var pieces = 0L
            theirs.incoming.collect { if (reports && it.first() == PIECE) theirs.send(PacedFrame.report(++pieces)) }
        }
        runCurrent()
        return theirs
    }

    /** The tag of a frame in one piece, which is all that these hubs send. */
    private val PIECE = PacedFrame.piece(byteArrayOf(0), 0, 1).first()

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
