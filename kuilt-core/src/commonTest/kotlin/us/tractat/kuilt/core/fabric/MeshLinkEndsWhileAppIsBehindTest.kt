@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration

/**
 * A link ends while this end's app is far behind, so its reader has not come to the end yet. Frames wait for the peer, and more
 * are sent after the break. The mesh may not lose a frame for a peer that it still lists: whoever misses frames has to see the peer
 * leave (#4572).
 */
class MeshLinkEndsWhileAppIsBehindTest {
    @Test
    fun aPeerWhoseLinkWasResetLeavesWithItsQueue(): TestResult = linkEnds(inGoodOrder = false)

    @Test
    fun aPeerThatClosedItsLinkLeavesWithItsQueue(): TestResult = linkEnds(inGoodOrder = true)

    private fun linkEnds(inGoodOrder: Boolean): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val hub = testMesh("hub")
        val far = testMesh("far")
        val wire = link(hub, far)
        val heard = mutableListOf<Int>()
        backgroundScope.launch { far.incoming.collect { heard += it.toByteArray().first().toInt() } }
        val rosters = mutableListOf<Set<PeerId>>()
        backgroundScope.launch { hub.peers.collect { rosters += it } }
        runCurrent()
        // Nobody reads the hub's `incoming` yet, and this is more than waits there.
        repeat(300) { far.broadcast(byteArrayOf(0)) }
        runCurrent()
        // The far end's reports do not get out. So the hub's window fills, and what is behind that is queued.
        wire.farEnd.hold()
        hub.broadcast(ByteArray(300_000) { 1 })
        for (n in 2..3) hub.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        val before = heard.toList()
        wire.end(inGoodOrder)
        runCurrent()
        val after = hub.peers.value
        hub.broadcast(byteArrayOf(4))
        val told = runCatchingCancellable { hub.sendTo(far.selfId, byteArrayOf(5)) }.exceptionOrNull()

        val read = mutableListOf<Int>()
        backgroundScope.launch { hub.incoming.collect { read += it.toByteArray().first().toInt() } }
        link(hub, far)
        runCurrent()
        hub.broadcast(byteArrayOf(6))
        runCurrent()
        val alone = setOf(hub.selfId)
        val both = setOf(hub.selfId, far.selfId)
        assertAll(
            { assertEquals(emptyList(), before, "rig: none of them is through") },
            { assertEquals(alone, after) },
            { assertIs<PeerNotConnected>(told) },
            { assertEquals(listOf(both, alone, both), rosters, "she is seen to leave and to come back") },
            { assertEquals(listOf(6), heard, "and gets what is sent from then on") },
            { assertEquals(300, read.size, "the app still gets all that she had sent") },
        )
    }

    private class End(private val out: Channel<ByteArray>, private val inn: Channel<ByteArray>, private val wire: Wire) : Connection {
        private var gate = CompletableDeferred(Unit)

        override val traits: LinkTraits = testLinkTraits(flush = Flush.Confirms { FlushOutcome.Drained })

        fun hold() {
            gate = CompletableDeferred()
        }

        fun goOn() {
            gate.complete(Unit)
        }

        override suspend fun send(frame: ByteArray) {
            gate.await()
            wire.reset?.let { throw it }
            check(out.trySend(frame.copyOf()).isSuccess) { "the wire is gone" }
        }

        /** What was on its way still arrives. */
        override val incoming: Flow<ByteArray> = flow {
            for (frame in inn) emit(frame)
            wire.reset?.let { throw it }
        }

        override suspend fun close() {
            out.close()
        }

        override suspend fun abort() {
            out.close()
            inn.close()
        }
    }

    private class Wire {
        private val toFar = Channel<ByteArray>(Channel.UNLIMITED)
        private val toHub = Channel<ByteArray>(Channel.UNLIMITED)
        var reset: Throwable? = null
        val hubEnd = End(toFar, toHub, this)
        val farEnd = End(toHub, toFar, this)

        fun end(inGoodOrder: Boolean) {
            if (!inGoodOrder) reset = IllegalStateException("connection reset")
            toFar.close()
            toHub.close()
            hubEnd.goOn()
            farEnd.goOn()
        }
    }

    private suspend fun TestScope.link(hub: Mesh, far: Mesh): Wire = Wire().also { wire ->
        listOf(async { hub.addLink(wire.hubEnd) }, async { far.addLink(wire.farEnd) }).awaitAll()
    }
}
