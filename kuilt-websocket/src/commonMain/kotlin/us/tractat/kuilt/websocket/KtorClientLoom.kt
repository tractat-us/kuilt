@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Weft
import us.tractat.kuilt.core.freshPeerId

/**
 * Client-side [Loom] backed by Ktor WebSockets.
 *
 * [join] connects directly to a [WebSocketAdvertisement] URL and returns a
 * 2-peer [WebSocketSeam] — no intermediate contract [Session] adapter.
 *
 * **Pairing:** `KtorClientLoom` ↔ [KtorServerLoom]/[KtorRoomHost] — a 2-peer relay with **no**
 * in-band handshake. It is **not** the client for a [us.tractat.kuilt.core.MuxServerLoom] hub:
 * that hub handshakes every spoke with an in-band `MeshHello` preamble a [WebSocketSeam] never
 * sends, so pointing this loom at one silently never completes admit. Use [KtorMeshClientLoom]
 * (hub-spoke mesh) for a `MuxServerLoom` hub.
 *
 * **PeerId discovery:**
 *  - Client's own [PeerId] is the one the rendezvous chooses ([Rendezvous.selfId]), or else
 *    [selfPeerId], fixed at construction. Either way it is appended as `?peer=<id>` on the dial so
 *    the server can read it, and the woven seam presents it.
 *  - Server's [PeerId] comes from [WebSocketAdvertisement.serverPeerId].
 *
 * **Stable identity across reconnects:** supplying [selfPeerId] gives this loom
 * a fixed fabric identity reused on every call to [weave]/[join]. This is required
 * for cluster-client failover: the server derives a learner [NodeId] from the
 * admitted [PeerId]; if a reconnect mints a new random id the server admits a
 * different learner and Raft routing breaks. The default mints a fresh random
 * identity per loom instance (mirroring the old per-join behaviour for callers
 * that do not need stable identity). See [#544](https://github.com/tractat-us/kuilt/issues/544).
 *
 * **Per-dial credentials:** [weft] is invoked fresh inside every [weave] call — the first dial
 * and every subsequent redial — so a caller can mint a single-use credential (e.g. a short-lived
 * WS ticket) that survives kuilt's transparent reconnect instead of being baked once into a
 * static [WebSocketAdvertisement.url]. See
 * [#1330](https://github.com/tractat-us/kuilt/issues/1330).
 *
 * **Cancelling a dial:** on the **CIO** or **Darwin** engine, a [weave] cancelled before it returns
 * leaves no socket behind, whatever the handshake had reached. The **OkHttp** engine does not abort a
 * dial the far end has not answered, so that socket lasts until OkHttp lets go. See
 * [ownedWebSocketSession], which this dials through and which states the exceptions.
 *
 * **HttpClient lifecycle:** the [httpClient] is not closed by this loom.
 * Callers are responsible for closing it when all connections are done.
 *
 * @param dispatcher Scheduler for the per-connection seam's read/write loops; the loom
 *   confines it to a single thread via `limitedParallelism(1)`. Production default is
 *   [Dispatchers.Default]; tests inject [kotlinx.coroutines.test.UnconfinedTestDispatcher].
 * @param selfPeerId The fabric identity this loom presents on every join whose rendezvous chooses
 *   none. Defaults to a random UUID minted once at construction; supply a deterministic value for
 *   stable cluster-client identity across reconnects.
 * @param weft Supplies a [WebSocketDialContext] fresh on every dial. Defaults to an empty
 *   context (no extra query params/headers).
 * @param connectivity Live device-reachability observer driving every woven [Seam]'s
 *   [Seam.capability] (#1725). Defaults to [UnobservedConnectivity] — the identity element, under
 *   which a seam reports the honest [FabricAvailability.Unknown] floor exactly as before. Supply
 *   `appleConnectivityObserver()` on Apple, `androidConnectivityObserver(context)` on Android,
 *   or `browserConnectivityObserver()` on wasmJs;
 *   the desktop JVM has no portable observer and is meant to be left unwired (see
 *   [ConnectivityObserver]).
 * @param policy Bounds every woven seam's inbox — capacity and overflow strategy. Defaults to
 *   [DeliveryPolicy.Reliable] (bounded, backpressured, lossless). Appended **last** deliberately:
 *   the parameter arrived with #2686, and inserting it among the existing ones would silently
 *   re-bind any positional caller. [webSocketLoomJoin] is the surface that carries the #1430
 *   argument order; this constructor keeps its own older one and stays the DI/test surface.
 * @param derivedIds how far a persona's derived id reaches over this loom. [DerivedIdScope.PerRoom],
 *   the default, gives a room acting as a stored persona an id of its own, so under a `MuxClientLoom`
 *   each such room rides its own socket. [DerivedIdScope.PerHub], naming the server this loom dials
 *   by its URL, gives every such room on that server one id, the persona's for that server, so one
 *   socket carries them all; the loom then dials no other URL. Declare it only for a server that
 *   links the rooms a socket carries anyway, never for a player's own device. An ephemeral persona
 *   stays per room whatever this says.
 * @throws IllegalArgumentException when [derivedIds] names a server by no URL a proof could be made
 *   out to.
 */
