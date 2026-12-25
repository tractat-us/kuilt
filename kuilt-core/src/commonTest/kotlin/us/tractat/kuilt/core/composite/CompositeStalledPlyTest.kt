package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A broadcast over two plies while one of them is slow, stuck or failing (#4516). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeStalledPlyTest {
    @Test
    fun aStalledPlyHoldsUpNobodyOnTheOtherWhicheverComesFirst(): TestResult = test {
        for (stalled in listOf(A, B)) {
            val rig = rig()
            val both = rig.join(listOf(A, B))
            val other = rig.join(listOf(if (stalled == A) B else A))
            rig.ply(stalled).beforeSend = { NEVER.await() }
            val sending = backgroundScope.launch { rig.host.broadcast(frame(1)) }
            runCurrent()
            assertAll(
                { assertEquals(listOf(1), other.heard, "$stalled stalled: the peer on the other ply alone") },
                { assertEquals(listOf(1), both.heard, "$stalled stalled: the peer on both") },
                { assertTrue(sending.isActive, "$stalled stalled: the broadcast waits for every ply") },
            )
            sending.cancel()
        }
    }

    /** A ply is given each frame before `broadcast` first suspends, so overlapping calls reach it in their own order. */
    @Test
    fun everyPlyIsGivenFramesInTheOrderOfTheCalls(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val gate = CompletableDeferred<Unit>()
        rig.ply(A).beforeSend = { gate.await() }
        for (n in 1..3) backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.host.broadcast(frame(n)) }
        val offered = listOf(A, B).map { rig.ply(it).offered.toList() }
        gate.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(listOf(listOf(1, 2, 3), listOf(1, 2, 3)), offered, "before anything is dispatched") },
            { assertEquals(listOf(1, 2, 3), rig.ply(A).taken) },
        )
    }

    /** #542, with the other ply still sending when the failure comes. */
    @Test
    fun aPlyThatFailsNeitherFailsTheBroadcastNorEndsTheOtherPlysSend(): TestResult = test {
        val failures = listOf(IllegalStateException("the ply tore"), CancellationException("the ply's own"))
        for (failing in listOf(A, B)) for (failure in failures) {
            val rig = rig()
            val member = rig.join(listOf(A, B))
            val gate = CompletableDeferred<Unit>()
            rig.ply(failing).beforeSend = { throw failure }
            rig.ply(if (failing == A) B else A).beforeSend = { gate.await() }
            val sending = async { rig.host.broadcast(frame(1)) }
            runCurrent()
            val waited = sending.isActive
            gate.complete(Unit)
            runCurrent()
            assertAll(
                { assertTrue(waited, "$failing, $failure: still waiting for the other ply") },
                { assertNull(sending.getCompletionExceptionOrNull(), "$failing, $failure") },
                { assertEquals(listOf(1), member.heard, "$failing, $failure") },
            )
        }
    }

    @Test
    fun cancellingABroadcastWithdrawsOnlyTheCopiesNoPlyHasTaken(): TestResult = test {
        val rig = rig()
        val both = rig.join(listOf(A, B))
        rig.ply(A).beforeSend = { NEVER.await() }
        val sending = launch { rig.host.broadcast(frame(1)) }
        runCurrent()
        sending.cancel()
        runCurrent()
        val ended = sending.isCompleted
        rig.ply(A).beforeSend = {}
        rig.host.broadcast(frame(2))
        runCurrent()
        assertAll(
            { assertTrue(ended, "the caller is let go") },
            { assertEquals(listOf(2), rig.ply(A).taken, "the stalled ply never sends the withdrawn frame") },
            { assertEquals(listOf(1, 2), rig.ply(B).taken) },
            { assertEquals(listOf(1, 2), both.heard) },
        )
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

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun TestScope.rig(): Rig = Rig(this).apply { open() }

    private class Member(val id: PeerId) {
        val heard = mutableListOf<Int>()
    }

    /** One host on plies [A] and [B]; the test holds, fails or records what the host sends on each. */
    private class Rig(private val test: TestScope) {
        private val fabrics = listOf(A, B).associateWith { InMemoryLoom() }
        private val hosts = fabrics.mapValues { (_, loom) -> HostPly(loom, test) }
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        lateinit var host: Seam
            private set

        fun ply(id: PlyId): HostPly = hosts.getValue(id)

        suspend fun open() {
            host = CompositeLoom(hosts.toList(), dispatcher = dispatcher).host(Pattern("host"))
            test.runCurrent()
        }

        suspend fun join(on: List<PlyId>): Member {
            val seam = CompositeLoom(on.map { it to fabrics.getValue(it) }, dispatcher = dispatcher).join(InMemoryTag("join"))
            val member = Member(seam.selfId)
            test.backgroundScope.launch { seam.incoming.collect { member.heard += it.toByteArray().last().toInt() } }
            test.runCurrent()
            check(member.id in host.peers.value) { "rig: the host never saw the joiner" }
            return member
        }
    }

    private class HostPly(private val loom: InMemoryLoom, private val test: TestScope) : Loom by loom {
        var beforeSend: suspend () -> Unit = {}
        var inTransit: CompletableDeferred<Unit>? = null
        val offered = mutableListOf<Int>()
        val taken = mutableListOf<Int>()

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val seam = loom.weave(rendezvous)
            return object : Seam by seam {
                override suspend fun broadcast(payload: ByteArray) = send(payload) { seam.broadcast(payload) }
                override suspend fun sendTo(peer: PeerId, payload: ByteArray) = send(payload) { seam.sendTo(peer, payload) }
            }
        }

        /** Announcements go straight through: the tests are about data frames. */
        private suspend fun send(bytes: ByteArray, deliver: suspend () -> Unit) {
            val n = (PlyFrame.decode(bytes) as? PlyFrame.Data)?.payload?.single()?.toInt() ?: return deliver()
            offered += n
            beforeSend()
            taken += n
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
