package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real-socket TLS-PSK harness through libkuilt.dylib — a real Network.framework link needs real threads; there is no virtual-time option here
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Two desktop JVM looms, each over its own `libkuilt.dylib` runtime in one process, meet over TLS-PSK
 * only when they hold the same room key (#4189). The JVM twin of the Apple-side [NwWrongKeyRejectionTest]
 * pair: there the two `RealNwApi`s are Kotlin/Native objects; here every byte and every handshake goes
 * through the cdecl bridge, and every bridge is opened by [openBridge], the path `appleNwLoom` ships —
 * so the PSK these tests prove is the one derived from the room key a consumer passes.
 *
 * ## Loopback, not Bonjour
 * Each pair shares an in-process rendezvous: the host binds `127.0.0.1` and publishes its port, the joiner
 * dials it. The TCP connect always succeeds on loopback, so the only thing that can keep a link from
 * forming is the TLS handshake. Bonjour is not needed to prove that, and the real-network pass is the
 * `-P`-gated [NwBridgeBonjourTest].
 *
 * ## Two deadlines, one per arm
 * The matching-key pair is built by [loopbackLoomPair], so it weaves under
 * [LOOPBACK_CONFORMANCE_WEAVE_BACKSTOP]: a short deadline on a real handshake makes a contended host look
 * like a broken fabric (#2386). The refusal arm is the opposite case. Its weave is *expected* to time out,
 * so its deadline is its runtime, and it keeps the short [REFUSAL_WEAVE_TIMEOUT].
 *
 * ## What the refusal is told apart from
 * A wrong-key weave times out, and so would a joiner that never dialled at all. The refusal test therefore
 * also reads the formation dump the failure carries: the joiner saw the host, dialled it at least once,
 * and holds no link. A failed dial leaves nothing in the bridge's `connectionStates` (a connection that
 * never became ready is never published), so the dump is the one record of the attempts.
 *
 * macOS only: off macOS, or without the dylib, each test is skipped by an assumption.
 */
class NwBridgeTlsPskTest {

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        const val ROOM_KEY = "desktop-room-code"
        const val WRONG_ROOM_KEY = "desktop-room-code-WRONG"

        /**
         * The refusal arm's weave deadline. That weave always times out, so this bounds the arm's runtime;
         * it is never a gate on a handshake that should succeed, which gets the backstop instead.
         */
        val REFUSAL_WEAVE_TIMEOUT = 10.seconds

        /** Outer guard so a bug can never hang the runner; above the backstop, so it never preempts a weave. */
        val HARNESS_TIMEOUT = LOOPBACK_CONFORMANCE_WEAVE_BACKSTOP + 60.seconds

        /** The matching-key arm's weaves pass through this, as the loopback conformance suites' do. */
        val FAIL_FAST = LoopbackWeaveFailFast("NwBridgeTlsPskTest")

        /** The dial count of the one host a loopback joiner sees, in the loom's formation dump. */
        val DIAL_ATTEMPTS = Regex("""redialers=\[loopback-peer\(name=loopback-peer [^)]*attempts=(\d+)""")
    }

    private var lib: NwNativeLib? = null
    private val bridges = mutableListOf<BridgeNwApi>()
    private val rendezvousHandles = mutableListOf<Pointer>()

    @AfterTest
    fun tearDown() {
        // ALLOW-runCatching: non-suspend @AfterTest teardown over JNA handles — no coroutine context, and one failing close must not skip the rest.
        bridges.forEach { bridge -> runCatching { bridge.close() } }
        // ALLOW-runCatching: as above — the rendezvous goes after the runtimes that used it.
        rendezvousHandles.forEach { rv -> runCatching { lib?.nw_loopback_rendezvous_destroy(rv) } }
        bridges.clear()
        rendezvousHandles.clear()
    }

    /** A host and a joiner bridge over one loopback rendezvous, each holding its own room key. */
    private fun bridgePair(hostKey: String, joinerKey: String): Pair<BridgeNwApi, BridgeNwApi> {
        val loaded = NwNativeLib.load()
            ?: throw AssumptionViolatedException("libkuilt.dylib is macOS-only; this test no-ops elsewhere.")
        lib = loaded
        val rv = requireNotNull(loaded.nw_loopback_rendezvous_create()) { "nw_loopback_rendezvous_create returned null" }
        rendezvousHandles += rv
        val host = openBridge(loaded, SERVICE_TYPE, hostKey, loopbackRuntime(rv, dial = false))
        val joiner = openBridge(loaded, SERVICE_TYPE, joinerKey, loopbackRuntime(rv, dial = true))
        bridges += host
        bridges += joiner
        return host to joiner
    }

    private fun refusalLoom(api: NwApi, selfId: String, seed: Int): NwLoom =
        NwLoom(api, serviceType = SERVICE_TYPE, selfId = PeerId(selfId), random = Random(seed), weaveTimeout = REFUSAL_WEAVE_TIMEOUT)

    @Test
    fun theSameRoomKeyConnectsAndCarriesFramesBothWays() = runBlocking(Dispatchers.Default) {
        withTimeout(HARNESS_TIMEOUT) {
            val (hostApi, joinerApi) = bridgePair(ROOM_KEY, ROOM_KEY)
            val (hostLoom, joinerLoom) = loopbackLoomPair(
                failFast = FAIL_FAST,
                serviceType = SERVICE_TYPE,
                hostApi = hostApi,
                joinerApi = joinerApi,
                weaveDispatcher = Dispatchers.Default,
            )

            val hostWeave = async { hostLoom.weave(Rendezvous.New(Pattern(sessionName = "host", roomKey = ROOM_KEY))) }
            val joinerSeam = joinerLoom.weave(Rendezvous.New(Pattern(sessionName = "host", roomKey = ROOM_KEY)))
            val hostSeam = hostWeave.await()
            try {
                val atJoiner = async(start = CoroutineStart.UNDISPATCHED) { joinerSeam.incoming.first() }
                val atHost = async(start = CoroutineStart.UNDISPATCHED) { hostSeam.incoming.first() }
                hostSeam.sendTo(joinerSeam.selfId, "from the host".encodeToByteArray())
                joinerSeam.sendTo(hostSeam.selfId, "from the joiner".encodeToByteArray())
                val joinerGot = atJoiner.await()
                val hostGot = atHost.await()
                val both = setOf(hostSeam.selfId, joinerSeam.selfId)
                assertAll(
                    { assertNotEquals(hostSeam.selfId, joinerSeam.selfId, "two looms, two ids") },
                    { assertEquals(both, hostSeam.peers.value) },
                    { assertEquals(both, joinerSeam.peers.value) },
                    { assertEquals("from the host", joinerGot.decodeToString()) },
                    { assertEquals(hostSeam.selfId, joinerGot.sender) },
                    { assertEquals("from the joiner", hostGot.decodeToString()) },
                    { assertEquals(joinerSeam.selfId, hostGot.sender) },
                )
            } finally {
                joinerSeam.close()
                hostSeam.close()
            }
        }
    }

    @Test
    fun aDifferentRoomKeyIsRefusedByTheHandshake() = runBlocking(Dispatchers.Default) {
        withTimeout(HARNESS_TIMEOUT) {
            val (hostApi, joinerApi) = bridgePair(ROOM_KEY, WRONG_ROOM_KEY)
            val hostLoom = refusalLoom(hostApi, "desktop-host", seed = 0)
            val joinerLoom = refusalLoom(joinerApi, "desktop-intruder", seed = 1)

            // The host must be listening for the joiner to dial anything. It never reaches a peer either, so
            // its own timeout is swallowed; the joiner's outcome is the assertion.
            // No handler is needed (#4416): the one launch catches all but cancellation, which no handler is ever handed.
            val hostScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            hostScope.launch {
                runCatchingCancellable { hostLoom.weave(Rendezvous.New(Pattern(sessionName = "host", roomKey = ROOM_KEY))) }
            }
            try {
                val failure = assertFailsWith<NwUnreachableException> {
                    joinerLoom.weave(Rendezvous.New(Pattern(sessionName = "host", roomKey = WRONG_ROOM_KEY)))
                }
                // The weave's failure carries the loom's formation dump: whom it saw, how often it dialled each,
                // and the links it holds. A refusal is a host seen, dialled, and no link.
                val dump = failure.message.orEmpty()
                val dials = DIAL_ATTEMPTS.find(dump)?.groupValues?.get(1)?.toInt() ?: 0
                assertAll(
                    { assertTrue(dump.contains("timed out"), "an unreachable weave: $dump") },
                    { assertTrue(dump.contains("visible=[loopback-peer"), "the joiner saw the host: $dump") },
                    { assertTrue(dials >= 1, "the joiner dialled the host; a weave that never dialled is not a refusal: $dump") },
                    { assertTrue(dump.contains("links=[]"), "and no dial became a link: $dump") },
                )
            } finally {
                hostScope.cancel()
            }
        }
    }
}
