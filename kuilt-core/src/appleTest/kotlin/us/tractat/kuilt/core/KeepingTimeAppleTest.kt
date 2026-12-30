@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: what replaces it is the subject, and that runs on a real queue only
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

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
}
