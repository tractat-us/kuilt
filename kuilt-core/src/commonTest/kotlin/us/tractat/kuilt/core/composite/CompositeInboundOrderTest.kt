package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Frames are handed to the app in the order they were accepted (#4533). Each ply has its own reader, and the app here is
 * slow: its inbox holds one frame, so a reader waits with frames it has accepted and not yet handed over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeInboundOrderTest {
    /** Ply B brings 1, which lets go of 2 as well. Ply A brings 3 while those two wait for room. */
    @Test
    fun aFrameDoesNotCutInWhileEarlierOnesWaitForTheApp(): TestResult = test {
        val rig = SlowApp(this).open()
        rig.brings(rig.a, ANN, 0)
        rig.brings(rig.a, ANN, 2)
        rig.brings(rig.b, ANN, 1)
        rig.brings(rig.a, ANN, 3)
        assertEquals(listOf("ann 0", "ann 1", "ann 2", "ann 3"), rig.read())
        rig.seam.close()
    }

    /** The inbox is shared, so a full one holds up every sender. When the app reads, all of them are heard. */
    @Test
    fun aSenderHeldUpBehindAnotherIsHeardOnceTheAppReads(): TestResult = test {
        val rig = SlowApp(this).open()
        for (n in 0..4) rig.brings(rig.a, ANN, n)
        for (n in 0..4) rig.brings(rig.b, BOB, n)
        val heard = rig.read()
        assertAll(
            { assertEquals(List(5) { "ann $it" }, heard.filter { it.startsWith("ann") }) },
            { assertEquals(List(5) { "bob $it" }, heard.filter { it.startsWith("bob") }) },
        )
        rig.seam.close()
    }

    /** The frames stay in the ply, whose own flow control can then slow the far end down. */
    @Test
    fun aPlyIsNotReadAheadOfTheApp(): TestResult = test {
        val rig = SlowApp(this).open()
        val before = rig.taken
        for (n in 0..19) rig.brings(rig.a, ANN, n)
        val unread = rig.taken - before
        val heard = rig.read()
        assertAll(
            { assertEquals(2, unread, "one in the inbox, and one in the reader's hands") },
            { assertEquals(List(20) { "ann $it" }, heard) },
        )
        rig.seam.close()
    }

    /** The reader that waits for room belongs to the ply that goes. What it had brought is still heard. */
    @Test
    fun aPlyDetachedInTheWaitLosesNothingItBrought(): TestResult = test {
        val rig = SlowApp(this).open()
        rig.brings(rig.a, ANN, 0)
        rig.brings(rig.a, ANN, 1)
        rig.brings(rig.b, BOB, 0)
        rig.plies.value = rig.plies.value.drop(1)
        runCurrent()
        val attached = rig.seam.plies.value.keys
        assertAll(
            { assertEquals(setOf(B), attached) },
            { assertEquals(listOf("ann 0", "ann 1", "bob 0"), rig.read()) },
        )
        rig.seam.close()
    }

    @Test
    fun closeEndsTheWait(): TestResult = test {
        val rig = SlowApp(this).open()
        rig.brings(rig.a, ANN, 0)
        rig.brings(rig.a, ANN, 1)
        rig.brings(rig.b, BOB, 0)
        val closing = launch { rig.seam.close() }
        runCurrent()
        assertAll(
            { assertEquals(true, closing.isCompleted) },
            { assertIs<SeamState.Torn>(rig.seam.state.value) },
            { assertIs<SeamState.Torn>(rig.a.state.value) },
            { assertIs<SeamState.Torn>(rig.b.state.value) },
        )
    }

    /** Unconfined, so the app's collector runs inside the hand-over, and so does all that its answer sets off. */
    @Test
    fun anAppThatAnswersFromItsCollectorIsNotShutOut(): TestResult = test {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val plies = listOf(A to InMemoryLoom(), B to InMemoryLoom())
        val host = CompositeLoom(plies, dispatcher).host(Pattern("host"))
        val joiner = CompositeLoom(plies, dispatcher).join(InMemoryTag("join"))
        val heard = mutableListOf<Int>()
        for ((seam, other) in listOf(host to joiner, joiner to host)) {
            backgroundScope.launch(dispatcher) {
                seam.incoming.collect {
                    val n = it.toByteArray().single().toInt()
                    heard += n
                    if (n == LAST) seam.close() else if (n % 3 == 0) seam.sendTo(other.selfId, frame(n + 1)) else seam.broadcast(frame(n + 1))
                }
            }
        }
        host.broadcast(frame(1))
        runCurrent()
        assertEquals((1..LAST).toList(), heard)
        host.close()
        joiner.close()
    }

    /** One composite on two plies that the test plays, with an inbox of one frame. */
    private class SlowApp(private val test: TestScope) {
        val a = FakeSeam(PeerId("us-a"), setOf(PeerId("us-a"), ANN, BOB))
        val b = FakeSeam(PeerId("us-b"), setOf(PeerId("us-b"), ANN, BOB))
        val plies = MutableStateFlow(listOf(A to given(a), B to given(b)))
        lateinit var seam: CompositeSeam

        /** How many frames the composite has taken from its plies. */
        var taken = 0
            private set

        suspend fun open() = apply {
            val policy = DeliveryPolicy(capacity = 1, overflow = Overflow.SUSPEND)
            seam = CompositeLoom(plies, StandardTestDispatcher(test.testScheduler), policy).host(Pattern("us")) as CompositeSeam
            test.runCurrent()
            for (ply in listOf(a, b)) for (peer in listOf(ANN, BOB)) ply.greet(peer, peer)
            test.runCurrent()
        }

        suspend fun brings(ply: FakeSeam, sender: PeerId, n: Int) {
            ply.bring(sender, n + 1L, frame(n))
            test.runCurrent()
        }

        fun read(): List<String> {
            val heard = mutableListOf<String>()
            val reading = test.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                seam.incoming.collect { heard += "${it.sender?.value} ${it.toByteArray().single()}" }
            }
            test.runCurrent()
            reading.cancel()
            return heard
        }

        private fun given(seam: Seam): Loom = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = object : Seam by seam {
                override val incoming = seam.incoming.onEach { taken++ }
            }
        }
    }

    private companion object {
        val ANN = PeerId("ann")
        val BOB = PeerId("bob")
        const val LAST = 60
    }
}
