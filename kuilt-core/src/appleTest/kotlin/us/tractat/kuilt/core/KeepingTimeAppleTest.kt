@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: what replaces it is the subject, and that runs on a real queue only
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** What [keepingTime] replaces on Apple. What it leaves alone is in `KeepingTimeTest`. */
class KeepingTimeAppleTest {
    private val replaced get() = Dispatchers.Default.keepingTime()[ContinuationInterceptor]

    @Test
    fun theDefaultDispatcherIsReplacedAndTheRestStays() {
        val job = Job()
        val name = CoroutineName("an app's")
        val kept = (Dispatchers.Default + job + name).keepingTime()
        assertNotEquals<Any?>(Dispatchers.Default, kept[ContinuationInterceptor])
        assertSame(job, kept[Job])
        assertSame(name, kept[CoroutineName])
    }

    @Test
    fun noDispatcherCountsAsTheDefaultOne() {
        assertNotNull(EmptyCoroutineContext.keepingTime()[ContinuationInterceptor])
    }

    @Test
    fun eachCallHasAQueueOfItsOwn() {
        assertNotSame(replaced, replaced)
    }

    @Test
    fun whatIsReplacedIsNotReplacedAgain() {
        val once = Dispatchers.Default.keepingTime()
        assertNotSame<Any?>(Dispatchers.Default, once)
        assertSame(once, once.keepingTime())
    }

    @Test
    fun aWaitOnItEnds() = runBlocking {
        assertNotNull(replaced)
        withContext(Dispatchers.Default.keepingTime()) { delay(1.milliseconds) }
    }

    /** A timer of the queue's own, and not one of the coroutine library's. */
    @Test
    fun aTimeLimitOnItEnds() = runBlocking {
        val answer = withContext(Dispatchers.Default.keepingTime()) { withTimeoutOrNull(5.milliseconds) { awaitCancellation() } }
        assertNull(answer)
    }

    @Test
    fun aWaitOnItIsNotShort() = runBlocking {
        val took = withContext(Dispatchers.Default.keepingTime()) { measureTime { delay(20.milliseconds) } }
        assertTrue(took >= 20.milliseconds, "$took")
    }

    @Test
    fun aCancelledWaitOnItEndsAtOnce() = runBlocking {
        val took = measureTime {
            val waiting = launch(Dispatchers.Default.keepingTime(), start = CoroutineStart.UNDISPATCHED) { delay(1.hours) }
            waiting.cancelAndJoin()
        }
        assertTrue(took < 10.seconds, "$took")
    }

    /** `delay` takes any length. One whose nanoseconds do not fit into 64 bits is no short one. */
    @Test
    fun aWaitOfAnyLengthIsTaken() = runBlocking {
        val ended = withContext(Dispatchers.Default.keepingTime()) { withTimeoutOrNull(20.milliseconds) { delay(Long.MAX_VALUE - 1) } }
        assertNull(ended)
    }

    @Test
    fun strictTimersAreAskedForOnce() {
        val timed = Dispatchers.Default.keepingTime()
        val strict = timed.withStrictTimers()
        assertNotSame(timed[ContinuationInterceptor], strict[ContinuationInterceptor])
        assertSame(strict[ContinuationInterceptor], strict.withStrictTimers()[ContinuationInterceptor])
        assertSame(strict, strict.keepingTime())
    }

    @Test
    fun aWaitWithStrictTimersEnds() = runBlocking {
        val answer = withContext(Dispatchers.Default.keepingTime().withStrictTimers()) {
            delay(1.milliseconds)
            withTimeoutOrNull(5.milliseconds) { awaitCancellation() }
        }
        assertNull(answer)
    }
}
