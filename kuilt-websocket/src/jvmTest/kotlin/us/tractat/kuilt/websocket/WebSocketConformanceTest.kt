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
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real Netty server and a real client, whose sockets need real threads
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.PacedRig
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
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
 *
 * It runs with [Paced] at both ends, and at each end alone, as `TcpConformanceTest` does.
 */
abstract class WebSocketConformance(
    private val clientEngine: HttpClientEngineFactory<*>,
    private val hostSettings: LinkSettings,
    private val joinerSettings: LinkSettings,
) : SeamConformanceSuite() {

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
            serverLoom = KtorServerLoom(
                application = this,
                path = serverPath,
                selfPeerId = PeerId("ws-host"),
                dispatcher = Dispatchers.IO,
                pingPeriod = KtorServerLoom.DEFAULT_PING_PERIOD,
                principalExtractor = { null },
                connectivity = connectivity,
                linkSettings = hostSettings,
            )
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
     * **LOAD-BEARING — do not delete (#1725).** The seam says it `watchesPath`, which selects the AWAITING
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

    override fun newLoomPair(): Pair<Loom, Loom> {
        val clientLoom = KtorClientLoom(
            httpClient = httpClient,
            dispatcher = Dispatchers.Default,
            selfPeerId = PeerId("ws-joiner"),
            weft = { WebSocketDialContext() },
            connectivity = connectivity,
            policy = DeliveryPolicy.Reliable,
            derivedIds = DerivedIdScope.PerRoom,
            linkSettings = joinerSettings,
        )
        val joiner = ForensicLoom(clientLoom, forensics) { rendezvous ->
            (rendezvous as? Rendezvous.Existing)?.tag?.let { (it as? WebSocketAdvertisement)?.url } ?: "$rendezvous"
        }
        return saying(serverLoom, hostSettings) to saying(joiner, joinerSettings)
    }

    private fun saying(loom: Loom, settings: LinkSettings): Loom = if (settings === PLAIN) PlainLoom(loom) else loom

    /** Says what an end does whose features are switched off. */
    private class PlainLoom(private val loom: Loom) : Loom by loom {
        override fun capability(): TransportCapability =
            loom.capability().copy(features = LinkFeatures.none("switched off"))
    }

    override fun pacedRig(): PacedRig = PacedRig(STALL_BOUND, Dispatchers.IO)

    /** A link paced at both ends publishes what one piece list may carry. No other WebSocket link knows a limit. */
    override fun payloadBudgetGap(): String? =
        if (hostSettings === PLAIN || joinerSettings === PLAIN) CapabilityGaps.PAYLOAD_BUDGET else null

    /** The rig's port is its own: a loopback thief cannot bind it while the rig holds it (#3754). */
    @Test
    fun aLoopbackListenerCannotTakeTheRigPort() = assertLoopbackThiefRefused(port)

    override fun flushFixture(): FlushFixture = when (clientEngine) {
        OkHttp -> FlushFixture.JoinerUnsupported(
            "OkHttp's session ignores what WebSocket.send returns, so a frame past its 16 MiB queue is dropped " +
                "with no error. The host's burst still runs; CioClientWebSocketConformanceTest is the other end.",
        )
        else -> FlushFixture.CannotHold(
            "a real Netty server and a real CIO client leave no test-side hook between the seam and the socket. " +
                "The burst is what runs here, over the real close; IdentifiedConformanceTest holds a send on the " +
                "same LinkSeam.",
        )
    }

    override fun joinTag(): Tag = advertisement(serverLoom.selfPeerId)

    /** The advertisement names the server's id, so a host woven as [hostId] is advertised as [hostId]. */
    override fun joinTag(hostId: PeerId): Tag = advertisement(hostId)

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

    /** #2591, #2605: the joiner learns the host's id from its Hello. The advertised id is only what it checks that against. */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "the greeting's Hello over a real loopback socket: the joiner hears the host's PeerId off the wire " +
                "before its LinkSeam exists, and refuses one that the advertisement did not name. Honest weakness: " +
                "that exchange is a PRECONDITION of weave() returning, so a join path that stopped recording the " +
                "peer would wedge the weave rather than red this arm.",
        )
}

/** Shorter than the fabric's own 10 s, to keep the test quick. */
private val STALL_BOUND = 2.seconds

@OptIn(CoreInternalApi::class)
private val PACES = LinkSettings().withStallBound(STALL_BOUND)

@OptIn(CoreInternalApi::class)
private val PLAIN = PACES.without(Paced)

class WebSocketConformanceTest : WebSocketConformance(OkHttp, PACES, PACES)

/**
 * The same suite with a CIO client: the one client engine whose `Drained` is run rather than read, so a
 * burst from the joiner over a real socket happens here and nowhere else.
 */
class CioClientWebSocketConformanceTest : WebSocketConformance(CIO, PACES, PACES)
class WebSocketOnlyTheHostPacesConformanceTest : WebSocketConformance(CIO, PACES, PLAIN)
class WebSocketOnlyTheJoinerPacesConformanceTest : WebSocketConformance(CIO, PLAIN, PACES)
