@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [keepingTime] while an app computes on every core (#4978).
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 * Each test has a control beside it: a plain `delay` on [Dispatchers.Default], which must not end meanwhile. If it does, the machine was not busy enough
 * to show anything.
 */
class KeepingTimeAppLoadTest {
    @Test
    fun aWaitEndsWhileTheAppComputes() = inTime(BusyWork.YIELDS, on = Dispatchers.Default.keepingTime()) { delay(WAIT) }

    @Test
    fun aWaitEndsWhileTheAppNeverYields() = inTime(BusyWork.NEVER_YIELDS, on = Dispatchers.Default.keepingTime()) { delay(WAIT) }

    /** The queue hands its priority on to what it wakes. Without one of its own it would wake the rest of the work in vain. */
    @Test
    fun whatItWakesOnTheDefaultDispatcherGoesOn() = inTime(BusyWork.YIELDS, on = Dispatchers.Default) {
        withContext(Dispatchers.Default.keepingTime()) { delay(WAIT) }
    }

    /** A flush of a paced link ends once the far end has reported the last frame, and that report waits for a timer. */
    @Test
    fun aPacedLinkReportsWhileTheAppComputes() {
        val (left, right) = connectionPair()
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val (near, far) = runBlocking {
                val near = async { greeted(left, PeerId("near"), Dispatchers.Default, emptySet()) }
                val far = async { greeted(right, PeerId("far"), Dispatchers.Default, emptySet()) }
                near.await() to far.await()
            }
            scope.launch { far.incoming.collect { } }
            inTime(BusyWork.YIELDS, on = Dispatchers.Default) {
                near.broadcast(ByteArray(1))
                assertEquals(FlushOutcome.Drained, near.flush(LOAD))
            }
            runBlocking {
                near.close()
                far.close()
            }
        }
    }

    /** [wait] runs [on] a dispatcher. It is given [LOAD] to end, and has to end within [IN_TIME]. */
    private fun inTime(work: BusyWork, on: CoroutineContext, wait: suspend () -> Unit) {
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            var took: Duration? = null
            var plain: Duration? = null
            whileAppIsBusy(work) {
                val began = TimeSource.Monotonic.markNow()
                val control = CompletableDeferred<Duration>()
                scope.launch {
                    delay(WAIT)
                    control.complete(began.elapsedNow())
                }
                // In a coroutine of its own: one that gets no turn cannot end when it is cancelled either.
                val ended = CompletableDeferred<Duration>()
                scope.launch(on) {
                    wait()
                    ended.complete(began.elapsedNow())
                }
                took = withTimeoutOrNull(LOAD) { ended.await() }
                plain = withTimeoutOrNull(LOAD - began.elapsedNow()) { control.await() }
            }
            println("KEEPING-TIME work=$work plain=$plain took=$took")
            assertNull(plain, "a plain delay ended, so the app did not keep every core busy")
            assertTrue((took ?: Duration.INFINITE) < IN_TIME, "a wait of $WAIT ended after $took")
        }
    }

    private companion object {
        val WAIT = 100.milliseconds
        val IN_TIME = 500.milliseconds
        val LOAD = 2.seconds
    }
}
