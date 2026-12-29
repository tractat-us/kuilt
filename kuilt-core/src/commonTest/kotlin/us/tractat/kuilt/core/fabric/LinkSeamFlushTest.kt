package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What only [LinkSeam]'s own internals can show about `flush`: the states `SeamConformanceSuite`
 * cannot build generically, since it does not know this seam has an outbox.
 *
 * The suite's `Holdable` arm proves the barrier. These are the edges where it could wedge or lie.
 */
class LinkSeamFlushTest {
    private val self = PeerId("self")
    private val remote = PeerId("remote")

    private fun TestScope.seamOver(conn: Connection): Seam =
        identified(conn, self, remote, StandardTestDispatcher(testScheduler))

    /** A connection that has not described what a returning `send` means proves nothing. */
    @Test
    fun aConnectionThatCannotTellMakesTheSeamSayUnsupported() = runTest {
        val conn = FlushTestConnection()
        val seam = seamOver(conn)
        seam.broadcast(byteArrayOf(1))
        val outcome = seam.flush(Duration.INFINITE)
        assertAll(
            { assertEquals(FlushOutcome.Unsupported, outcome, "the outbox drained, but nothing is proven below it") },
            { assertEquals(1, conn.written, "the barrier did wait for the outbox, so the frame went first") },
        )
        seam.close()
    }

    /**
     * `Seam by inner` forwards `inner`'s answer, so a
     * decorator with a queue of its own has to override `flush` or it claims a drain above that queue.
     */
    @Test
    fun aDecoratorByClassDelegationForwardsTheInnerAnswer() = runTest {
        val seam = seamOver(FlushTestConnection(flushWith = { FlushOutcome.Drained }))
        assertEquals(FlushOutcome.Drained, ClassDelegatingSeam(seam).flush(Duration.INFINITE))
        seam.close()
    }

    /** The seam passes up a failure from below. It must not launder it into a drain. */
    @Test
    fun aConnectionFlushFailureIsReportedAsFailed() = runTest {
        val failure = IllegalStateException("the transport refused")
        val seam = seamOver(FlushTestConnection(flushWith = { throw failure }))
        val outcome = assertIs<FlushOutcome.Failed>(seam.flush(Duration.INFINITE))
        // By message, not identity: coroutines' stack-trace recovery may hand back a copy.
        assertEquals(failure.message, outcome.cause.message)
        seam.close()
    }

    /** `withTimeout` inside a connection's flush mints a cancellation nobody asked for. It is a failure. */
    @Test
    fun aCancellationMintedBelowIsAFailureNotACancellation() = runTest {
        val seam = seamOver(FlushTestConnection(flushWith = { withTimeout(1.milliseconds) { awaitCancellation() } }))
        val outcome = assertIs<FlushOutcome.Failed>(seam.flush(Duration.INFINITE))
        assertIs<CancellationException>(outcome.cause, "rig: the connection really did mint one")
        assertIs<SeamState.Woven>(seam.state.value, "and the seam is untouched")
        seam.close()
    }

    /** A connection stuck in its own flush is still bounded by the seam's timeout. */
    @Test
    fun aStuckConnectionFlushTimesOut() = runTest {
        val seam = seamOver(FlushTestConnection(flushWith = { awaitCancellation() }))
        assertEquals(FlushOutcome.TimedOut, seam.flush(100.milliseconds))
        seam.close()
    }

    /**
     * The writer's own send failing ends the flush, which says why.
     *
     * Reports the send's failure rather than a bare "closed" because that is what a caller needs to
     * read in a log.
     */
    @Test
    fun aFailedWriteEndsAFlushWithThatFailure() = runTest {
        val refusal = IllegalStateException("the peer went away")
        val seam = seamOver(FlushTestConnection(sendWith = { throw refusal }))
        seam.broadcast(byteArrayOf(1))
        val outcome = assertIs<FlushOutcome.Failed>(seam.flush(Duration.INFINITE))
        assertEquals(refusal.message, outcome.cause.message)
    }

