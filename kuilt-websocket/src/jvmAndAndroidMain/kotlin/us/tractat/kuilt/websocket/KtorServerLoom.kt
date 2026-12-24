package us.tractat.kuilt.websocket

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.DefaultWebSocketSession
import kotlinx.coroutines.CompletableDeferred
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
 * incoming connection waits for a [weave] (or [nextLink]), which wraps it directly in a
 * [WebSocketSeam] — no intermediate contract [Session] adapter. The raw
 * [io.ktor.server.websocket.DefaultWebSocketServerSession] is passed as the
 * common [io.ktor.websocket.DefaultWebSocketSession] supertype.
 *
 * **PeerId discovery:**
 *  - Server's [PeerId] is the one the weave's rendezvous chooses ([Rendezvous.selfId]), or else
 *    [selfPeerId], fixed at construction (defaults to a per-factory UUID). It never crosses the
 *    wire: the client learns it from [WebSocketAdvertisement.serverPeerId], and sends nothing that
 *    says which id it was told. So connections go to weaves in the order they arrive, whatever id
 *    each weave chose: two weaves waiting at once under different ids can each be handed the
 *    other's client. One id per loom keeps the pairing right, so hosting several ids at once needs
 *    one [KtorServerLoom], on its own [path], per id (#4182 tracks handing a connection to the
 *    weave for the id it was told). The seam is built when a weave takes the connection, since
 *    only the weave knows the id; until then nothing reads the connection.
 *  - Client's [PeerId] is read from the `?peer=<uuid>` query parameter set by
 *    [KtorClientLoom.join]. Connections without a `peer=` parameter are assigned
 *    an `anon-<uuid>` placeholder.
 *  - That id is the client's say-so. A principal from `principalExtractor` vouches for the
 *    connection, never for the id it announced: each accepted connection is its own seam, so
 *    nothing here maps an id across connections. A hub does, and refuses a live peer's id to a
 *    connection attested as someone else (#3790; see [us.tractat.kuilt.core.RoomHubSeam]).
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

    /**
     * Connections accepted and not yet woven. A connection whose weave was cancelled after taking it
     * is let go, so its handler ends and the socket closes rather than waiting for a seam forever.
     */
    private val accepted = Channel<AcceptedLink>(
        capacity = Channel.UNLIMITED,
        onUndeliveredElement = { it.letGo() },
    )

    init {
        installWebSocketsIfAbsent(application)
        application.routing {
            webSocket(path) {
                val clientPeerValue = call.request.queryParameters[PEER_QUERY_PARAM]
                val clientPeerId =
                    clientPeerValue
                        ?.let { PeerId(it) }
                        ?: PeerId("anon-${Uuid.random()}")
                val link = AcceptedLink(this, clientPeerId, principalExtractor(call))
                accepted.send(link)
                // Keep the WebSocket handler alive while the woven seam has the remote peer.
                val seam = link.woven.await() ?: return@webSocket
                seam.peers.first { clientPeerId !in it }
            }
        }
    }

    /**
     * Suspends until the next incoming WebSocket connection is established.
     * Returns a [Seam] for that connection, presenting [selfPeerId].
     */
    public suspend fun nextLink(): Seam = nextLinkAs(selfPeerId)

    /**
     * Establishes a [Seam]:
     * - [Rendezvous.New] — as [nextLink], presenting [Rendezvous.selfId] when it chooses one; the
     *   [us.tractat.kuilt.core.Pattern] is accepted for [Loom] compatibility but is not used. The
     *   client is told the server's id by its [WebSocketAdvertisement], so an advertisement for a
     *   chosen id names that id. The weave takes the next connection to arrive, whatever id its
     *   client was told, so one loom serves one id at a time (see [KtorServerLoom]).
     * - [Rendezvous.Existing] — not supported on the server loom; throws [UnsupportedOperationException].
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New -> nextLinkAs(rendezvous.selfId ?: selfPeerId)
            is Rendezvous.Existing ->
                throw UnsupportedOperationException(
                    "KtorServerLoom does not join advertisements. " +
                        "Use KtorClientLoom.join(WebSocketAdvertisement) for the client side.",
                )
        }

    /**
     * The next accepted connection, woven as a seam presenting [selfId]. The seam is built here rather
     * than on accept because only the weave knows the id it presents. Nothing between the receive and
     * handing the seam to the connection's handler suspends.
     */
    private suspend fun nextLinkAs(selfId: PeerId): Seam {
        val link = accepted.receive()
        val seam = try {
            WebSocketSeam(
                selfId = selfId,
                remoteId = link.clientPeerId,
                session = link.session,
                dispatcher = dispatcher.limitedParallelism(1),
                roles = RELAY_ROLES,
                connectivity = connectivity,
            ).withPrincipal(link.principal)
        } catch (failure: Throwable) {
            link.letGo()
            throw failure
        }
        link.woven.complete(seam)
        return seam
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

/**
 * A connection the route accepted, waiting for a weave to say which id its seam presents. Its handler
 * waits on [woven]: the seam, or `null` once no weave will take the connection.
 */
private class AcceptedLink(
    val session: DefaultWebSocketSession,
    val clientPeerId: PeerId,
    val principal: Principal?,
) {
    val woven = CompletableDeferred<Seam?>()

    /** No weave will take this connection, so its handler ends and closes it. */
    fun letGo() {
        woven.complete(null)
    }
}
