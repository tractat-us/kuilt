@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: nothing runs on it here, a test only looks whether it is replaced
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertSame

class KeepingTimeJvmTest {
    @Test
    fun nothingIsReplaced() {
        assertSame(Dispatchers.Default, Dispatchers.Default.keepingTime())
        assertSame(EmptyCoroutineContext, EmptyCoroutineContext.keepingTime())
    }
}