    /**
     * A flush of a full outbox ends when the link tears, though the writer never comes back from its send.
     *
     * Unbounded on purpose: a flush that waits for the writer alone trips the suite's backstop rather than timing out into
     * a pass.
     */
    @Test
    fun aFlushOfAFullOutboxEndsWhenTheLinkTears() = runTest {
        val conn = FlushTestConnection(sendWith = { awaitCancellation() })
        val seam = seamOver(conn)
        seam.broadcast(ByteArray(DEFAULT_MESH_MAX_QUEUED_BYTES))
        val parkedSends = List(43) { launch { runCatchingCancellable { seam.broadcast(byteArrayOf(it.toByte())) } } }
        testScheduler.advanceUntilIdle()
        assertTrue(parkedSends.all { it.isActive }, "rig: the outbox is full, so these wait for room")

        val flush = async { seam.flush(Duration.INFINITE) }
        testScheduler.advanceUntilIdle()
        assertTrue(flush.isActive, "rig: the writer is stuck on the first frame")

        conn.remoteEnds()
        testScheduler.advanceUntilIdle()

        assertAll(
            { assertIs<SeamState.Torn>(seam.state.value, "rig: the end of the far stream tore the seam") },
            { assertTrue(flush.isCompleted, "the tear must end the flush; it still waits for the writer") },
        )
        assertIs<FlushOutcome.Failed>(flush.await(), "a torn link cannot say Drained")
        parkedSends.forEach { it.cancelAndJoin() }
    }

    /**
     * A writer whose send returns after a close must not get a flush to say `Drained`.
     *
     * A connection may drop a frame after its own close and return normally, as the in-memory pair does. Here the close comes
     * from inside the second send, and the third frame is still queued.
     */
    @Test
    fun aSendThatReturnsAfterACloseDoesNotConfirmTheBarrier() = runTest {
        val gate = CompletableDeferred<Unit>()
        val sends = atomic(0)
        var seam: Seam? = null
        val conn = FlushTestConnection(
            sendWith = {
                when (sends.incrementAndGet()) {
                    1 -> gate.await()
                    2 -> requireNotNull(seam).close()
                }
            },
            flushWith = { FlushOutcome.Drained },
        )
        seam = seamOver(conn)
        repeat(3) { seam.broadcast(byteArrayOf(1)) }
        val flush = async { seam.flush(Duration.INFINITE) }
        testScheduler.advanceUntilIdle()
        assertTrue(flush.isActive, "rig: the writer is on the first frame")

        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        val outcome = flush.await()
        assertAll(
            { assertIs<SeamState.Torn>(seam.state.value, "rig: the writer closed the seam") },
            { assertEquals(2, sends.value, "nothing is given to a connection that is closed") },
            { assertIs<FlushOutcome.Failed>(outcome, "the third frame went nowhere, so this cannot be Drained") },
        )
    }

    /**
     * Repeated timed-out flushes cost no frames, and do not wedge the seam.
     *
     * What a flush put into the outbox stays there when the flush gives up, so this runs many of
     * them and proves every real frame still goes, in order, once the writer moves.
     */
    @Test
    fun timedOutFlushesLeaveEveryFrameToGoInOrder() = runTest {
        val release = CompletableDeferred<Unit>()
        val conn = FlushTestConnection(sendWith = { release.await() })
        val seam = seamOver(conn)
        seam.broadcast(byteArrayOf(0))
        repeat(DeliveryPolicy.DEFAULT_CAPACITY + 8) {
            assertEquals(FlushOutcome.TimedOut, seam.flush(1.milliseconds))
        }
        val later = launch { seam.broadcast(byteArrayOf(1)) }

        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        later.join()
        assertEquals(listOf<Byte>(0, 1), conn.frames.map { it.single() })
        seam.close()
    }

