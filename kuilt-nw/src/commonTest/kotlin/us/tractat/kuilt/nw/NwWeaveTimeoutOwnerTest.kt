package us.tractat.kuilt.nw

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Three timeouts can expire while [NwLoom.weave] waits, and all three are a [TimeoutCancellationException]:
 * the caller's own, the loom's `weaveTimeout`, and one a binding runs inside a call it was given. Each must
 * reach the caller as what it is (#4393): only the first is the caller's cancellation.
 *
 * Every device here is alone on its radio, so no weave ever finds a peer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NwWeaveTimeoutOwnerTest {

    @Test
    fun aCallersShorterTimeoutSurfacesAsTheCallersOwn() = runTest(StandardTestDispatcher()) {
        val outcome = weaveAlone(callerTimeout = 10.seconds, weaveTimeout = 30.seconds)

        assertAll(
            { assertIs<TimeoutCancellationException>(outcome.failure, "the caller's timeout, unchanged") },
            { assertEquals(10.seconds, outcome.after, "ended by the caller's timeout") },
        )
    }

    @Test
    fun theLoomsShorterTimeoutSurfacesAsUnreachable() = runTest(StandardTestDispatcher()) {
        val outcome = weaveAlone(callerTimeout = 30.seconds, weaveTimeout = 10.seconds)

        assertAll(
            { assertIs<NwUnreachableException>(outcome.failure, "the loom's own timeout is a fabric failure") },
            { assertEquals(10.seconds, outcome.after, "ended by the loom's timeout") },
        )
    }

    /** A browse that fails does not end a weave, and one that fails by timing out is no different. */
    @Test
    fun aTimeoutInsideTheBindingsBrowseIsNotTheCallers() = runTest(StandardTestDispatcher()) {
        val outcome = weaveAlone(callerTimeout = 30.seconds, weaveTimeout = 10.seconds) { BrowseTimesOut(it) }

        assertAll(
            { assertIs<NwUnreachableException>(outcome.failure, "the caller was never cancelled") },
            { assertEquals(BROWSE_TIMEOUT + 10.seconds, outcome.after, "the browse failed, then the whole wait ran") },
        )
    }

    private class Outcome(val failure: Throwable?, val after: Duration)

    private suspend fun TestScope.weaveAlone(
        callerTimeout: Duration,
        weaveTimeout: Duration,
        binding: (NwApi) -> NwApi = { it },
    ): Outcome {
        val api = binding(FakeNwApi(FakeNwRadio(), deviceId = "solo", serviceName = "solo"))
        val loom = NwLoom(api, serviceType = "_kuilt._tcp", random = Random(0), weaveTimeout = weaveTimeout)
        // Not runCatchingCancellable: a cancellation reaching the caller is one of the outcomes under test.
        val failure = try {
            withTimeout(callerTimeout) { loom.weave(Rendezvous.New(Pattern("solo"))) }
            null
        } catch (thrown: Exception) {
            thrown
        }
        return Outcome(failure, currentTime.milliseconds)
    }

    private class BrowseTimesOut(private val api: NwApi) : NwApi by api {
        override suspend fun startBrowsing(serviceType: String) {
            withTimeout(BROWSE_TIMEOUT) { awaitCancellation() }
        }
    }

    private companion object {
        val BROWSE_TIMEOUT = 2.seconds
    }
}
