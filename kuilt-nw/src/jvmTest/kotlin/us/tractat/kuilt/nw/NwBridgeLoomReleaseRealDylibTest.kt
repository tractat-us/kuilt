package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real-socket harness through libkuilt.dylib — a real Network.framework link needs real threads, and the Cleaner under test runs on its own; there is no virtual-time option here
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.AssumptionViolatedException
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.assertAll
import java.lang.ref.WeakReference
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A desktop loom's native runtime, released both ways a consumer can let go of it (#4192), over a real
 * `127.0.0.1` TLS-PSK link through `libkuilt.dylib`.
 *
 * The joiner's loom owns its bridge, as `appleNwLoom`'s does, so its [NwLoom.close] destroys that bridge's
 * runtime. The host's loom owns nothing and is torn down by the test.
 *
 * **What these can and cannot red.** Each would crash the test JVM, not fail an assertion, if a call
 * reached a destroyed handle or a callback landed on a freed trampoline, and neither crash is
 * deterministic: whether one happens depends on what the dylib is doing at that instant. The deterministic
 * pins are `BridgeNwApiCallbackLifetimeTest` and `NwNativeRuntimeTest`. These prove the two paths end to
 * end on the real dylib: a closed or collected runtime really is destroyed, its peer really sees it go,
 * and nothing faults on the way.
 *
 * macOS-only, like the module's other real-dylib tests: off macOS every test here is skipped.
 */
class NwBridgeLoomReleaseRealDylibTest {
    private var lib: NwNativeLib? = null
    private val ownedByTest = mutableListOf<BridgeNwApi>()
    private val rendezvousHandles = mutableListOf<Pointer>()

    @AfterTest
    fun tearDown() {
        // ALLOW-runCatching: non-suspend @AfterTest teardown over JNA handles — no coroutine context, and one failing close must not skip the rest.
        ownedByTest.forEach { bridge -> runCatching { bridge.close() } }
        // ALLOW-runCatching: as above — non-suspend native handle disposal, after every runtime it served.
        rendezvousHandles.forEach { rv -> runCatching { lib?.nw_loopback_rendezvous_destroy(rv) } }
    }

    /**
     * The order a consumer is told not to use, and the one that reaches a destroyed handle if anything does:
     * the loom closes under a seam still open, and that seam then sends and closes.
     *
     * The joiner's loom comes from the factory body `appleNwLoom` runs, so this reds if the factory stops
     * handing the loom its bridge to own. The host must see the joiner leave **before** the joiner's seam
     * closes: the seam's own goodbye would satisfy that too, and then the test would prove nothing about the
     * destroy.
     */
    @Test
    fun aLoomClosedUnderALiveSeamDestroysItsRuntimeAndItsSeamFailsSafely() = runBlocking(Dispatchers.Default) {
        withTimeout(HARNESS_TIMEOUT) {
            val loaded = loadedOrSkip()
            val rv = rendezvous(loaded)
            val hostLoom = hostLoom(openBridge(loaded, SERVICE_TYPE, ROOM_KEY, loopbackRuntime(rv, dial = false)).also { ownedByTest += it })
            val joinerLoom = appleNwLoom(
                lib = loaded,
                opener = loopbackRuntime(rv, dial = true),
                serviceType = SERVICE_TYPE,
                roomKey = ROOM_KEY,
                selfId = PeerId("release-joiner"),
                policy = DeliveryPolicy.Reliable,
                weaveTimeout = WEAVE_TIMEOUT,
                wovenPathGrace = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
                weaveReturns = NwWeaveReturn.OnFirstPeer,
                maxQueuedBytes = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
                stallBound = NwLoom.DEFAULT_STALL_BOUND,
                replacementBound = NwLoom.DEFAULT_REPLACEMENT_BOUND,
            )
            val (hostSeam, joinerSeam) = weavePair(hostLoom, joinerLoom)
            val wovenBeforeClose = hostSeam.peers.value

            joinerLoom.close()
            val hostSawTheJoinerLeave = awaitOnlySelf(hostSeam)
            val joinerSendAfterClose = outcomeOf { joinerSeam.sendTo(hostSeam.selfId, "after close".encodeToByteArray()) }
            joinerSeam.close()
            hostSeam.close()

            assertAll(
                { assertEquals(setOf(hostSeam.selfId, joinerSeam.selfId), wovenBeforeClose, "the rig must weave the pair") },
                { assertTrue(joinerLoom.availability() is FabricAvailability.Unavailable, "a closed loom reports Unavailable") },
                {
                    assertTrue(
                        hostSawTheJoinerLeave,
                        "the destroyed runtime's peer must see it leave (the joiner's send after close: $joinerSendAfterClose)",
                    )
                },
            )
        }
    }