    /**
     * A close from elsewhere ends a flush whose barrier has passed and which is now asking the connection.
     *
     * A `Connection.flush` owes the same ending, but a seam cannot lean on that: this stage has to answer
     * for a connection that does not keep it. Unbounded on purpose, so a flush that waits on the
     * connection alone stays parked rather than timing out into a pass.
     */
    @Test
    fun aCloseEndsAFlushWaitingOnTheConnection() = runTest {
        val asked = CompletableDeferred<Unit>()
        val seam = seamOver(FlushTestConnection(flushWith = { asked.complete(Unit); awaitCancellation() }))
        val flush = async { seam.flush(Duration.INFINITE) }
        testScheduler.advanceUntilIdle()
        assertAll(
            { assertTrue(asked.isCompleted, "rig: the barrier passed and the connection is being asked") },
            { assertTrue(flush.isActive, "rig: the connection has not answered") },
        )

        seam.close()
        testScheduler.advanceUntilIdle()

        assertTrue(flush.isCompleted, "the close must end the flush; it is still waiting on the connection")
        assertIs<FlushOutcome.Failed>(flush.await(), "a close from elsewhere cannot leave a flush saying Drained")
    }

    /**
     * A send minting a cancellation kills the writer without a tear, and a flush must not wait for a
     * writer that has gone. `Connection.send` is not allowed to do this, but a flush with no timeout is
     * the one place it would turn into a caller stuck forever.
     */
    @Test
    fun aWriterKilledByAMintedCancellationEndsAFlush() = runTest {
        val minted = CancellationException("a send's own withTimeout")
        val seam = seamOver(FlushTestConnection(sendWith = { throw minted }, flushWith = { FlushOutcome.Drained }))
        seam.broadcast(byteArrayOf(1))
        testScheduler.advanceUntilIdle()
        assertIs<SeamState.Woven>(seam.state.value, "rig: the writer died and nothing tore the seam")

        val flush = async { seam.flush(Duration.INFINITE) }
        testScheduler.advanceUntilIdle()

        assertTrue(flush.isCompleted, "the flush is waiting on a writer that has gone")
        val outcome = assertIs<FlushOutcome.Failed>(flush.await())
        assertEquals(minted.message, outcome.cause.message, "and it says what killed the writer")
        seam.close()
    }

    /**
     * The same death, and a send after it, with room in the queue. Nothing tore the seam, and the frame can go nowhere. So the
     * send may not return as if it were accepted.
     */
    @Test
    fun aSendAfterTheWriterWasKilledSaysThatTheSeamIsClosed() = runTest {
        val seam = seamOver(FlushTestConnection(sendWith = { throw CancellationException("a send's own withTimeout") }))
        seam.broadcast(byteArrayOf(1))
        testScheduler.advanceUntilIdle()
        assertIs<SeamState.Woven>(seam.state.value, "rig: the writer died and nothing tore the seam")
        assertFailsWith<SeamTorn> { seam.broadcast(byteArrayOf(2)) }
        seam.close()
    }

    /**
     * Two paths tearing at once: the one that lost the latch closes the connection while the winner is
     * still between publishing `Torn` and finishing up. The frames ahead of the barrier are gone by then,
     * so a flush must already be able to see the tear.
     *
     * The window is real only across threads, but it can be forced on one: an unconfined collector runs
     * on the winner's own stack, inside the state write, where `torn` and the queue are still open. Only `state` says
     * by then that the seam has torn. The writer reads it before it goes on to the barrier, and the flush reads it
     * last. Either is enough here, and this reds without both.
     * `LinkSeamFlushConcurrencyTest` is the same race unforced, on real threads.
     */
    @Test
    fun aFlushCannotConfirmInsideAnotherPathsTear() = runTest {
        val writerStuck = CompletableDeferred<Unit>()
        val conn = FlushTestConnection(sendWith = { writerStuck.await() }, flushWith = { FlushOutcome.Drained })
        val seam = seamOver(conn)
        seam.broadcast(byteArrayOf(1))
        val flush = async { seam.flush(Duration.INFINITE) }
        testScheduler.advanceUntilIdle()
        assertTrue(flush.isActive, "rig: the barrier is behind a frame the writer is stuck on")

        var ranInsideTheTear = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            seam.state.first { it is SeamState.Torn }
            ranInsideTheTear = true
            // The losing path: the remote ends too, so `readLoop` loses the latch and closes the link.
            conn.remoteEnds()
            writerStuck.complete(Unit)
            testScheduler.advanceUntilIdle()
        }
        seam.close()
        testScheduler.advanceUntilIdle()

