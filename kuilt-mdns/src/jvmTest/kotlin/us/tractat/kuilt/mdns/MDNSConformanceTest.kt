package us.tractat.kuilt.mdns

import io.ktor.client.HttpClient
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
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertFailsWith
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * Verifies that [MDNSPeerLinkFactory] satisfies every invariant in [SeamConformanceSuite]
 * over the **real localhost byte path**, skipping JmDNS multicast discovery.
 *
 * The host factory opens a real Netty WebSocket server; the joiner factory connects
 * via a directly-constructed [MDNSAdvertisement] at `127.0.0.1:<port>` — no mDNS
 * discovery, no multicast. JmDNS calls are absorbed by [CapturingJmDNS], which is
 * already present in this test source set.
 *
 * Real-multicast tests stay `-P`-gated in [MDNSMulticastIntegrationTest]:
 * ```
 * ./gradlew :kuilt-mdns:jvmTest -Pmdns.multicast.tests=true
 * ```
 *
 * ## Concurrent host/join
 *
 * `KtorServerLoom.host()` suspends until a client connects. The hardened
 * [SeamConformanceSuite] already drives every test with a concurrent
 * `async { host() }` / `async { join() }` pair, so no overrides are needed here.
 *
 * ## Teardown ordering — seams closed before clients
 *
 * Closing the [HttpClient] abruptly (without a prior [Seam.close]) leaves the server's
 * receive loop seeing an EOF, which surfaces as an uncaught exception in the next test's
 * [kotlinx.coroutines.test.runTest]. To avoid this, [newLoomPair] wraps each [Loom]
 * in a [TrackingLoom] that records every [Seam] it produces. [tearDown] closes those
 * seams (graceful WS close frame) before closing the clients and stopping the server.
 *
 * This makes the teardown self-contained and independent of the [WebSocketSeam]
 * abrupt-close fix that lives in PR #17.
 *
 * See ADR-001 §"mdns multicast bypass (verified, recommended)" for the rationale.
 */
