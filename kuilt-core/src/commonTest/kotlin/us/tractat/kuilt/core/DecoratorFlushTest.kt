@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.identified
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A seam over other seams answers [Seam.flush] by asking them. One that inherits the interface's default says
 * [FlushOutcome.Unsupported] at once, and the close after it loses whatever the seams below still hold (#4368).
 */
class DecoratorFlushTest {

    @Test
    fun aCompositeAsksEveryPlyAndWaitsForTheSlowest() = scenario {
        val slow = CompletableDeferred<FlushOutcome>()
        val composite = composite({ FlushOutcome.Drained }, { slow.await() })
        val flush = async { composite.flush(Duration.INFINITE) }
        runCurrent()
        assertFalse(flush.isCompleted, "the second ply has not answered")
        slow.complete(FlushOutcome.Drained)
        assertEquals(FlushOutcome.Drained, flush.await())
    }

    @Test
    fun aPlyThatFailsDoesNotCutShortTheWaitForAnother() = scenario {
        val slow = CompletableDeferred<FlushOutcome>()
        val composite = composite({ error("this ply broke") }, { slow.await() })
        val flush = async { composite.flush(Duration.INFINITE) }
        runCurrent()
        assertFalse(flush.isCompleted, "the healthy ply still holds frames")
        slow.complete(FlushOutcome.Drained)
        assertIs<FlushOutcome.Failed>(flush.await())
    }

    @Test
    fun aCompositeAnswersWithItsLeastCertainPly() = scenario {
        val failed = FlushOutcome.Failed(IllegalStateException("gone"))
        val cases = listOf(
            Triple(FlushOutcome.Drained, FlushOutcome.Drained, FlushOutcome.Drained),
            Triple(FlushOutcome.Unsupported, FlushOutcome.Drained, FlushOutcome.Unsupported),
            Triple(FlushOutcome.Unsupported, FlushOutcome.TimedOut, FlushOutcome.TimedOut),
            Triple(failed, FlushOutcome.TimedOut, failed),
        )
        val answers = cases.flatMap { (a, b, _) ->
            listOf(composite({ a }, { b }).flush(Duration.INFINITE), composite({ b }, { a }).flush(Duration.INFINITE))
        }
        assertEquals(cases.flatMap { listOf(it.third, it.third) }, answers)
    }

    @Test
    fun aCompositeFlushEndsAtItsTimeoutAndLeavesTheSeamUp() = scenario {
        val composite = composite({ CompletableDeferred<FlushOutcome>().await() })
        assertEquals(FlushOutcome.TimedOut, composite.flush(1.seconds))
        assertEquals(SeamState.Woven, composite.state.value)
    }

    @Test
    fun aClosedCompositeEndsAPendingFlushAndFailsTheNext() = scenario {
        val composite = composite({ CompletableDeferred<FlushOutcome>().await() })
        val pending = async { composite.flush(Duration.INFINITE) }
        runCurrent()
        composite.close()
        assertIs<FlushOutcome.Failed>(pending.await(), "pending")
        assertIs<FlushOutcome.Failed>(composite.flush(Duration.INFINITE), "after the close")
    }

    @Test
    fun aTieredSeamAsksBothTiers() = scenario {
        val slow = CompletableDeferred<FlushOutcome>()
        val tiered = tieredSeam(ply { FlushOutcome.Drained }, ply { slow.await() }, backgroundScope)
        val flush = async { tiered.flush(Duration.INFINITE) }
        runCurrent()
        assertFalse(flush.isCompleted, "the peer tier has not answered")
        slow.complete(FlushOutcome.Drained)
        assertEquals(FlushOutcome.Drained, flush.await())
        tiered.close()
        assertIs<FlushOutcome.Failed>(tiered.flush(Duration.INFINITE), "after the close")
    }

    @Test
    fun aTierThatIsGoneIsNotAsked() = scenario {
        val local = ply { FlushOutcome.Drained }
        val gone = ply { FlushOutcome.Failed(IllegalStateException("gone")) }
        val tiered = tieredSeam(local, gone, backgroundScope)
        gone.close()
        assertEquals(FlushOutcome.Drained, tiered.flush(Duration.INFINITE))
    }

    @Test
    fun aMuxChannelAsksItsBase() = scenario {
        val slow = CompletableDeferred<FlushOutcome>()
        val channel = MuxSeam(ply { slow.await() }, backgroundScope).channel(1)
        val flush = async { channel.flush(Duration.INFINITE) }
        runCurrent()
        assertFalse(flush.isCompleted, "the base has not answered")
        slow.complete(FlushOutcome.Drained)
        assertEquals(FlushOutcome.Drained, flush.await())
    }

    @Test
    fun aClosedMuxChannelEndsAPendingFlush() = scenario {
        val channel = MuxSeam(ply { CompletableDeferred<FlushOutcome>().await() }, backgroundScope).channel(1)
        val pending = async { channel.flush(Duration.INFINITE) }
        runCurrent()
        channel.close()
        assertIs<FlushOutcome.Failed>(pending.await())
    }

    /** Without it a heartbeat, say, would wait for a far app to read ([flushFromThisDevice]). `:kuilt-gossip` and others have their own. */
    @Test
    fun aFlushThatAsksOnlyThisDeviceArrivesAsOne() = scenario {
        val heard = mutableListOf<Boolean>()
        val hears: suspend () -> FlushOutcome = {
            heard += asksOnlyThisDevice()
            FlushOutcome.Drained
        }
        val link = object : Connection by connectionPair().first {
            override val traits = testLinkTraits(flush = Flush.Confirms { hears() }, native = setOf(Paced))
        }
        val self = PeerId("self")
        val passOn = mapOf<String, Pair<Int, Seam>>(
            "a composite" to (2 to composite(hears, hears)),
            "a tiered seam" to (2 to tieredSeam(ply(hears), ply(hears), backgroundScope)),
            "a mux channel" to (1 to MuxSeam(ply(hears), backgroundScope).channel(1)),
            "a mux client" to (1 to MuxClientLoom(Flushing(hears), Rendezvous.New(Pattern("base")), backgroundScope) { "table" }.join(InMemoryTag("table"))),
            "a link of two" to (1 to identified(link, self, PeerId("far"), UnconfinedTestDispatcher(testScheduler))),
        )
        val said = passOn.mapValues { (_, seam) ->
            heard.clear()
            val asks = { heard.toList().also { heard.clear() } }
            seam.second.flushFromThisDevice(Duration.INFINITE)
            val fromHere = asks()
            seam.second.flush(Duration.INFINITE)
            fromHere to asks()
        }
        assertEquals(passOn.mapValues { (_, seam) -> List(seam.first) { true } to List(seam.first) { false } }, said)
    }

    /** The tear and the answer come at once, and either may be seen first. */
    @Test
    fun anAnswerThatComesWithTheTearIsStillAFailure() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seam = InMemoryLoom().host(Pattern("flush"))
        val outcome = seam.flushBelow(Duration.INFINITE) {
            seam.close()
            FlushOutcome.Drained
        }
        assertIs<SeamTorn>(assertIs<FlushOutcome.Failed>(outcome).cause)
    }

    private fun scenario(body: suspend TestScope.() -> Unit) =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun TestScope.composite(vararg answers: suspend () -> FlushOutcome): Seam = CompositeLoom(
        answers.mapIndexed { i, answer -> PlyId("ply-$i") to Flushing(answer) },
        UnconfinedTestDispatcher(testScheduler),
    ).host(Pattern("flush"))

    private suspend fun ply(answer: suspend () -> FlushOutcome): Seam = Flushing(answer).host(Pattern("flush"))

    /** An in-memory fabric whose seams answer a flush with [answer], and pass on what it throws. */
    private class Flushing(private val answer: suspend () -> FlushOutcome) : Loom {
        private val inner = InMemoryLoom()

        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = FlushingSeam(inner.weave(rendezvous), answer)
    }

    private class FlushingSeam(inner: Seam, private val answer: suspend () -> FlushOutcome) : Seam by inner {
        override suspend fun flush(timeout: Duration): FlushOutcome = answer()
    }
}