        assertAll(
            { assertTrue(ranInsideTheTear, "rig: the collector never ran") },
            { assertEquals(1, conn.written, "rig: the send returned after the close") },
        )
        assertIs<FlushOutcome.Failed>(flush.await(), "those frames went nowhere, so this cannot be Drained")
    }

    /**
     * What both reads of `state` rest on, the writer's and the flush's: `Torn` is readable before anything can close the connection,
     * on each of the three paths that close it here. Closing first would open the window that they exist to
     * shut, and on one thread nothing else would notice.
     */
    @Test
    fun everyPathHasTornBeforeItClosesTheConnection() = runTest {
        suspend fun stateAtClose(sendWith: suspend () -> Unit = {}, end: suspend (FlushTestConnection, Seam) -> Unit): List<SeamState> {
            val seen = mutableListOf<SeamState>()
            lateinit var seam: Seam
            val conn = FlushTestConnection(sendWith = sendWith, closeWith = { seen += seam.state.value })
            seam = seamOver(conn)
            testScheduler.advanceUntilIdle()
            end(conn, seam)
            testScheduler.advanceUntilIdle()
            return seen
        }
        val paths = mapOf(
            "a local close" to stateAtClose { _, seam -> seam.close() },
            "the remote ending" to stateAtClose { conn, _ -> conn.remoteEnds() },
            "a failed send, once nothing more comes in" to stateAtClose(sendWith = { error("the link") }) { _, seam -> seam.broadcast(byteArrayOf(1)) },
        )
        assertAll(
            *paths.map { (path, seen) ->
                { assertEquals(listOf(true), seen.map { it is SeamState.Torn }, "$path closes once, already torn") }
            }.toTypedArray(),
        )
    }

    /** A flush on a torn seam answers without touching the connection. */
    @Test
    fun aFlushOnATornSeamNeverAsksTheConnection() = runTest {
        val asked = atomic(0)
        val seam = seamOver(FlushTestConnection(flushWith = { asked.incrementAndGet(); FlushOutcome.Drained }))
        seam.close()
        assertIs<FlushOutcome.Failed>(seam.flush(Duration.INFINITE))
        assertEquals(0, asked.value)
    }

    /**
     * A consumer that has not read everything sends a frame, and the send fails on the link that its peer's close
     * ended. Every frame of the peer's still arrives, so its `Drained` was worth something (#3111).
     */
    @Test
    fun aSendThatFailsCostsNothingThatHadArrived() = runTest {
        val sendsFailed = atomic(0)
        val conn = FlushTestConnection(sendWith = {
            sendsFailed.incrementAndGet()
            throw IllegalStateException("the link the peer's close ended")
        })
        val arrived = burstReadAfterTheConsumerSends(conn)
        assertAll(
            { assertEquals(1, sendsFailed.value, "rig: the consumer's send reached the link and failed") },
            { assertEquals(List(INBOUND_BURST) { it }, arrived, "every frame, in order") },
        )
    }

    /** The link refuses a send and then says nothing, not even that it has ended. The far end hears nothing, so not for long. */
    @Test
    fun aSeamWhoseSendFailedEndsOnceNothingMoreComesIn() = runTest {
        val conn = FlushTestConnection(sendWith = { error("refused") })
        val seam = seamOver(conn)
        backgroundScope.launch { seam.incoming.collect { } }
        seam.broadcast(byteArrayOf(1))
        advanceTimeBy(900.milliseconds)
        conn.arrives(byteArrayOf(1))
        advanceTimeBy(1.seconds)
        val early = seam.state.value
        advanceTimeBy(1.seconds)
        val torn = assertIs<SeamState.Torn>(seam.state.value)
        assertAll(
            { assertEquals(SeamState.Woven, early, "something still came in") },
            { assertEquals("refused", (torn.reason as? CloseReason.Error)?.throwable?.cause?.message, "$torn") },
        )
    }

    /** Nor for one that goes on giving frames. An app that sends all the while waits, and is told. */
    @Test
    fun aSeamWhoseSendFailedEndsThoughTheFarEndNeverStops() = runTest {
        val conn = FlushTestConnection(sendWith = { error("refused") })
        val seam = seamOver(conn)
        backgroundScope.launch { seam.incoming.collect { } }
        backgroundScope.launch { while (true) { conn.arrives(byteArrayOf(1)); delay(500.milliseconds) } }
        val sending = async { runCatchingCancellable { while (true) seam.broadcast(byteArrayOf(1)) } }
        advanceTimeBy(9.seconds)
        val early = seam.state.value
        val waits = sending.isActive
        advanceTimeBy(2.seconds)
        assertAll(
            { assertEquals(SeamState.Woven, early) },
            { assertTrue(waits, "what the app sends is not dropped behind its back") },
            { assertIs<CloseReason.Error>(assertIs<SeamState.Torn>(seam.state.value).reason) },
            { assertTrue(sending.isCompleted, "and it hears that the seam is closed") },
        )
    }

    /** The control: the same burst and the same send, which succeeds, and every frame arrives. */
    @Test
    fun aSendThatSucceedsLosesNothingTheSeamHadNotDelivered() = runTest {
        val arrived = burstReadAfterTheConsumerSends(FlushTestConnection())
        assertEquals(List(INBOUND_BURST) { it }, arrived, "every frame, in order")
    }

    /**
     * A burst larger than the inbox is on the link and the read loop is parked behind the full inbox.
     * The consumer sends, then the far side's end arrives, and only then does the consumer read.
     */
    private suspend fun TestScope.burstReadAfterTheConsumerSends(conn: FlushTestConnection): List<Int> {
        val seam = seamOver(conn)
        repeat(INBOUND_BURST) { index -> conn.arrives(byteArrayOf((index shr 8).toByte(), index.toByte())) }
        runCurrent()
        seam.broadcast(byteArrayOf(1))
        runCurrent()
        conn.remoteEnds()
        return seam.incoming.toList().map { swatch ->
            val head = swatch.toByteArray()
            ((head[0].toInt() and 0xFF) shl 8) or (head[1].toInt() and 0xFF)
        }
    }

    private class ClassDelegatingSeam(inner: Seam) : Seam by inner
}