class MDNSConformanceTest : SeamConformanceSuite() {

    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)


    override fun flushFixture(): FlushFixture = FlushFixture.JoinerUnsupported(
        "this harness's joiner is an OkHttp WebSocket client, whose session drops a frame past its own queue " +
            "with no error. The host's burst still runs; IdentifiedConformanceTest holds a send on the same " +
            "LinkSeam.",
    )

    private val hostWsPath = "/ws/mdns-conf-host"
    private val joinerWsPath = "/ws/mdns-conf-joiner"

    private var port: Int = 0
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var hostFactory: MDNSPeerLinkFactory

    // The joining factory backing the current pair, captured so injectSelfDial can drive the JOINING
    // end's own copy of the self-discovery guard (#2601). Fresh per newLoomPair; tests run one pair at
    // a time, sequentially. `null` until the first pair is built, which is the honest `false`.
    private var joinerFactory: MDNSPeerLinkFactory? = null

    private val joinerClients = mutableListOf<HttpClient>()
    private val openSeams = mutableListOf<Seam>()

    /** The connections [server] accepted, which [injectMidSessionDeath] severs itself (#4087). */
    private lateinit var accepted: AcceptedChannels

    /**
     * Binds port 0 and reads the port back off the *live* connector, then mounts the host factory
     * on the already-started [io.ktor.server.application.Application].
     *
     * Probing a free port with a throwaway `ServerSocket(0).use { it.localPort }` and re-binding the
     * number is a TOCTOU: the probe socket is closed before Netty binds, so on a loaded box another
     * process can take the port in that window and `@BeforeTest` dies with `BindException: Address
     * already in use` on a PR that cannot have caused it (#1590, #1749). Binding 0 has no window.
     *
     * The port is an **input** to the factory (it goes in the advertised record), so the factory
     * cannot be built inside the `embeddedServer` module lambda — that lambda runs during `start()`,
     * strictly before `resolvedConnectors()` can answer. [io.ktor.server.engine.EmbeddedServer.application]
     * is the same `Application` the lambda receives, and mounting a route on it after `start()`
     * works: [newLoomPair] has always built its joiner factory that way.
     */
    @BeforeTest
    fun setUp() {
        val accepted = AcceptedChannels().also { this.accepted = it }
        server = embeddedServer(
            Netty,
            configure = {
                connector {
                    port = 0
                    host = "127.0.0.1"
                }
                channelPipelineConfig = { accepted.record(this) }
            },
        ) { /* routes mounted post-start, see KDoc */ }
        server.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
        hostFactory = MDNSPeerLinkFactory(
            serviceType = MDNSServiceType("_kuilt-test._tcp"),
            application = server.application,
            jmdns = CapturingJmDNS(),
            port = port,
            wsPath = hostWsPath,
            httpClientFactory = ::freshJoinerClient,
        )
    }

    /**
     * Teardown order:
     * 1. Close every tracked [Seam] with [CloseReason.Normal] — sends a graceful WS close
     *    frame so the server's receive loop exits cleanly rather than seeing EOF.
     * 2. Close joiner [HttpClient]s — underlying TCP sockets released.
     * 3. Stop the Netty server.
     */
    @AfterTest
    fun tearDown() {
        runBlocking { openSeams.forEach { runCatchingCancellable { it.close(CloseReason.Normal) } } }
        openSeams.clear()
        joinerClients.forEach { it.close() }
        joinerClients.clear()
        if (this::server.isInitialized) server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
    }

    /**
     * Returns a host/joiner pair backed by the real Netty WebSocket transport.
     *
     * Both looms are wrapped in [TrackingLoom] so [tearDown] can close every [Seam]
     * produced by the test before the clients and server shut down.
     *
     * The host [MDNSPeerLinkFactory] was wired to [server]'s [Application] in [setUp].
     * The joiner is a fresh factory that mounts an unused route at [joinerWsPath]
     * (no client ever connects to it) and only uses its [Loom.join] path, delegating
     * directly to [KtorClientLoom] via its [HttpClient].
     */
    override fun newLoomPair(): Pair<Loom, Loom> {
        val joinerClient = freshJoinerClient()
        val joinerFactory = MDNSPeerLinkFactory(
            serviceType = MDNSServiceType("_kuilt-test._tcp"),
            application = server.application,
            jmdns = CapturingJmDNS(),
            port = port,
            wsPath = joinerWsPath,
            httpClientFactory = { joinerClient },
        )
        this.joinerFactory = joinerFactory
        return TrackingLoom(hostFactory) to TrackingLoom(joinerFactory)
    }

    /**
     * The [MDNSAdvertisement] the joiner uses.
     *
     * Constructed directly with the host's [MDNSPeerLinkFactory.selfPeerId] and
     * [port] — no mDNS discovery involved. The joiner's [Loom.weave] call converts
     * this to a [us.tractat.kuilt.websocket.WebSocketAdvertisement] and connects
     * via [HttpClient] over the real Netty socket.
     */
    override fun joinTag(): Tag = advertisement(hostFactory.selfPeerId)

    /** The record's TXT names the host's id, so a host woven as [hostId] is advertised as [hostId]. */
    override fun joinTag(hostId: PeerId): Tag = advertisement(hostId)

    private fun advertisement(serverPeerId: PeerId): Tag =
        MDNSAdvertisement(
            host = "127.0.0.1",
            port = port,
            serverPeerId = serverPeerId,
            sessionName = "host",
            wsPath = hostWsPath,
        )

    /**
     * Prove the mDNS self-dial guard (#1489 / the #1466 class one transport up). JmDNS / NWBrowser
     * deliver a device its OWN advertisement, so a symmetric advertise+browse peer can be handed
     * its own record and dial itself.
     *
     * Unlike a multi-peer mesh fabric (e.g. `NwSeam`), mDNS's self-dial defense is **not** a
     * seam-level drop: the transport is a per-connection **2-peer WebSocket relay**, so a
     * self-connection can never reach a live host seam to be dropped there. The defense is a
     * fail-fast `require(serverPeerId != selfPeerId)` at [MDNSPeerLinkFactory.weave] (the choke
     * point where both ids are in scope; also exercised directly by [MDNSSelfDiscoveryFilterTest]).
     *
     * We prove it by driving **each** factory to dial its OWN advertisement and asserting the refusal.
     * Because the guard throws before any connection forms, the live seams are untouched — so the
     * suite's no-self-echo / peers-unchanged / stays-Woven assertions in [selfDialIsRejected] hold as
     * required, at both ends.
     *
     * **The joining end is a real second site, not a formality (#2601).** `selfPeerId` is per-factory,
     * so the joiner refuses a *different* id than the host does; and this is the one harness where the
     * guard does not live in the seam at all, which is exactly why the joining end could have been
     * left unguarded without any host-side symptom. What it is not is two independent implementations:
     * both factories are `MDNSPeerLinkFactory`, so the arm pins that the joining call site reaches the
     * `require`, not that a second guard exists.
     */
    override suspend fun injectSelfDial(host: Seam, joiner: Seam): Boolean {
        val joinerFactory = this.joinerFactory ?: return false
        refuseToDialItself(hostFactory, hostWsPath)
        refuseToDialItself(joinerFactory, joinerWsPath)
        return true
    }

    /** Drive [factory] to dial an advertisement carrying its own `selfPeerId`, and require the refusal. */
    private suspend fun refuseToDialItself(factory: MDNSPeerLinkFactory, wsPath: String) {
        val selfAdvertisement = MDNSAdvertisement(
            host = "127.0.0.1",
            port = port,
            serverPeerId = factory.selfPeerId,
            sessionName = "self",
            wsPath = wsPath,
        )
        assertFailsWith<IllegalArgumentException> {
            factory.weave(Rendezvous.Existing(selfAdvertisement))
        }
    }

    /** Proven: the factory refuses to dial its own advertisement, so no gap. */
    override fun selfDialDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /**
     * Inject a mid-session transport death by cutting the server's end of the live connection and
     * then stopping the Netty server under the session — the same rig `WebSocketConformanceTest`
     * uses, one transport up. The byte path here IS a WebSocket (mDNS supplies only discovery, which
     * this harness bypasses), so cutting it drops the connection for both the host seam and the joiner
     * seam without either calling `close()`. The server is per-test (fresh in [setUp]) and
     * [tearDown]'s stop is idempotent, so this affects nothing else.
     *
     * ## Why the rig severs the connection itself (#4087)
     *
     * `server.stop(0, 500)` alone sometimes left the accepted socket open after every event loop had
     * terminated, so the joiner never saw end-of-stream, stayed `Woven`, and the suite hung to
     * `runTest`'s 30 s backstop with nothing naming the cause. [AcceptedChannels.sever] closes the
     * connection through its live event loop first, so the death no longer depends on how `stop()`
     * shuts its loops down. [AcceptedChannels.requireAllClosed] then fails at once, with the Netty, JDK
     * socket and seam states, if any accepted connection is still open — the check that turns a broken
     * sever back into a fast, named red rather than a silent 30 s wait.
     *
     * ## Why the rig asserts its own precondition
     *
     * The `check`s are the difference between a conversion and a false green (#1442, #2640).
     * Returning `true` obliges [SeamConformanceSuite.incomingCompletesOnInjectedMidSessionDeath] to
     * assert — but that assertion only reads *terminal* state, so it would pass just as happily on a
     * pair that was already `Torn` before this ran, crediting a tear this rig did not cause. Asserting
     * liveness first, and that exactly the pair's one connection was cut, makes the injection prove it
     * is the thing being observed. Same argument, same shape, as `dropBothEnds` in `:kuilt-conformance`.
     */
    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        check(host.state.value !is SeamState.Torn && joiner.state.value !is SeamState.Torn) {
            "mid-session-death rig precondition: both seams must be live before the server is " +
                "stopped, or the obligation would pass on a tear this rig did not cause; got " +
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

    /** Proven: this harness cuts the transport and stops the server, so no gap (#1442). */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    // identical byte path to websocket — plaintext ws:// to a host-peer hub;
    // joiner↔joiner frames traverse the host; no path observer either (#1712).
    override fun capabilities(): SeamCapabilities = SeamCapabilities.FULL.copy(
        securesTransport = false,
        meshDelivery = false,
        reportsLiveCapability = false,
    )

    override fun capabilityGaps(): Map<String, String> = mapOf(
        "securesTransport" to CapabilityGaps.SECURES_TRANSPORT,
        "meshDelivery" to CapabilityGaps.MESH_DELIVERY,
        "reportsLiveCapability" to CapabilityGaps.LIVE_CAPABILITY,
    )

    /**
     * #2591/#2605: the joiner's roster is filled before a byte moves, so the joiner arm cannot fail
     * here — and #2605 triaged whether a real join-path fixture is constructible. It is not, and the
     * tempting fix is the one that does not work: routing this harness through **real** discovery
     * would not convert the arm, because the id is *in the record*.
     */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.FilledByConstruction(
            "a seeded roster, seeded by the FABRIC rather than by this fixture's discovery bypass: " +
            "MDNSAdvertisement carries a required serverPeerId, MDNSPeerLinkFactory.weave copies it into the " +
            "WebSocketAdvertisement it dials with, and the resulting seam is LinkSeam-backed, so it opens at " +
            "setOf(selfId, remoteId). Building the tag by hand rather than by browsing is therefore NOT what " +
            "makes this arm unfalsifiable - MDNSServiceDiscoverer.toAdvertisement reads the same id out of " +
            "the record's TXT_KEY_PEER_ID, so a joiner that discovered the host over real multicast would " +
            "hold it just as early. The joiner learns WHERE its peer is; it is told WHO its peer is. " +
            "Converting the arm would need an in-band preamble on the WebSocket transport under it, not a " +
            "different fixture. Triage recorded at https://github.com/tractat-us/kuilt/issues/2605.",
        )

    // ── Private helpers ──────────────────────────────────────────────────────

    private fun freshJoinerClient(): HttpClient =
        HttpClient(OkHttp) { install(ClientWebSockets) }
            .also { joinerClients += it }

    /**
     * Delegates every [weave] call to [delegate] and records the returned [Seam]
     * in [openSeams] so [tearDown] can close it gracefully.
     */
    private inner class TrackingLoom(private val delegate: Loom) : Loom {
        override fun capability(): TransportCapability = delegate.capability()

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            delegate.weave(rendezvous)
                .also { openSeams += it }
    }
}
