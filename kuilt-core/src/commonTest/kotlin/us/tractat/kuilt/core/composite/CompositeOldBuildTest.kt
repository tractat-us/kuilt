package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import us.tractat.kuilt.test.testCapability

/**
 * A composite of protocol 20 and this one never list each other (#4518). The old one announces its id in a frame of tag 1,
 * sends data under tag 2, and takes our hello, of tag 3, for a malformed frame that it reports and drops.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeOldBuildTest {
    @Test
    fun aCompositeOfProtocol20IsReportedAndNeverListed(): TestResult = test {
        val ply = FakeSeam(selfId = PeerId("our radio")).apply { addPeer(OLD) }
        val failures = mutableListOf<PlyReconcileException>()
        val composite: Seam = CompositeLoom(
            listOf(A to OneSeamLoom(ply)),
            dispatcher = StandardTestDispatcher(testScheduler),
            onPlyFailure = { failures += it },
        ).host(Pattern("host"))
        val heard = mutableListOf<Swatch>()
        backgroundScope.launch { composite.incoming.toList(heard) }
        runCurrent()

        ply.deliver(OLD, byteArrayOf(1, 0, 0, 0, 3, 'o'.code.toByte(), 'l'.code.toByte(), 'd'.code.toByte()))
        ply.deliver(OLD, byteArrayOf(2, 0, 0, 0, 3, 'o'.code.toByte(), 'l'.code.toByte(), 'd'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 42))
        runCurrent()
        composite.broadcast(frame(1))
        val refusal = assertFailsWith<PeerNotConnected> { composite.sendTo(PeerId("old"), frame(2)) }
        runCurrent()

        assertAll(
            { assertEquals(setOf(composite.selfId), composite.peers.value) },
            { assertEquals(emptyList(), heard) },
            { assertEquals(listOf("unknown ply frame tag: 1", "unknown ply frame tag: 2"), failures.map { it.cause?.message }) },
            { assertEquals(PeerId("old"), refusal.peer) },
            { assertEquals(setOf<Byte>(3), ply.directed.map { it.second[0] }.toSet(), "it is sent hellos and no payload") },
        )
    }

    private class OneSeamLoom(private val seam: Seam) : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = seam

        override fun capability(): TransportCapability = testCapability(roles = emptySet(), availability = FabricAvailability.Available)
    }

    private companion object {
        val OLD = PeerId("old radio")
    }
}
