package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real Netty server and a real client, whose sockets need real threads
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.PacedRig
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.ConnectionSource
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * A loom that dials a hub, over a real loopback socket.
 *
 * The host is a [peerMesh] on the one link that a [KtorConnectionSource] accepts, which is what a hub has for one client. It is no
 * `hubMesh`, because that one does not end with its last client, and the suite asks both ends to.
 */
abstract class HubSpokeConformance(
    private val spoke: (HttpClient, CoroutineDispatcher, MeshLimits) -> Loom,
) : SeamConformanceSuite() {
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var source: KtorConnectionSource
    private lateinit var httpClient: HttpClient
    private lateinit var accepted: AcceptedChannels
    private var port = 0

    @BeforeTest
    fun startServer() {
        val accepted = AcceptedChannels().also { this.accepted = it }
        server = embeddedServer(
            Netty,
            configure = {
                connector {
                    host = LOOPBACK_HOST
                    port = 0
                }
                channelPipelineConfig = { accepted.record(this) }
            },
        ) {
            source = KtorConnectionSource(this, PATH)
        }
        server.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
        httpClient = HttpClient(CIO) { install(ClientWebSockets) }
    }

    @AfterTest
    fun stopServer() {
        httpClient.close()
        server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
    }

    override fun newLoomPair(): Pair<Loom, Loom> {
        val joiner = spoke(httpClient, Dispatchers.Default, LIMITS)
        return OnRealTime(HubLoom(source, joiner.capability())) to OnRealTime(joiner)
    }

    /** A mesh's greeting has its time limit on the caller's clock, and the virtual one of `runTest` would run out at once. */
    private class OnRealTime(private val loom: Loom) : Loom {
        override fun capability(): TransportCapability = loom.capability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = withContext(Dispatchers.Default) { loom.weave(rendezvous) }
    }

    /** Both ends are meshes over the same kind of link, so the hub [says] what the spoke does. */
    private class HubLoom(private val source: ConnectionSource, private val says: TransportCapability) : Loom {
        override fun capability(): TransportCapability = says

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            peerMesh(rendezvous.selfId ?: HUB, listOf(source.accept()), Dispatchers.Default, limits = LIMITS)
    }

    /** The suite skips what a loom says it lacks. So a loom that says too little would pass, with fewer cases run. */
    @Test
    fun theLoomSaysAllThatItsSeamHas(): TestResult = runTest {
        val (hub, loom) = newLoomPair()
        val hosting = async { hub.host(Pattern("hub")) }
        val seam = loom.join(joinTag())
        val has = seam.capability.value
        val says = loom.capability()
        seam.close()
        hosting.await().close()
        assertAll(
            { assertEquals(has.features, says.features) },
            { assertEquals(has.confirmsFlush, says.confirmsFlush) },
        )
    }

    override fun joinTag(): Tag = joinTag(HUB)

    override fun joinTag(hostId: PeerId): Tag =
        WebSocketAdvertisement(url = "ws://$LOOPBACK_HOST:$port$PATH", serverPeerId = hostId, sessionName = "spoke")

    override fun pacedRig(): PacedRig = PacedRig(LIMITS.stallBound, Dispatchers.IO)

    /** Every link of a mesh is paced, and a paced link names its limit. */
    override fun payloadBudgetGap(): String? = null

    override fun flushFixture(): FlushFixture = FlushFixture.CannotHold(
        "a real Netty server and a real client leave no test-side hook between the seam and the socket. " +
            "PeerMeshConformanceTest holds a send on the same MeshSeam.",
    )

    /** Cuts the server's end of the pair's one socket, and closes neither seam. */
    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        check(host.state.value !is SeamState.Torn && joiner.state.value !is SeamState.Torn) {
            "rig: both seams must be live before the cut; got host=${host.state.value}, joiner=${joiner.state.value}"
        }
        val severed = accepted.sever()
        check(severed == 1) { "rig: the pair has one socket, and $severed were cut" }
        return true
    }

    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "the mesh's greeting over a real loopback socket: the spoke opens with only its own id and hears the hub's from its Hello. " +
                "The advertised id is not used.",
        )

    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)

    private companion object {
        const val PATH = "/hub-spoke-conformance"
        val HUB = PeerId("hub")

        /** Shorter than the mesh's own 10 s, to keep the test quick. */
        val LIMITS = MeshLimits(stallBound = 2.seconds)
    }
}

class KtorMeshClientLoomConformanceTest : HubSpokeConformance(
    { http, dispatcher, limits -> KtorMeshClientLoom(http, dispatcher, selfPeerId = SPOKE, limits = limits) },
)

class KtorHubLinkLoomConformanceTest : HubSpokeConformance(
    { http, dispatcher, limits ->
        KtorHubLinkLoom(http, dispatcher, weft = { HubDialContext(WebSocketDialContext(), SPOKE) }, limits = limits)
    },
)

private val SPOKE = PeerId("spoke")
