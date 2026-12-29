@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Sends that wait for room in the outbox of a link that then ends, whichever end ends it (#3101). */
class LinkSeamParkedSendTest {
    @Test
    fun aLocalCloseLetsThemGo() = runTest { sendsEndWhen { seam.close() } }

    @Test
    fun theFarEndsCloseLetsThemGo() = runTest { sendsEndWhen { conn.ended.complete(Unit) } }

    /** The link does not say that it has ended, so the seam gives it a second, in case the far end's last is still to come (#3111). */
    @Test
    fun aWriteThatFailsLetsThemGo() = runTest { sendsEndWhen(within = 1.seconds) { conn.writing.completeExceptionally(IllegalStateException("reset")) } }

    private class Rig(test: TestScope) {
        val conn = StuckConnection()
        val seam = identified(conn, PeerId("self"), PeerId("remote"), StandardTestDispatcher(test.testScheduler))
    }

    private suspend fun TestScope.sendsEndWhen(within: Duration = Duration.ZERO, end: suspend Rig.() -> Unit) {
        val rig = Rig(this)
        // One is with the writer, and the outbox holds the rest.
        repeat(DeliveryPolicy.DEFAULT_CAPACITY) { rig.seam.broadcast(byteArrayOf(1)) }
        runCurrent()
        rig.seam.broadcast(byteArrayOf(1))
        val parked = List(43) { n ->
            async { runCatchingCancellable { if (n % 2 == 0) rig.seam.broadcast(byteArrayOf(2)) else rig.seam.sendTo(PeerId("remote"), byteArrayOf(2)) } }
        }
        runCurrent()
        val before = parked.count { it.isActive }
        rig.end()
        advanceTimeBy(within)
        runCurrent()
        val after = parked.count { it.isActive }
        parked.filter { it.isActive }.forEach { it.cancel() }
        val threw = parked.filterNot { it.isCancelled }.map { it.await().exceptionOrNull() }
        val messages = threw.map { it?.message }.distinct()
        assertAll(
            { assertEquals(43, before, "rig: they wait") },
            { assertEquals(0, after) },
            { assertEquals(listOf<String?>("Seam for ${PeerId("self")} is closed"), messages, "a frame that was not sent is not reported as sent") },
            { assertTrue(threw.all { it is SeamTorn }, "and it says that the seam is torn: ${threw.distinctBy { it?.let { e -> e::class } }}") },
        )
    }

    /** Its first write waits for [writing]. Closing it does not end that write. */
    private class StuckConnection : Connection {
        override val traits: LinkTraits = testLinkTraits()

        val writing = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        override suspend fun send(frame: ByteArray) = writing.await()
        override val incoming: Flow<ByteArray> = flow { ended.await() }
        override suspend fun close() {
            ended.complete(Unit)
        }

        override suspend fun abort(): Unit = close()
    }
}
