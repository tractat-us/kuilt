package us.tractat.kuilt.conformance

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

/**
 * Proves [ConnectionSendConformanceSuite] can fail. Its in-tree bindings are real sockets, so without
 * this the suite's own reds would be seen only by whoever broke a transport.
 *
 * Each property runs against a link built to break it. The two properties are exposed as functions
 * rather than driven through a subclass's `@Test`, because `runTest` returns a promise on wasmJs and
 * an `assertFailsWith` around one would pass without running anything.
 */
class ConnectionSendConformanceRigTest {

    private class Link(private val onSend: suspend () -> Unit) : Connection {
        override val traits: LinkTraits = testLinkTraits()

        override suspend fun send(frame: ByteArray) = onSend()

        override val incoming: Flow<ByteArray> = emptyFlow()

        override suspend fun close() = Unit

        override suspend fun abort(): Unit = close()
    }

    private val minted = CancellationException("a bare session.send over a closed session")

    @Test
    fun aLinkThatMintsACancellationRedsTheLiveCallerProperty() = runTest {
        val link = Link { throw minted }
        assertFailsWith<AssertionError> { assertLiveCallerGetsAnOrdinaryFailure(link) }
    }

    /** A healthy link must not pass by never failing: that is the vacuous case this property closes. */
    @Test
    fun aLinkThatNeverRefusesAFrameRedsTheLiveCallerProperty() = runTest {
        val link = Link { }
        assertFailsWith<AssertionError> { assertLiveCallerGetsAnOrdinaryFailure(link) }
    }

    @Test
    fun aLinkThatFailsOrdinarilySatisfiesTheLiveCallerProperty() = runTest {
        val link = Link { throw IllegalStateException("the link is dead") }
        assertLiveCallerGetsAnOrdinaryFailure(link)
    }

    /** The overshooting fix: every cancellation converted, so a cancelled caller is told it failed. */
    @Test
    fun aLinkThatConvertsTheCallersOwnCancellationRedsTheCancelledCallerProperty() = runTest {
        val link = Link { throw IllegalStateException("converted") }
        assertFailsWith<AssertionError> { assertCancelledCallerOutcome(link, CancelledCallerFixture.Observes) }
    }

    @Test
    fun aLinkThatReportsCancellationSatisfiesTheCancelledCallerProperty() = runTest {
        val link = Link { throw minted }
        assertCancelledCallerOutcome(link, CancelledCallerFixture.Observes)
    }

    @Test
    fun aDeclaredNeverChecksThatDoesReportCancellationRedsTheCancelledCallerProperty() = runTest {
        val link = Link { throw minted }
        assertFailsWith<AssertionError> {
            assertCancelledCallerOutcome(link, CancelledCallerFixture.NeverChecks("it blocks"))
        }
    }

    @Test
    fun aBlankNeverChecksReasonRedsTheCancelledCallerProperty() = runTest {
        val link = Link { }
        assertFailsWith<AssertionError> {
            assertCancelledCallerOutcome(link, CancelledCallerFixture.NeverChecks(" "))
        }
    }

    @Test
    fun aDeclaredNeverChecksThatFailsOrdinarilySatisfiesTheCancelledCallerProperty() = runTest {
        val link = Link { throw IllegalStateException("the transport's own failure") }
        assertCancelledCallerOutcome(link, CancelledCallerFixture.NeverChecks("it blocks"))
    }

    /** Its first send waits until [end] says how it ends. [abort] is what the link under test does wrong. */
    private class Stalled(private val abort: suspend (CompletableDeferred<Unit>) -> Unit) : Connection by Link({}) {
        private val end = CompletableDeferred<Unit>()
        override suspend fun send(frame: ByteArray) = end.await()
        override suspend fun abort(): Unit = abort(end)
    }

    private suspend fun abortEnds(fixture: StalledLinkFixture) =
        assertAnAbortEndsAWaitingSend(fixture, quiet = 20.milliseconds, bound = 200.milliseconds)

    private suspend fun assertRed(saying: String, fixture: StalledLinkFixture) {
        val red = assertFailsWith<AssertionError> { abortEnds(fixture) }
        assertContains(red.message.orEmpty(), saying)
    }

    @Test
    fun anAbortThatLeavesTheSendWaitingIsRed() = runTest {
        assertRed("still waits", StalledLinkFixture.Waits(Stalled { }))
    }

    @Test
    fun anAbortThatWaitsForThePeerIsRed() = runTest {
        assertRed("abort did not return", StalledLinkFixture.Waits(Stalled { awaitCancellation() }))
    }

    @Test
    fun anAbortThatReachesTheSenderAsACancellationIsRed() = runTest {
        assertRed("as a cancellation", StalledLinkFixture.Waits(Stalled { it.cancel(minted) }))
    }

    @Test
    fun aSendThatReturnsAsIfItHadWorkedIsRed() = runTest {
        var isCut = false
        val link = object : Connection by Link({}) {
            private val end = CompletableDeferred<Unit>()
            override suspend fun send(frame: ByteArray) = if (isCut) Unit else end.await()
            override suspend fun abort() {
                isCut = true
                end.complete(Unit)
            }
        }
        assertRed("as if it had worked", StalledLinkFixture.Waits(link))
    }

    @Test
    fun anAbortThatEndsTheSendWithAFailureIsGreen() = runTest {
        abortEnds(StalledLinkFixture.Waits(Stalled { it.completeExceptionally(IllegalStateException("cut")) }))
    }

    /** Or a binding whose far end reads would prove nothing. */
    @Test
    fun aLinkOnWhichNothingWaitsIsRed() = runTest {
        assertRed("no send waited", StalledLinkFixture.Waits(Link { }))
    }

    @Test
    fun aDeclaredNeverWaitsThatDoesWaitIsRed() = runTest {
        assertRed("Waits and not NeverWaits", StalledLinkFixture.NeverWaits(Stalled { }, "it buffers"))
    }

    @Test
    fun aDeclaredNeverWaitsOnADeadLinkIsRed() = runTest {
        assertRed("has to be alive", StalledLinkFixture.NeverWaits(Link { throw IllegalStateException("dead") }, "it buffers"))
    }

    @Test
    fun aBlankNeverWaitsReasonIsRed() = runTest {
        assertRed("needs a reason", StalledLinkFixture.NeverWaits(Link { }, " "))
    }

    @Test
    fun aDeclaredNeverWaitsThatTakesEveryFrameIsGreen() = runTest {
        abortEnds(StalledLinkFixture.NeverWaits(Link { }, "it buffers"))
    }
}
