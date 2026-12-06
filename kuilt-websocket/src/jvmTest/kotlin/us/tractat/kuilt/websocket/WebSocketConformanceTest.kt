package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SeamCapabilities
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * Verifies that the WebSocket fabric ([KtorServerLoom] / [KtorClientLoom]) satisfies
 * every invariant in [SeamConformanceSuite] over a **real loopback connection** —
 * a real Netty server, a real client on [clientEngine], real sockets and frames (ADR-001).
 *
 * [newLoomPair] returns `(KtorServerLoom, KtorClientLoom)` — the actual server and
 * client looms. The suite drives `host()`/`join()` concurrently for all tests, so
 * `KtorServerLoom.host()`'s suspend-until-client semantics are satisfied naturally.
 *
 * [@BeforeTest][BeforeTest] starts a real Netty server on a random free port.
 * [joinTag] returns a [WebSocketAdvertisement] pointing at it, which the suite
 * supplies to `KtorClientLoom.join()`.
 *
 * [@AfterTest][AfterTest] closes any open seams with [CloseReason.Normal] before
 * stopping the server, so the receive loop sees a graceful close rather than an
 * abrupt EOF — preventing uncaught coroutine exceptions from leaking across tests.
 */
open class WebSocketConformanceTest : SeamConformanceSuite() {

