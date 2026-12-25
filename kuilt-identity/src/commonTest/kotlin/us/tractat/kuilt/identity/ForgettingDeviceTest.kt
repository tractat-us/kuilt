package us.tractat.kuilt.identity

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What [forgettingDevice] makes of each failure of a platform store's device forget (#4495). */
class ForgettingDeviceTest {
    /** A platform's own type becomes the promised one, carrying it; the promised ones pass through as they are. */
    @Test
    fun aPlatformFailureIsReportedAsThePromisedOne() = runTest {
        val platforms = PlatformFailure()
        val state = IllegalStateException("the grants could not be deleted")
        val store = PersonaKeyStoreUnavailableException("the directory is gone")
        val (fromPlatform, fromState, fromStore) = listOf(platforms, state, store).map { failure -> thrownBy { forgettingDevice { throw failure } } }

        assertAll(
            { assertSame<Throwable?>(platforms, assertIs<IllegalStateException>(fromPlatform, "wrapped: $fromPlatform").cause, "with its cause") },
            { assertSame<Throwable?>(state, fromState, "an IllegalStateException as it is") },
            { assertSame<Throwable?>(store, fromStore, "and the store's failure") },
        )
    }

    /** A caller cancelled during a file call gets its cancellation, though the call threw the platform's own type. */
    @Test
    fun aCancelledCallerGetsItsCancellation() = runTest {
        var thrown: Throwable? = null
        val caller: Job = launch {
            try {
                forgettingDevice {
                    currentCoroutineContext().cancel()
                    throw PlatformFailure()
                }
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        caller.join()

        assertIs<CancellationException>(thrown, "the caller's own cancellation: $thrown")
    }

    private class PlatformFailure : Exception("the platform's own")

    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: Exception) {
        e
    }
}
