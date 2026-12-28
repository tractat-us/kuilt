package us.tractat.kuilt.otel.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey

/** Every write waits for [gate], so a test can act while one is in flight. */
internal class GatedStore(private val inner: DurableStore = InMemoryDurableStore()) : DurableStore by inner {
    val gate = CompletableDeferred<Unit>()
    var waiting = 0
    override suspend fun write(key: StoreKey, bytes: ByteArray) {
        waiting++
        gate.await()
        inner.write(key, bytes)
    }
}

/** A scope the test can cancel, on the test's own scheduler. */
internal fun TestScope.ownScope() = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
