@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: nothing runs on it here, a test only looks whether it is replaced
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.Test
import kotlin.test.assertSame

/** What [keepingTime] leaves alone, on every target. What it replaces on Apple is in `KeepingTimeAppleTest`. */
class KeepingTimeTest {
    @Test
    fun aTestDispatcherStays() {
        listOf(StandardTestDispatcher(), UnconfinedTestDispatcher()).forEach { dispatcher ->
            val context = dispatcher + CoroutineName("a test's")
            assertSame(context, context.keepingTime())
        }
    }

    @Test
    fun aViewOfTheDefaultDispatcherStays() {
        val view = Dispatchers.Default.limitedParallelism(1)
        assertSame(view, view.keepingTime())
    }

    @Test
    fun anotherDispatcherStays() {
        assertSame(Dispatchers.Unconfined, Dispatchers.Unconfined.keepingTime())
    }

    /** A test's virtual time has no timers of the system's. */
    @Test
    fun strictTimersChangeNoOtherDispatcher() {
        listOf(StandardTestDispatcher(), Dispatchers.Unconfined, Dispatchers.Default).forEach { assertSame<Any?>(it, it.withStrictTimers()) }
    }
}
