package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the property is about the real Dispatchers.Default's threads, over a real Network.framework link
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.AssumptionViolatedException
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Sends the peer is not reading must not hold the bridge's threads (#4368). Through `libkuilt.dylib`, over a
 * real `127.0.0.1` TLS-PSK link.
 *
 * The peer is a bare runtime with no `bytesReceived` callback, so its `RealNwApi` takes one chunk off the socket
 * and asks for no more. Each send of [FRAME_BYTES] is a coroutine of its own on [Dispatchers.Default]. The
 * first few MiB are taken, and the rest wait. There are more of those than the dispatcher has threads, so if each held one,
 * nothing else on it would run. This test waits on `runBlocking`'s own thread, to be able to say so.
 *
 * macOS-only, like the module's other real-dylib tests: off macOS every test here is skipped.
 */
class BridgeNwApiStalledSendRealDylibTest {
    private var lib: NwNativeLib? = null
    private var rendezvous: Pointer? = null
    private var peer: Pointer? = null
    private var bridge: BridgeNwApi? = null

    @AfterTest
    fun tearDown() {
        bridge?.close()
        peer?.let { lib?.nw_runtime_destroy(it) }
        rendezvous?.let { lib?.nw_loopback_rendezvous_destroy(it) }
    }

    @Test
    fun stalledSendsLeaveDispatchersDefaultFreeAndEndWithTheBridge() = runBlocking {
        val api = linkToAPeerThatReadsNothing()
        val connection = checkNotNull(withTimeoutOrNull(BOUND) { api.connectionStates.first { it.isNotEmpty() } }).keys.single()
        val returned = AtomicInteger(0)
        // Not this test's children: sends that hold their threads could never be cancelled, and it would not return.
        val sending = RealThreadTestScope(Dispatchers.Default)
        val sends = List(SENDS) {
            sending.async {
                try {
                    api.send(connection, ByteArray(FRAME_BYTES))
                    TAKEN
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure::class.simpleName.orEmpty()
                } finally {
                    returned.incrementAndGet()
                }
            }
        }
        val takenWhileStalled = settled(returned)

        val defaultStillRuns = withTimeoutOrNull(BOUND) { sending.launch {}.join() } != null
        // A caller that gives up is let go at once, though the transport still has its bytes.
        val cancelled = withTimeoutOrNull(BOUND) { sends.last { it.isActive }.cancelAndJoin() } != null
        val closed = withTimeoutOrNull(BOUND) { withContext(Dispatchers.IO) { api.close() } } != null
        val outcomes = withTimeoutOrNull(BOUND) { sends.filterNot { it.isCancelled }.awaitAll() }

        val stalled = SENDS - takenWhileStalled
        assertAll(
            { sending.close() },
            { assertTrue(stalled > THREADS, "rig: more sends must be held than there are threads: $stalled of $SENDS, $THREADS threads") },
            { assertTrue(defaultStillRuns, "$stalled held sends must leave Dispatchers.Default a thread") },
            { assertTrue(cancelled, "a cancelled send must not wait for the peer") },
            { assertTrue(closed, "the close must not wait for the peer") },
            { assertNotNull(outcomes, "the close must end every held send") },
            {
                assertEquals(
                    mapOf(TAKEN to takenWhileStalled, "NwSendFailedException" to stalled - 1),
                    outcomes?.groupingBy { it }?.eachCount(),
                )
            },
        )
    }

    /** What [count] is once it has not moved for [QUIET]. */
    private suspend fun settled(count: AtomicInteger): Int {
        while (true) {
            val before = count.get()
            delay(QUIET)
            if (count.get() == before && before > 0) return before
        }
    }

    private suspend fun linkToAPeerThatReadsNothing(): BridgeNwApi {
        val native = NwNativeLib.load() ?: throw AssumptionViolatedException("libkuilt.dylib is macOS-only; this test no-ops elsewhere.")
        lib = native
        val key = NwPsk.derive(ROOM_KEY, SERVICE_TYPE)
        val shared = checkNotNull(native.nw_loopback_rendezvous_create()).also { rendezvous = it }
        fun runtime(dial: Int) = checkNotNull(
            native.nw_runtime_create_loopback(key.psk, key.psk.size, key.identity, key.identity.size, shared, dial),
        )
        val host = runtime(dial = 0).also { peer = it }
        check(native.nw_start_listening(host, "host", SERVICE_TYPE) == 0)
        val api = BridgeNwApi(native, runtime(dial = 1)).also { bridge = it }
        withContext(Dispatchers.Default) {
            val found = async(start = CoroutineStart.UNDISPATCHED) { api.endpointFound.first() }
            api.startBrowsing(SERVICE_TYPE)
            api.connect(found.await())
        }
        return api
    }

    private companion object {
        const val ROOM_KEY = "stalled-send-secret"
        const val SERVICE_TYPE = "_kuilt._tcp"
        const val FRAME_BYTES = 64 * 1024
        const val TAKEN = "taken"
        val THREADS = maxOf(2, Runtime.getRuntime().availableProcessors())
        val SENDS = 64 + 4 * THREADS

        /** Passed only by a wait that is failing. */
        val BOUND = 10.seconds
        val QUIET = 1.seconds
    }
}