    /** A property rather than a constructor parameter: JUnit wants one constructor, with no arguments. */
    protected open val clientEngine: HttpClientEngineFactory<*> get() = OkHttp

    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)


    private val serverPath = "/ws/conformance"

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var serverLoom: KtorServerLoom
    private lateinit var httpClient: HttpClient
    private var port: Int = 0

    /** What the next handshake red needs to name its listener (#3754); rendered only on a failed dial. */
    private val forensics = HandshakeForensics(serverPath)

    /** The connections [server] accepted, which [injectMidSessionDeath] severs itself (#4087). */
    private lateinit var accepted: AcceptedChannels

    @BeforeTest
    fun setUp() {
        // Bind 0 and read the port back from the *live* connector. Probing a free port with a
        // throwaway `ServerSocket(0).use { it.localPort }` and re-binding the number is a TOCTOU:
        // the probe closes before Netty binds, so another process on a loaded box can take the port
        // in that window (`BindException: Address already in use` — #1590). Binding 0 has no window.
        // Bound to loopback, not the wildcard, so no other process can take this port's loopback
        // dials (#3754; see LOOPBACK_HOST).
        val accepted = AcceptedChannels().also { this.accepted = it }
        server = embeddedServer(
            Netty,
            configure = {
                connector {
                    port = 0
                    host = LOOPBACK_HOST
                }
                channelPipelineConfig = { accepted.record(this) }
            },
        ) {
            forensics.install(this)
            // BOTH looms take the observer, not just the client one. The suite's
            // `wovenSeamCapabilityIsHonest` reads the **host** seam — which is this server loom's —
            // so wiring only the client leaves the awaited transition unreachable and the test
            // hangs to the wall-clock backstop instead of failing (measured: 60 s, no assertion).
            serverLoom = KtorServerLoom(this, serverPath, connectivity = connectivity)
            forensics.routeInstalled()
        }
        server.start(wait = false)
        val connector = runBlocking { server.engine.resolvedConnectors().first() }
        forensics.serverStarted(connector)
        port = connector.port
        httpClient = HttpClient(clientEngine) { install(ClientWebSockets) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking {
            // Nothing to pre-close here — the suite's coroutineScope unwinds seams
            // when each test completes (test 5 explicitly closes; others let scope cancel).
        }
        if (this::httpClient.isInitialized) httpClient.close()
        if (this::server.isInitialized) server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
    }

    // ── SeamConformanceSuite binding ─────────────────────────────────────────
    //
    // The suite drives host()/join() concurrently for every test (including tests 1
    // and 5 which previously deadlocked on a raw KtorServerLoom). Returning real looms
    // here means the connection is established by the suite, not pre-wired by us.

    /**
     * A reachable device, published on the fake observer both looms are built with.
     *
     * **LOAD-BEARING — do not delete (#1725).** `reportsLiveCapability = true` selects the AWAITING
     * branch of [SeamConformanceSuite.wovenSeamCapabilityIsHonest], which blocks on
     * `capability.first { it.availability !is Unknown }` with no timeout, and since #1712 an
     * observer is the only thing that can satisfy it — the static loom report supplies roles only.
     * [FakeConnectivityObserver] starts at `null`, so an unseeded seam publishes `Unknown` forever:
     * the await would never complete and the test would die on `runTest`'s wall-clock backstop
     * rather than fail. `WebSocketSeamCapabilityTest.unobservedByDefaultReportsTheUnknownFloor`
     * pins that unseeded-floor behaviour directly, so the claim this comment rests on is asserted
     * somewhere rather than only asserted about.
     */
    private val connectivity = FakeConnectivityObserver(NetworkReachability.Reachable)

    override fun newLoomPair(): Pair<Loom, Loom> =
        serverLoom to ForensicLoom(KtorClientLoom(httpClient, connectivity = connectivity), forensics) { rendezvous ->
            (rendezvous as? Rendezvous.Existing)?.tag?.let { (it as? WebSocketAdvertisement)?.url } ?: "$rendezvous"
        }

    /** The rig's port is its own: a loopback thief cannot bind it while the rig holds it (#3754). */
    @Test
    fun aLoopbackListenerCannotTakeTheRigPort() = assertLoopbackThiefRefused(port)

    override fun flushFixture(): FlushFixture = FlushFixture.JoinerUnsupported(
        "OkHttp's session ignores what WebSocket.send returns, so a frame past its 16 MiB queue is dropped " +
            "with no error. The host's burst still runs; CioClientWebSocketConformanceTest is the other end.",
    )

    override fun joinTag(): Tag = advertisement(serverLoom.selfPeerId)

    /** The advertisement names the server's id, so a host woven as [hostId] is advertised as [hostId]. */
    override fun joinTag(hostId: PeerId): Tag = advertisement(hostId)

    /** Presents the id a rendezvous chooses, at both ends (#3954). */
    override fun chosenSelfIdGap(): String? = null

    private fun advertisement(serverPeerId: PeerId): Tag = WebSocketAdvertisement(
        url = "ws://$LOOPBACK_HOST:$port$serverPath",
        serverPeerId = serverPeerId,
        sessionName = "conformance-client",
    )

    /**
     * Inject a mid-session transport death by cutting the server's end of the live connection and
     * then stopping the Netty server — the underlying WebSocket connection drops for both the server
     * seam (host) and the client seam (joiner), without either calling `close()`. Per-test server
     * (fresh in [setUp]), so this only affects this test; [tearDown]'s stop is idempotent.
     *
     * **The rig severs the connection itself rather than trusting `stop()` (#4087).** `stop(0, 500)`
     * alone sometimes left the accepted socket open after every event loop had terminated: the client
     * never saw end-of-stream, stayed `Woven`, and the suite hung to `runTest`'s 30 s backstop with
     * nothing naming why (the shape of #3784's CIO hang). [AcceptedChannels.sever] closes it through
     * its live event loop first; [AcceptedChannels.requireAllClosed] fails at once, with the Netty,
     * JDK socket and seam states, if anything accepted is still open after `stop()` returns. The two
     * `check`s make the injection prove it is the thing observed (#1442, #2640): both seams live
     * before, and exactly the pair's one connection cut.
     */
    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        check(host.state.value !is SeamState.Torn && joiner.state.value !is SeamState.Torn) {
            "mid-session-death rig precondition: both seams must be live before the connection is cut, " +
                "or the obligation would pass on a tear this rig did not cause; got " +
                "host=${host.state.value}, joiner=${joiner.state.value}"
        }
        val severed = accepted.sever()
        check(severed == 1) {
            "mid-session-death rig: severed $severed accepted connections, but the pair rides exactly one; " +
                "host=${host.state.value}, joiner=${joiner.state.value}"
        }
        server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
        accepted.requireAllClosed { "host=${host.state.value}, joiner=${joiner.state.value}" }
        return true
    }

    /** Proven: this harness cuts the transport and stops the server, so no gap. */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /**
     * Plaintext `ws://`; relay/hub topology — frames traverse the server.
     *
     * `reportsLiveCapability = true` (#1725): [WebSocketSeam] drives its
     * [Seam.capability] from the [ConnectivityObserver] its loom was built with, whose real
     * bindings are `appleConnectivityObserver` (Network.framework),
     * `androidConnectivityObserver` (a `ConnectivityManager.NetworkCallback`), and
     * `browserConnectivityObserver` (`navigator.onLine`). Per the rule stated on
     * `NwBridgeLoopbackConformanceTest`, this flag tracks the **binding under test** rather than the
     * abstract fabric — and the binding under test here is wired to [connectivity], so it is off the
     * [us.tractat.kuilt.core.FabricAvailability.Unknown] floor.
     *
     * Two things that flag does *not* claim, both worth stating because the harness cannot:
     *  - **The desktop JVM has no observer**, by design — there is no portable OS reachability
     *    source there and synthesising one from socket state would report the *relay's* health as
     *    the *device's*. A plain `KtorClientLoom(httpClient)` on the JVM still reports the floor;
     *    `WebSocketSeamCapabilityTest.unobservedByDefaultReportsTheUnknownFloor` holds it there.
     *  - **That a platform emits readings is not proven by any of this.** A fake-injected signal
     *    demonstrates the seam's reaction, never the transport's emission; the Android and browser
     *    halves are device-only. Apple callback adaptation is covered by `AppleConnectivityObserverTest`;
     *    `AppleConnectivityObserverNetworkFrameworkTest` proves a real macOS path monitor delivers a
     *    first reading, but no test moves a real path, so a change in delivery is still a device check.
     */
    override fun capabilities(): SeamCapabilities = SeamCapabilities.FULL.copy(
        securesTransport = false,
        meshDelivery = false,
    )

    override fun capabilityGaps(): Map<String, String> = mapOf(
        "securesTransport" to CapabilityGaps.SECURES_TRANSPORT,
        "meshDelivery" to CapabilityGaps.MESH_DELIVERY,
    )

    /**
     * #2591/#2605: the joiner's roster is filled before a byte moves, so the joiner arm cannot fail
     * here — and #2605 triaged whether a real join-path fixture is constructible. It is not: the seed
     * is this fabric's **join contract**, not this fixture's convenience, so no rearrangement of the
     * harness reaches it.
     */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.FilledByConstruction(
            "a seeded roster, seeded by the FABRIC rather than by this fixture: WebSocketAdvertisement " +
            "carries a required serverPeerId, KtorClientLoom.weave passes it straight to WebSocketSeam as " +
            "remoteId, and identified()/LinkSeam opens at setOf(selfId, remoteId). This pairing sends no " +
            "in-band hello in either direction by design - identity crosses out of band, the client's in " +
            "the ?peer= query and the server's in the tag - so there is no code path on which this joiner " +
            "LEARNS its counterparty, and splitting the harness into two processes would change nothing. " +
            "Only giving the fabric a preamble would, which is a different fabric: KtorMeshClientLoom dials " +
            "a MuxServerLoom hub with MeshSeam's in-band MeshHello and learns the hub's PeerId from the " +
            "preamble it gets back, explicitly NOT from WebSocketAdvertisement.serverPeerId - so the " +
            "contrast is a deliberate design split, not an oversight here. That hub's own harness, " +
            "MuxServerLoomConformanceTest over an in-memory room fabric, declares TheJoinPath on the " +
            "strength of that Hello; KtorMeshClientLoom itself has no SeamConformanceSuite harness. What " +
            "the arm still implies here is that the dial succeeded, since weave() does not return without " +
            "a live socket. Triage recorded at https://github.com/tractat-us/kuilt/issues/2605.",
        )
}

/**
 * The same suite with a CIO client: the one client engine whose `Drained` is run rather than read, so a
 * burst from the joiner over a real socket happens here and nowhere else.
 */
class CioClientWebSocketConformanceTest : WebSocketConformanceTest() {
    override val clientEngine: HttpClientEngineFactory<*> get() = CIO

    override fun flushFixture(): FlushFixture = FlushFixture.CannotHold(
        "a real Netty server and a real CIO client leave no test-side hook between the seam and the socket. " +
            "The burst is what runs here, over the real close; IdentifiedConformanceTest holds a send on the " +
            "same LinkSeam.",
    )
}