/** Past the inbox, or there is nothing left for a torn seam to throw away. */
private const val INBOUND_BURST = DeliveryPolicy.DEFAULT_CAPACITY + 16

/**
 * A connection whose [send] and [flush] are each whatever a test needs. With no `flushWith` it says
 * [Flush.No], which is the case worth testing.
 */
private class FlushTestConnection(
    private val sendWith: suspend () -> Unit = {},
    private val flushWith: (suspend () -> FlushOutcome)? = null,
    private val closeWith: () -> Unit = {},
) : Connection {
    override val traits: LinkTraits = flushWith?.let { answer -> testLinkTraits(flush = Flush.Confirms { answer() }) } ?: testLinkTraits()

    private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
    val frames = mutableListOf<ByteArray>()
    val written get() = frames.size

    override suspend fun send(frame: ByteArray) {
        sendWith()
        frames += frame
    }

    override val incoming: Flow<ByteArray> = inbound.receiveAsFlow()

    override suspend fun close() {
        closeWith()
        inbound.close()
    }

    /** A frame from the far end, waiting to be read. */
    fun arrives(frame: ByteArray) {
        inbound.trySend(frame)
    }

    /** The far end going away, as `incoming` sees it. */
    fun remoteEnds() {
        inbound.close()
    }

    override suspend fun abort(): Unit = close()
}
