@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A session of two whose far end does not read holds 4 MiB of what was sent, and from there on a sender waits (#4834).
 * The queue is a mesh's, and `MeshPeerQueueTest` has the rest of its rules.
 */
class LinkSeamFullQueueTest {
    private val remote = PeerId("remote")

    @Test
    fun aBroadcastWaitsOnceTheQueueHoldsItsLimit() = runTest { senderWaits { broadcast(it) } }

    @Test
    fun aSendToWaitsOnceTheQueueHoldsItsLimit() = runTest { senderWaits { sendTo(remote, it) } }

    private suspend fun TestScope.senderWaits(send: suspend Seam.(ByteArray) -> Unit) {
        val far = FarEnd()
        val seam = seamOver(far)
        var returned = 0
        val sender = launch { repeat(FULL + 4) { seam.send(slab(it)); returned++ } }
        runCurrent()
        val before = returned
        far.takes(1)
        runCurrent()
        val afterOne = returned
        far.takesAll()
        runCurrent()
        assertAll(
            { assertEquals(FULL, before, "the next has no room") },
            { assertEquals(FULL + 1, afterOne, "one has gone, so one more has room") },
            { assertTrue(sender.isCompleted) },
            { assertEquals(List(FULL + 4) { it }, far.heard, "nothing is lost, and the order is kept") },
        )
        seam.close()
    }

    /** A tiny frame costs far more memory than its bytes, so each counts for 128 more. */
    @Test
    fun tinyFramesHaveTheLimitToo() = runTest {
        val seam = seamOver(FarEnd())
        var returned = 0
        val sender = launch { repeat(100_000) { seam.broadcast(byteArrayOf(0)); returned++ } }
        runCurrent()
        assertEquals(LIMIT / (1 + QUEUED_FRAME_OVERHEAD_BYTES), returned)
        sender.cancelAndJoin()
        seam.close()
    }

    @Test
    fun aFrameLargerThanTheLimitGoesOnceTheQueueIsEmpty() = runTest {
        val far = FarEnd()
        val seam = seamOver(far)
        seam.broadcast(byteArrayOf(0))
        val large = async { seam.broadcast(ByteArray(LIMIT + 1) { 1 }) }
        val next = async { seam.broadcast(byteArrayOf(2)) }
        runCurrent()
        val behindAnother = large.isActive to next.isActive
        far.takes(1)
        runCurrent()
        val alone = large.isActive to next.isActive
        far.takesAll()
        runCurrent()
        assertAll(
            { assertEquals(true to true, behindAnother, "neither passes the other") },
            { assertEquals(false to true, alone, "it fills the queue by itself") },
            { assertEquals(listOf(0, 1, 2), far.heard) },
        )
        seam.close()
    }

    /** What had room when the flush began has to go. A sender that still waits for room has not been told that its frame is accepted. */
    @Test
    fun aFlushOfAFullQueueWaitsForWhatIsInIt() = runTest {
        val far = FarEnd()
        val seam = seamOver(far)
        val senders = fillAndWait(seam)
        val timedOut = seam.flush(1.seconds)
        val flush = async { seam.flush(Duration.INFINITE) }
        far.takes(FULL - 1)
        runCurrent()
        val oneLeft = flush.isActive
        far.takes(1)
        runCurrent()
        assertAll(
            { assertEquals(FlushOutcome.TimedOut, timedOut) },
            { assertTrue(oneLeft, "one of them has not gone") },
            { assertTrue(flush.isCompleted, "all that was accepted has gone") },
            { assertEquals(List(FULL) { it }, far.heard) },
            { assertTrue(senders.all { it.isCompleted }, "and the senders have found room behind it") },
        )
        assertEquals(FlushOutcome.Drained, flush.await())
        seam.close()
    }

    /** Behind a frame that does not go, a loop of flushes that time out would otherwise fill the memory. */
    @Test
    fun flushesThatGiveUpDoNotPileUp() {
        val outbox = PeerOutbox(LIMIT)
        val wakes = Wakeups()
        outbox.offer(PeerOutbox.Frame(byteArrayOf(0)), wakes)
        val first = outbox.barrier(wakes)
        val second = outbox.barrier(wakes)
        outbox.offer(PeerOutbox.Frame(byteArrayOf(1)), wakes)
        assertAll(
            { assertSame(first, second, "nothing was queued in between") },
            { assertNotSame(first, outbox.barrier(wakes), "this one is for the second frame too") },
        )
    }

    /** They share one place in the queue, and one that gives up takes it from nobody. */
    @Test
    fun aFlushThatIsCancelledLeavesTheOthersWaiting() = runTest {
        val far = FarEnd()
        val seam = seamOver(far)
        seam.broadcast(byteArrayOf(0))
        val flushes = List(1_000) { async { seam.flush(Duration.INFINITE) } }
        runCurrent()
        val stays = flushes[500]
        (flushes - stays).forEach { it.cancelAndJoin() }
        runCurrent()
        val waits = stays.isActive
        far.takesAll()
        runCurrent()
        assertAll(
            { assertTrue(waits, "its frame has not gone") },
            { assertTrue(stays.isCompleted, "and now it has") },
        )
        assertEquals(FlushOutcome.Drained, stays.await())
        seam.close()
    }

    @Test
    fun aCloseWithAFullQueueDropsItAndLetsEverySenderGo() = runTest {
        val far = FarEnd()
        val seam = seamOver(far)
        val senders = fillAndWait(seam)
        val flush = async { seam.flush(Duration.INFINITE) }
        runCurrent()
        val waiting = senders.all { it.isActive } && flush.isActive

        seam.close()
        far.takesAll()
        runCurrent()

        assertAll(
            { assertTrue(waiting, "rig: they wait") },
            { assertTrue(senders.all { it.isCompleted } && flush.isCompleted) },
            { assertEquals(emptyList(), far.heard, "a close does not drain") },
        )
        val ends = senders.map { it.await().exceptionOrNull() }
        assertTrue(ends.all { it is SeamTorn }, "a frame that was not sent is not reported as sent: $ends")
        assertIs<FlushOutcome.Failed>(flush.await())
    }

    /** The one that leaves was at the head, and it alone had no room. */
    @Test
    fun aSenderThatIsCancelledWhileItWaitsTakesItsFrameAlong() = runTest {
        val far = FarEnd()
        val seam = seamOver(far)
        repeat(FULL - 1) { seam.broadcast(slab(it)) }
        val leaves = launch { seam.sendTo(remote, ByteArray(2 * SLAB) { GONE }) }
        val stays = launch { seam.broadcast(slab(FULL)) }
        runCurrent()
        val before = leaves.isActive to stays.isActive

        leaves.cancelAndJoin()
        runCurrent()
        val after = stays.isActive
        far.takesAll()
        runCurrent()

        assertAll(
            { assertEquals(true to true, before, "rig: both wait, the second behind the first") },
            { assertEquals(false, after, "the second has room once the first has left") },
            { assertEquals(List(FULL - 1) { it } + FULL, far.heard) },
        )
        seam.close()
    }

    /** [FULL] frames that have room, and one `broadcast` and one `sendTo` that wait. */
    private suspend fun TestScope.fillAndWait(seam: Seam) = run {
        repeat(FULL) { seam.broadcast(slab(it)) }
        val senders = listOf(
            async { runCatchingCancellable { seam.broadcast(slab(FULL)) } },
            async { runCatchingCancellable { seam.sendTo(remote, slab(FULL + 1)) } },
        )
        runCurrent()
        senders
    }

    private fun TestScope.seamOver(far: FarEnd): Seam =
        identified(far, PeerId("self"), remote, StandardTestDispatcher(testScheduler))

    /** A frame of which [FULL] are exactly the limit. */
    private fun slab(id: Int) = ByteArray(SLAB) { id.toByte() }

    /** Takes a frame only when the test lets it. */
    private class FarEnd : Connection {
        private val room = MutableStateFlow(0)
        private val ended = CompletableDeferred<Unit>()

        /** The first byte of each frame. */
        val heard = mutableListOf<Int>()

        override val traits: LinkTraits = testLinkTraits(flush = Flush.Confirms { FlushOutcome.Drained })
        override val incoming: Flow<ByteArray> = flow { ended.await() }

        fun takes(frames: Int) {
            room.value += frames
        }

        fun takesAll() {
            room.value = Int.MAX_VALUE
        }

        override suspend fun send(frame: ByteArray) {
            room.first { it > heard.size }
            check(!ended.isCompleted) { "closed" }
            heard += frame.first().toInt()
        }

        override suspend fun close() {
            ended.complete(Unit)
        }

        override suspend fun abort(): Unit = close()
    }

    private companion object {
        const val LIMIT = DEFAULT_MESH_MAX_QUEUED_BYTES
        const val FULL = 8
        const val SLAB = LIMIT / FULL - QUEUED_FRAME_OVERHEAD_BYTES
        const val GONE: Byte = 99
    }
}
