package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [NwNativeRuntime] is the only way to the dylib handle, so a released runtime is a handle nothing can
 * dereference (#4192). Once `NwLoom.close` can release a runtime a seam is still using, a call after the
 * destroy is reachable from consumer code, and on the real dylib it is a use-after-free.
 *
 * [HandleWatchingNativeLib] counts every call that reaches the handle after `nw_runtime_destroy`, which is
 * the one number a use-after-free shows up in without the dylib.
 */
class NwNativeRuntimeTest {

    @Test
    fun operationsAfterCloseNeverReachTheDestroyedHandle() = runTest {
        val lib = HandleWatchingNativeLib()
        val bridge = BridgeNwApi(lib, FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))
        bridge.close()

        val outcomes = mapOf(
            "startListening" to outcomeOf { bridge.startListening("name", "_kuilt._tcp") },
            "startBrowsing" to outcomeOf { bridge.startBrowsing("_kuilt._tcp") },
            "connect" to outcomeOf { bridge.connect(NwEndpoint("e", "s")) },
            "send" to outcomeOf { bridge.send(NwConnectionId("c"), byteArrayOf(1)) },
            "stopListening" to outcomeOf { bridge.stopListening() },
            "stopBrowsing" to outcomeOf { bridge.stopBrowsing() },
            "disconnect" to outcomeOf { bridge.disconnect(NwConnectionId("c")) },
        )

        assertAll(
            {
                assertEquals(
                    mapOf(
                        "startListening" to "IllegalStateException",
                        "startBrowsing" to "IllegalStateException",
                        "connect" to "IllegalStateException",
                        "send" to "NwSendFailedException",
                        "stopListening" to RETURNED,
                        "stopBrowsing" to RETURNED,
                        "disconnect" to RETURNED,
                    ),
                    outcomes,
                    "a start refuses, a send fails as a send, and a stop has nothing left to do",
                )
            },
            { assertEquals(1, lib.destroys.get(), "the close must destroy the runtime") },
            { assertEquals(0, lib.callsAfterDestroy.get(), "no operation may reach a destroyed handle") },
        )
    }

    private suspend fun outcomeOf(op: suspend () -> Unit): String =
        try {
            op()
            RETURNED
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failure::class.simpleName.orEmpty()
        }

    /**
     * A release while a native call is in flight must not destroy under it, and must not wait for it either:
     * the call may be one only the destroy would end. The destroy runs when the call returns, on its thread.
     */
    @Test
    fun aReleaseDuringACallDefersTheDestroyUntilTheCallReturns() {
        val lib = HandleWatchingNativeLib()
        val runtime = NwNativeRuntime(lib, FakeNwNativeLib.HOST)
        val inCall = CountDownLatch(1)
        val finishCall = CountDownLatch(1)
        val caller = thread {
            runtime.call({ error("the rig's call must start before the release") }) { handle ->
                nw_stop_listening(handle).also {
                    inCall.countDown()
                    finishCall.await(BOUND_SECONDS, TimeUnit.SECONDS)
                }
            }
        }
        val entered = inCall.await(BOUND_SECONDS, TimeUnit.SECONDS)

        runtime.release()
        val destroysWhileInCall = lib.destroys.get()
        finishCall.countDown()
        caller.join(TimeUnit.SECONDS.toMillis(BOUND_SECONDS))

        assertAll(
            { assertEquals(true, entered, "the rig's call must be in flight across the release") },
            { assertEquals(0, destroysWhileInCall, "the destroy must not run under a call in flight") },
            { assertEquals(1, lib.destroys.get(), "the call's return must run the deferred destroy") },
            { assertEquals(0, lib.callsAfterDestroy.get(), "no call may reach the handle after its destroy") },
        )
    }

    @Test
    fun aSecondReleaseDoesNotDestroyAgain() {
        val lib = HandleWatchingNativeLib()
        val runtime = NwNativeRuntime(lib, FakeNwNativeLib.HOST)

        runtime.release()
        runtime.release()

        assertEquals(1, lib.destroys.get(), "a second nw_runtime_destroy on one handle is a use-after-free")
    }

    /** Counts destroys, and every call on the handle that arrives after one. */
    private class HandleWatchingNativeLib : NwNativeLib by FakeNwNativeLib() {
        val destroys = AtomicInteger(0)
        val callsAfterDestroy = AtomicInteger(0)

        private fun touched(): Int {
            if (destroys.get() > 0) callsAfterDestroy.incrementAndGet()
            return 0
        }

        override fun nw_runtime_destroy(handle: Pointer?) {
            destroys.incrementAndGet()
        }

        override fun nw_start_listening(handle: Pointer?, serviceName: String, serviceType: String): Int = touched()

        override fun nw_stop_listening(handle: Pointer?): Int = touched()

        override fun nw_start_browsing(handle: Pointer?, serviceType: String): Int = touched()

        override fun nw_stop_browsing(handle: Pointer?): Int = touched()

        override fun nw_connect(handle: Pointer?, endpointId: String): Int = touched()

        override fun nw_disconnect(handle: Pointer?, connectionId: String): Int = touched()

        override fun nw_send_async(handle: Pointer?, connectionId: String, data: ByteArray, len: Int, sendId: Long): Int = touched()
    }

    private companion object {
        const val BOUND_SECONDS = 30L
        const val RETURNED = "returned"
    }
}