public class KtorClientLoom(
    private val httpClient: HttpClient,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    public val selfPeerId: PeerId = freshPeerId(),
    private val weft: Weft<WebSocketDialContext> = { WebSocketDialContext() },
    private val connectivity: ConnectivityObserver = UnobservedConnectivity,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    @IntroducedAt("0.7.9") derivedIds: DerivedIdScope = DerivedIdScope.PerRoom,
) : Loom {
    private val derivedIdScope: DerivedIdScope = hubIdScope(derivedIds)

    /**
     * The **pre-connect** report, deliberately unchanged by #1725: it answers "can this fabric be
     * attempted on this runtime" — a Ktor WebSocket client exists on every target — not "is the
     * device's path up right now", which is the live per-session [Seam.capability]'s job. Keeping
     * the two apart is the #1712 distinction; [connectivity] therefore feeds the seam, not this.
     * It carries the scope the app declared ([derivedIds]).
     */
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = RELAY_ROLES,
            availability = FabricAvailability.Available,
            derivedIdScope = derivedIdScope,
        )

    /**
     * Establishes a [Seam]:
     * - [Rendezvous.New] — not meaningful for a client; throws [UnsupportedOperationException].
     * - [Rendezvous.Existing] — connects to the [WebSocketAdvertisement] URL and returns a 2-peer [Seam].
     *
     * @throws UnsupportedOperationException for [Rendezvous.New].
     * @throws IllegalArgumentException if the tag is not a [WebSocketAdvertisement], or the dial
     *   context carries a device proof made out to another origin or path than its URL. Nothing is
     *   sent then.
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New ->
                throw UnsupportedOperationException(
                    "KtorClientLoom does not open sessions. " +
                        "Use join(WebSocketAdvertisement) to connect to an existing server.",
                )
            is Rendezvous.Existing -> {
                val advertisement = rendezvous.tag
                require(advertisement is WebSocketAdvertisement) {
                    "KtorClientLoom only joins WebSocketAdvertisement, got ${advertisement::class}"
                }
                requireScopedHub(derivedIdScope, advertisement.url)
                val selfId = rendezvous.selfId ?: selfPeerId
                val dialContext = weft()
                val urlWithPeer = dialContext.dialUrl(advertisement.url, selfId)
                val wsSession =
                    httpClient.ownedWebSocketSession(urlWithPeer) {
                        dialContext.headers.forEach { (key, value) -> header(key, value) }
                    }
                WebSocketSeam(
                    selfId = selfId,
                    remoteId = advertisement.serverPeerId,
                    session = wsSession,
                    dispatcher = dispatcher.limitedParallelism(1),
                    roles = RELAY_ROLES,
                    connectivity = connectivity,
                    policy = policy,
                )
            }
        }
}