    /**
     * The hazard #4192 named: a woven seam dropped unclosed, its loom and bridge with it, with its peer
     * sending into it after the drop, so the dylib calls the dropped bridge's callbacks after the last strong
     * reference to it is gone.
     *
     * This one does red deterministically on one thing: the bridge must be collectable at all. A woven seam
     * parks collectors on its binding's path, listener and advertised-name flows for its whole life. While
     * the bridge inherited `NwApi`'s defaults, those were shared top-level objects that rooted the seam and the
     * bridge, so the `Cleaner` never ran. Revert the bridge's own flows and the first assertion reds.
     */
    @Test
    fun aWovenSeamDroppedUnclosedIsReleasedByTheCleaner() = runBlocking(Dispatchers.Default) {
        withTimeout(HARNESS_TIMEOUT) {
            val loaded = loadedOrSkip()
            val rv = rendezvous(loaded)
            val hostLoom = hostLoom(openBridge(loaded, SERVICE_TYPE, ROOM_KEY, loopbackRuntime(rv, dial = false)).also { ownedByTest += it })
            val (hostSeam, droppedBridge) = weaveAndDropTheJoiner(hostLoom, loaded, rv)

            val collected = sendWhileCollecting(hostSeam, droppedBridge)
            val hostSawTheJoinerLeave = awaitOnlySelf(hostSeam)
            hostSeam.close()

            assertAll(
                { assertEquals(true, collected, "the dropped bridge must become collectable, or the Cleaner can never run") },
                { assertNull(droppedBridge.get(), "the rig must collect the dropped bridge") },
                { assertTrue(hostSawTheJoinerLeave, "the Cleaner's destroy must disconnect the dropped seam's peer") },
            )
        }
    }

    /** Weave the pair and return only the host's seam and a weak handle on the joiner's bridge. */
    private suspend fun weaveAndDropTheJoiner(
        hostLoom: NwLoom,
        loaded: NwNativeLib,
        rv: Pointer,
    ): Pair<Seam, WeakReference<BridgeNwApi>> {
        val joinerBridge = openBridge(loaded, SERVICE_TYPE, ROOM_KEY, loopbackRuntime(rv, dial = true))
        val (hostSeam, _) = weavePair(hostLoom, ownedLoom(joinerBridge))
        return hostSeam to WeakReference(joinerBridge)
    }

    /**
     * Send a burst into the dropped seam, then only collect. The burst lands on the dropped bridge's callbacks
     * after its last strong reference is gone. The collecting is quiet because traffic keeps a seam reachable:
     * each arrival re-arms its inbound-silence watchdog, whose `delay` the dispatcher's timer queue holds.
     */
    @Suppress("ExplicitGarbageCollectionCall")
    private suspend fun sendWhileCollecting(hostSeam: Seam, dropped: WeakReference<BridgeNwApi>): Boolean {
        val joinerId = hostSeam.peers.value.single { it != hostSeam.selfId }
        val payload = "into the window".encodeToByteArray()
        repeat(BURST) { outcomeOf { hostSeam.sendTo(joinerId, payload) } }
        return withTimeoutOrNull(COLLECT_BOUND) {
            while (dropped.get() != null) {
                System.gc()
                delay(GC_POLL)
            }
            true
        } ?: false
    }

    private suspend fun awaitOnlySelf(seam: Seam): Boolean =
        withTimeoutOrNull(LEAVE_BOUND) { seam.peers.first { it == setOf(seam.selfId) } } != null

    private suspend fun weavePair(hostLoom: NwLoom, joinerLoom: NwLoom): Pair<Seam, Seam> {
        val pattern = Pattern(sessionName = "host", roomKey = ROOM_KEY)
        return coroutineScope {
            val host = async { hostLoom.weave(Rendezvous.New(pattern)) }
            val joiner = joinerLoom.weave(Rendezvous.New(pattern))
            host.await() to joiner
        }
    }

    private suspend fun outcomeOf(op: suspend () -> Unit): String =
        try {
            op()
            RETURNED
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failure::class.simpleName.orEmpty()
        }

    private fun hostLoom(api: NwApi): NwLoom =
        NwLoom(api, serviceType = SERVICE_TYPE, selfId = PeerId("release-host"), random = Random(0), weaveTimeout = WEAVE_TIMEOUT)

    /** A loom that owns [bridge], as `appleNwLoom`'s does. */
    private fun ownedLoom(bridge: BridgeNwApi): NwLoom = NwLoom(
        api = bridge,
        serviceType = SERVICE_TYPE,
        selfId = PeerId("release-joiner"),
        policy = DeliveryPolicy.Reliable,
        random = Random(1),
        weaveTimeout = WEAVE_TIMEOUT,
        wovenPathGrace = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
        weaveReturns = NwWeaveReturn.OnFirstPeer,
        maxQueuedBytes = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
        stallBound = NwLoom.DEFAULT_STALL_BOUND,
        replacementBound = NwLoom.DEFAULT_REPLACEMENT_BOUND,
        ownedBinding = bridge,
    )

    private fun loadedOrSkip(): NwNativeLib =
        (NwNativeLib.load() ?: throw AssumptionViolatedException("libkuilt.dylib is macOS-only; this test no-ops elsewhere."))
            .also { lib = it }

    private fun rendezvous(loaded: NwNativeLib): Pointer =
        requireNotNull(loaded.nw_loopback_rendezvous_create()) { "nw_loopback_rendezvous_create returned null" }
            .also { rendezvousHandles += it }

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        const val ROOM_KEY = "release-room-code"
        const val RETURNED = "returned"
        val WEAVE_TIMEOUT = LOOPBACK_CONFORMANCE_WEAVE_BACKSTOP
        val HARNESS_TIMEOUT = LOOPBACK_CONFORMANCE_WEAVE_BACKSTOP + 120.seconds
        val COLLECT_BOUND = 60.seconds
        val LEAVE_BOUND = 30.seconds
        val GC_POLL = 50.milliseconds
        const val BURST = 32
    }
}
