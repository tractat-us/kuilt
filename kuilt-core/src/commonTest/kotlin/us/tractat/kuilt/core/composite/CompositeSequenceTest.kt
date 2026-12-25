package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a composite owes a peer that is sent broadcasts and `sendTo`s, over two plies that do not keep pace (#4518).
 * Red on purpose until the numbering in `docs/architecture/composite-order.md` is built.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeSequenceTest {
    @Test
    fun aSendToOnePeerDoesNotHoldUpBroadcastsToTheOthers(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A))
        val y = rig.join(listOf(A))
        rig.host.broadcast(frame(1))
        rig.host.sendTo(x.id, frame(2))
        rig.host.broadcast(frame(3))
        runCurrent()
        assertAll({ assertEquals(listOf(1, 2, 3), x.heard) }, { assertEquals(listOf(1, 3), y.heard) })
    }

    @Test
    fun aCancelledBroadcastDoesNotHoldUpTheNext(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A))
        rig.host.broadcast(frame(1))
        rig.ply(A).beforeSend = { NEVER.await() }
        val cancelled = launch { rig.host.broadcast(frame(2)) }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        rig.ply(A).beforeSend = {}
        rig.host.broadcast(frame(3))
        runCurrent()
        assertEquals(listOf(1, 3), x.heard)
    }

    @Test
    fun aFirstFrameThatIsOvertakenIsStillHeard(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A, B))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.sendTo(x.id, frame(1))
        rig.host.broadcast(frame(2))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2), x.heard)
    }

    @Test
    fun aSendToThatManyBroadcastsOvertakeIsStillHeard(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A, B))
        rig.host.broadcast(frame(1))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.sendTo(x.id, frame(2))
        for (n in 3..30) rig.host.broadcast(frame(n))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals((1..30).toList(), x.heard)
    }

    /** One path dies with a frame in flight. The other works, and is what a second path is for. */
    @Test
    fun aSendToOnAPlyThatDiesReachesItsPeerOnTheOther(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A, B))
        rig.host.broadcast(frame(1))
        runCurrent()
        rig.ply(A).inTransit = NEVER
        rig.host.sendTo(x.id, frame(2))
        rig.plies.value = listOf(PlyId("b"))
        runCurrent()
        rig.host.broadcast(frame(3))
        runCurrent()
        assertEquals(listOf(1, 2, 3), x.heard)
    }

    /** The first path is slow and the second is attached while a frame is on its way. */
    @Test
    fun aFrameSentBeforeTheSecondPlyWasAttachedIsStillHeard(): TestResult = test {
        val rig = rig(start = listOf(A))
        val x = rig.join(listOf(A, B))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.broadcast(frame(1))
        rig.plies.value = listOf(A, B)
        runCurrent()
        rig.host.broadcast(frame(2))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2), x.heard)
    }

    /** A device that keeps its id in a room says hello again after its app restarts. */
    @Test
    fun aPeerThatReturnsUnderItsOldIdIsHeardAtOnce(): TestResult = test {
        val rig = rig()
        val id = PeerId("phone")
        val first = rig.join(listOf(A), id)
        repeat(5) { first.seam.broadcast(frame(it)) }
        runCurrent()
        first.seam.close()
        runCurrent()
        rig.heardByHost.clear()
        val second = rig.join(listOf(A), id)
        second.seam.broadcast(frame(9))
        runCurrent()
        assertEquals(listOf(9), rig.heardByHost)
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun TestScope.rig(start: List<PlyId> = listOf(A, B)): Rig = Rig(this, start).apply { open() }

    private class Member(val seam: Seam) {
        val id: PeerId get() = seam.selfId
        val heard = mutableListOf<Int>()
    }

    /** One host on plies [A] and [B]; the test holds or delays what the host sends on each. */
    private class Rig(private val test: TestScope, start: List<PlyId>) {
        private val fabrics = listOf(A, B).associateWith { InMemoryLoom() }
        private val hosts = fabrics.mapValues { (_, loom) -> HostPly(loom, test) }
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val plies = MutableStateFlow(start)
        val heardByHost = mutableListOf<Int>()
        lateinit var host: Seam
            private set

        fun ply(id: PlyId): HostPly = hosts.getValue(id)

        suspend fun open() {
            val desired = MutableStateFlow(plies.value.map { it to ply(it) })
            test.backgroundScope.launch { plies.collect { ids -> desired.value = ids.map { it to ply(it) } } }
            host = CompositeLoom(desired, dispatcher = dispatcher).host(Pattern("host"))
            test.backgroundScope.launch { host.incoming.collect { heardByHost += it.toByteArray().single().toInt() } }
            test.runCurrent()
        }

        suspend fun join(on: List<PlyId>, id: PeerId? = null): Member {
            val loom = CompositeLoom(on.map { it to fabrics.getValue(it) }, dispatcher = dispatcher)
            val member = Member(loom.weave(Rendezvous.Existing(InMemoryTag("join"), id)))
            test.backgroundScope.launch { member.seam.incoming.collect { member.heard += it.toByteArray().single().toInt() } }
            test.runCurrent()
            check(member.id in host.peers.value) { "rig: the host never saw the joiner" }
            return member
        }
    }

    private class HostPly(private val loom: InMemoryLoom, private val test: TestScope) : Loom by loom {
        var beforeSend: suspend () -> Unit = {}
        var inTransit: CompletableDeferred<Unit>? = null

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val seam = loom.weave(rendezvous)
            return object : Seam by seam {
                override suspend fun broadcast(payload: ByteArray) = send(payload) { seam.broadcast(payload) }
                override suspend fun sendTo(peer: PeerId, payload: ByteArray) = send(payload) { seam.sendTo(peer, payload) }
            }
        }

        private suspend fun send(bytes: ByteArray, deliver: suspend () -> Unit) {
            if (PlyFrame.decode(bytes) !is PlyFrame.Data) return deliver()
            beforeSend()
            val transit = inTransit ?: return deliver()
            test.backgroundScope.launch {
                transit.await()
                deliver()
            }
        }
    }

    private companion object {
        val A = PlyId("a")
        val B = PlyId("b")
        val NEVER = CompletableDeferred<Unit>()
        fun frame(n: Int) = byteArrayOf(n.toByte())
    }
}
