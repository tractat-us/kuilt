package us.tractat.kuilt.nw

import com.sun.jna.Callback
import com.sun.jna.Memory
import com.sun.jna.Pointer
import kotlinx.coroutines.test.StandardTestDispatcher
import us.tractat.kuilt.test.assertAll
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A [BridgeNwApi] dropped without [BridgeNwApi.close] must keep every callback it handed the dylib alive
 * until its runtime is destroyed (#4192).
 *
 * ## The hazard
 * JNA holds a callback weakly and frees its native trampoline once the callback object is collected. The
 * bridge's `Cleaner` runs `nw_runtime_destroy` once the bridge is unreachable, and until that destroy
 * returns the dylib may still call any of the seven callbacks. If the callbacks become unreachable along
 * with the bridge, a native callback in that window lands on a freed trampoline.
 *
 * ## The rig
 * A real trampoline fault cannot be reproduced on demand: whether JNA has already freed the closure when
 * the dylib calls it depends on which of two cleaners runs first. So the property is pinned one step
 * earlier, where it is deterministic. [WeakHoldingNativeLib] holds each callback the way JNA does, through a
 * [WeakReference]. Its `nw_runtime_destroy`, which only the bridge's `Cleaner` can call here, records any
 * callback already collected — a trampoline JNA would have freed — and then calls every survivor, which is
 * the dylib firing a callback inside the window. A full GC clears every weak reference to an object it
 * finds unreachable before the `Cleaner` sees the bridge, so a callback reachable only through the bridge
 * is always gone by the time the destroy runs: red every time, not sometimes.
 *
 * No coroutine runs: the bridge is built over a [StandardTestDispatcher] that nothing advances, and its
 * scheduler is dropped with it, so it cannot keep the bridge reachable.
 */
class BridgeNwApiCallbackLifetimeTest {

    @Test
    fun aBridgeDroppedUnclosedKeepsEveryCallbackAliveUntilItsRuntimeIsDestroyed() {
        val lib = WeakHoldingNativeLib()
        val bridge = dropAnUnclosedBridge(lib)

        val destroyed = collectUntilDestroyed(lib)

        assertAll(
            { assertNull(bridge.get(), "the rig must collect the bridge") },
            { assertEquals(true, destroyed, "the Cleaner must destroy the runtime of a collected bridge") },
            { assertEquals(CALLBACKS, lib.registered, "the rig must see all seven callbacks registered") },
            {
                assertEquals(
                    emptyList(),
                    lib.collectedBeforeDestroy.toList(),
                    "a callback collected before nw_runtime_destroy is a freed trampoline the dylib can still call",
                )
            },
            { assertEquals(CALLBACKS, lib.firedInWindow.get(), "every callback must survive a call inside the window") },
        )
    }

    /** Built in its own frame, so no local of the test method keeps the bridge reachable. */
    private fun dropAnUnclosedBridge(lib: NwNativeLib): WeakReference<BridgeNwApi> =
        WeakReference(BridgeNwApi(lib, FakeNwNativeLib.HOST, StandardTestDispatcher()))

    @Suppress("ExplicitGarbageCollectionCall")
    private fun collectUntilDestroyed(lib: WeakHoldingNativeLib): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GC_BOUND_SECONDS)
        while (System.nanoTime() < deadline) {
            System.gc()
            if (lib.destroyed.await(GC_POLL_MILLIS, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    /** Holds each callback the way JNA does, weakly, and plays the dylib's part in the destroy window. */
    private class WeakHoldingNativeLib : NwNativeLib by FakeNwNativeLib() {
        private val held = ConcurrentLinkedQueue<Pair<String, WeakReference<Callback>>>()
        val collectedBeforeDestroy = ConcurrentLinkedQueue<String>()
        val firedInWindow = java.util.concurrent.atomic.AtomicInteger(0)
        val destroyed = CountDownLatch(1)
        val registered: Int get() = held.size

        private fun hold(name: String, cb: Callback) {
            held += name to WeakReference(cb)
        }

        override fun nw_set_endpoint_found_callback(handle: Pointer?, cb: NwNativeLib.EndpointFoundCallback) =
            hold("endpointFound", cb)

        override fun nw_set_connection_opened_callback(handle: Pointer?, cb: NwNativeLib.ConnectionOpenedCallback) =
            hold("connectionOpened", cb)

        override fun nw_set_bytes_received_callback(handle: Pointer?, cb: NwNativeLib.BytesReceivedCallback) =
            hold("bytesReceived", cb)

        override fun nw_set_connection_closed_callback(handle: Pointer?, cb: NwNativeLib.ConnectionClosedCallback) =
            hold("connectionClosed", cb)

        override fun nw_set_connection_closed_state_callback(
            handle: Pointer?,
            cb: NwNativeLib.ConnectionClosedStateCallback,
        ) = hold("connectionClosedState", cb)

        override fun nw_set_connection_viability_callback(handle: Pointer?, cb: NwNativeLib.ViabilityCallback) =
            hold("viability", cb)

        override fun nw_set_send_completed_callback(handle: Pointer?, cb: NwNativeLib.SendCompletedCallback) =
            hold("sendCompleted", cb)

        override fun nw_runtime_destroy(handle: Pointer?) {
            for ((name, ref) in held) {
                val cb = ref.get()
                if (cb == null) collectedBeforeDestroy += name else fire(cb)
            }
            destroyed.countDown()
        }

        /** The dylib calling a callback before its destroy has returned. A throw here would cross into native code. */
        private fun fire(cb: Callback) {
            when (cb) {
                is NwNativeLib.EndpointFoundCallback -> cb.invoke("endpoint", "service")
                is NwNativeLib.ConnectionOpenedCallback -> cb.invoke("conn", "", "")
                is NwNativeLib.BytesReceivedCallback -> cb.invoke("conn", Memory(1), 0)
                is NwNativeLib.ConnectionClosedCallback -> cb.invoke("conn", "")
                is NwNativeLib.ConnectionClosedStateCallback -> cb.invoke("conn", "")
                is NwNativeLib.ViabilityCallback -> cb.invoke("conn", 1)
                is NwNativeLib.SendCompletedCallback -> cb.invoke(1, 0)
                else -> error("unexpected callback ${cb::class}")
            }
            firedInWindow.incrementAndGet()
        }
    }

    private companion object {
        const val CALLBACKS = 7
        const val GC_BOUND_SECONDS = 30L
        const val GC_POLL_MILLIS = 50L
    }
}
