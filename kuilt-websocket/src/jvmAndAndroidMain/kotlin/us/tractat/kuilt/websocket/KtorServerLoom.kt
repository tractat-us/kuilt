package us.tractat.kuilt.websocket

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.session.withPrincipal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Server-side [Loom] backed by Ktor WebSockets.
 *
 * Mounts a WebSocket route at [path] on the given [Application]. Each
 * incoming connection is wrapped directly in a [WebSocketSeam] — no
 * intermediate contract [Session] adapter. The raw
 * [io.ktor.server.websocket.DefaultWebSocketServerSession] is passed as the
 * common [io.ktor.websocket.DefaultWebSocketSession] supertype.
 *
 * **PeerId discovery:**
 *  - Server's [PeerId] is fixed at construction (defaults to a per-factory UUID).
 *  - Client's [PeerId] is read from the `?peer=<uuid>` query parameter set by
 *    [KtorClientLoom.join]. Connections without a `peer=` parameter are assigned
 *    an `anon-<uuid>` placeholder.
 *  - That id is the client's say-so. A principal from `principalExtractor` vouches for the
 *    connection, never for the id it announced: each accepted connection is its own seam, so
 *    nothing here maps an id across connections, and a hub that does trusts its authenticator's
 *    mapping of id to link (#3790; see [us.tractat.kuilt.core.RoomHubSeam]).
 *
 * @param dispatcher Scheduler for each per-connection seam's read/write loops; the loom
 *   confines it to a single thread via `limitedParallelism(1)`. Production default is
 *   [Dispatchers.IO]; tests inject [kotlinx.coroutines.test.UnconfinedTestDispatcher].
 * @param pingPeriod WebSocket ping period. A ping unanswered past the pong timeout (which tracks
 *   this value) tears the session down, so a **half-open** link — silently dead TCP, no FIN/RST —
 *   is detected in ~2×[pingPeriod] rather than the multi-minute TCP-RTO window, promptly and
 *   symmetrically on both ends. Defaults to [DEFAULT_PING_PERIOD]. **The client must also enable
 *   pings** (`install(WebSockets) { pingInterval = … }`) for its own half-open detection.
 *   **Trap:** if the host [Application] pre-installed the `WebSockets` plugin without a ping period,
 *   this value silently does not apply (Ktor installs the plugin once) — a loud warning is logged;
 *   configure `pingPeriod` on your own install in that case.
 * @param principalExtractor Derives a host-verified [Principal] from the accepting
 *   [ApplicationCall] (e.g. `call.principal<MyAuth>()?.let { Principal(it.id) }`). Runs in
 *   the WebSocket accept handler, where auth has already run, and the result rides the
 *   connection through to the admitted [us.tractat.kuilt.session.Member.principal], and to the
 *   [us.tractat.kuilt.session.admit.AdmissionRequest.principal] a host's policy decides a newcomer
 *   on — no out-of-band `peer → principal` map. Defaults to no attestation. It may suspend, to
 *   check a signature or ask a store, say: the seam is handed to [nextLink] only once it answers,
 *   so a slow extractor holds back that one upgrade and nobody else's.
 * @param connectivity Live device-reachability observer driving every accepted [Seam]'s
 *   [Seam.capability] (#1725). Defaults to [UnobservedConnectivity], under which a seam reports the
 *   honest [FabricAvailability.Unknown] floor exactly as before. A server loom runs on JVM or
 *   Android only: on Android supply `androidConnectivityObserver(context)`; on the desktop JVM
 *   there is no portable observer and this is meant to be left unwired (see [ConnectivityObserver]).
 *   Note it reports **this host's** reachability, never a connected client's.
 */
@OptIn(ExperimentalUuidApi::class)
public class KtorServerLoom(
    application: Application,
    private val path: String,
    public val selfPeerId: PeerId = PeerId("server-${Uuid.random()}"),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pingPeriod: Duration = DEFAULT_PING_PERIOD,
    private val principalExtractor: suspend (ApplicationCall) -> Principal? = { null },
    private val connectivity: ConnectivityObserver = UnobservedConnectivity,
) : Loom {
    /**
     * The **pre-connect** report — "can this fabric be attempted here", not "is the path up now".
     * See [KtorClientLoom.capability] for why [connectivity] feeds the seam rather than this (#1712).
     */
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = RELAY_ROLES,
            availability = FabricAvailability.Available,
        )

    private val connectionChannel = Channel<Seam>(capacity = Channel.UNLIMITED)

    init {
        installWebSocketsIfAbsent(application)
        application.routing {
            webSocket(path) {
                val clientPeerValue = call.request.queryParameters[PEER_QUERY_PARAM]
                val clientPeerId =
                    clientPeerValue
                        ?.let { PeerId(it) }
                        ?: PeerId("anon-${Uuid.random()}")
                val seam =
                    WebSocketSeam(
                        selfId = selfPeerId,
                        remoteId = clientPeerId,
                        session = this,
                        dispatcher = dispatcher.limitedParallelism(1),
                        roles = RELAY_ROLES,
                        connectivity = connectivity,
                    ).withPrincipal(principalExtractor(call))
                connectionChannel.send(seam)
                // Keep the WebSocket handler alive while the seam has the remote peer.
                seam.peers.first { clientPeerId !in it }
            }
        }
    }

    /**
     * Suspends until the next incoming WebSocket connection is established.
     * Returns a [Seam] for that connection.
     */
    public suspend fun nextLink(): Seam = connectionChannel.receive()

    /**
     * Establishes a [Seam]:
     * - [Rendezvous.New] — equivalent to [nextLink]; the [Pattern] is accepted for
     *   [Loom] compatibility but is not used.
     * - [Rendezvous.Existing] — not supported on the server loom; throws [UnsupportedOperationException].
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New -> nextLink()
            is Rendezvous.Existing ->
                throw UnsupportedOperationException(
                    "KtorServerLoom does not join advertisements. " +
                        "Use KtorClientLoom.join(WebSocketAdvertisement) for the client side.",
                )
        }

    private fun installWebSocketsIfAbsent(application: Application) {
        installWebSocketsWithPing(application, pingPeriod)
    }

    public companion object {
        /**
         * Default WebSocket ping period. A missed pong within one further ping period tears the
         * session down, so a half-open link is detected in ~2×[DEFAULT_PING_PERIOD] — bounded and
         * symmetric, versus the multi-minute TCP-RTO window a read-only side would otherwise wait.
         */
        public val DEFAULT_PING_PERIOD: Duration = 15.seconds
    }
}
