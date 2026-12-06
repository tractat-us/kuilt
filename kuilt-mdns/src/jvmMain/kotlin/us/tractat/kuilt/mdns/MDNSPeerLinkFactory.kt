package us.tractat.kuilt.mdns

import io.ktor.server.application.Application
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.websocket.KtorClientLoom
import us.tractat.kuilt.websocket.KtorServerLoom
import us.tractat.kuilt.websocket.WebSocketAdvertisement
import javax.jmdns.JmDNS

/**
 * [Loom] that combines Bonjour / mDNS discovery with WebSocket
 * transport.
 *
 * **Separation of concerns:** this module is responsible only for *discovery*
 * (advertising the local peer, discovering remote peers). Actual bytes flow
 * over a WebSocket [Seam] provided by `:kuilt-websocket`.
 *
 * **[open]** — hosts a new session:
 *  1. Starts a Ktor WebSocket server on a free port (using [application]).
 *  2. Registers an mDNS service so nearby peers can find it.
 *  3. Returns the server's [Seam] (via [KtorServerLoom]).
 *
 * **[join]** — joins an existing session from a discovered [MDNSAdvertisement]:
 *  1. Converts the [MDNSAdvertisement] to a [WebSocketAdvertisement].
 *  2. Delegates to [KtorClientLoom] — exactly one TCP + WebSocket
 *     connection, no mDNS state on the joiner side.
 *
 * **Lifecycle:** the [jmdns] instance is shared and not closed by this factory.
 * Callers are responsible for closing it when all sessions are done.
 *
 * @param serviceType The mDNS service type. Supply the canonical base form
 *   (e.g. `MDNSServiceType("_myapp._tcp")`) — platform-specific suffixes are
 *   applied internally by the advertiser and discoverer.
 * @param application Ktor [Application] to mount the WebSocket server route on
 *   (only needed for the [open] path).
 * @param jmdns JmDNS instance used for service registration/discovery.
 * @param port Port for the local WebSocket server (default: a random free port
 *   is chosen — pass an explicit value for predictable tests).
 * @param wsPath WebSocket path to register and advertise.
 * @param httpClientFactory Factory for producing the Ktor HttpClient used on
 *   the joiner side. Callers supply this so they control the client lifecycle.
 * @param selfId This peer's fabric identity, on **both** paths — announced in the mDNS TXT
 *   record when hosting, and presented as `?peer=` when joining. Defaults to a fresh random
 *   [PeerId], distinct on every construction. One value for both paths is what makes
 *   [selfPeerId] and the self-dial guard below mean the same thing on either side.
 * @param dispatcher Schedules the woven seam's read/write loops, on both the hosting and the
 *   joining path. It is a *scheduler*, never a mutual-exclusion mechanism — the seam under it is
 *   thread-safe on its own, and the WebSocket looms confine it with `limitedParallelism(1)`
 *   themselves. Defaults to [Dispatchers.IO], matching [MDNSMultiAcceptHost]'s `serverDispatcher`.
 *   It must be a real dispatcher: the transport is a live Ktor WebSocket, so a virtual
 *   `TestDispatcher` here would never run the socket loops at all.
 * @see mdnsLoom the convention-shaped entry point (#1430); this constructor keeps its own
 *   older parameter order and stays the surface for dependency injection and tests.
 */
public class MDNSPeerLinkFactory(
    private val serviceType: MDNSServiceType,
    private val application: Application,
    private val jmdns: JmDNS,
    private val port: Int,
    private val wsPath: String = MDNSAdvertisement.DEFAULT_WS_PATH,
    private val httpClientFactory: () -> io.ktor.client.HttpClient,
    selfId: PeerId = freshPeerId(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Loom {
    private val serverFactory =
        KtorServerLoom(
            application = application,
            path = wsPath,
            selfPeerId = selfId,
            dispatcher = dispatcher,
        )

    private var advertiser: MDNSServiceAdvertiser? = null

    override fun capability(): TransportCapability =
        TransportCapability(
            roles = setOf(TransportRole.Discovery, TransportRole.WifiLan),
            availability = FabricAvailability.Available,
        )

    /**
     * Establishes a [Seam], presenting [Rendezvous.selfId] when the rendezvous chooses one and
     * [selfPeerId] otherwise:
     * - [Rendezvous.New] — registers the local peer via mDNS, then suspends until the first
     *   remote peer connects via WebSocket. The record's TXT names the id the seam presents, since
     *   that record is how a joiner learns who it reached.
     * - [Rendezvous.Existing] — joins an existing session described by an [MDNSAdvertisement].
     *
     * @throws IllegalArgumentException if the tag is not an [MDNSAdvertisement].
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New -> {
                registerMDNS(rendezvous.pattern, presenting = rendezvous.selfId ?: selfPeerId)
                serverFactory.weave(rendezvous)
            }
            is Rendezvous.Existing -> {
                val advertisement = rendezvous.tag
                require(advertisement is MDNSAdvertisement) {
                    "MDNSPeerLinkFactory only joins MDNSAdvertisement, got ${advertisement::class}"
                }
                // Self-discovery guard (#1489). JmDNS returns a device's OWN advertisement to its
                // own browser, so a symmetric advertise+browse peer can be handed its own record to
                // join — dialing itself (the #1466 recipe, one transport up). Refuse it: joining self
                // yields a self-connection whose remote is the id it presents. Consumers should
                // self-filter the discovery flow (see MDNSServiceDiscoverer.discoveries); this is the
                // fail-fast backstop where both ids are in scope.
                val presenting = rendezvous.selfId ?: selfPeerId
                require(advertisement.serverPeerId != presenting) {
                    "MDNSPeerLinkFactory refuses to dial itself: advertisement.serverPeerId == " +
                        "the joiner's own id (${presenting.value}). Filter self from the discovery flow before joining."
                }
                val wsAdvertisement =
                    WebSocketAdvertisement(
                        url = advertisement.wsUrl,
                        serverPeerId = advertisement.serverPeerId,
                        sessionName = advertisement.sessionName,
                    )
                KtorClientLoom(
                    httpClient = httpClientFactory(),
                    dispatcher = dispatcher,
                    selfPeerId = selfPeerId,
                ).weave(Rendezvous.Existing(wsAdvertisement, selfId = rendezvous.selfId))
            }
        }

    /**
     * The advertiser for the locally hosted session. `null` until [open] is
     * called. Exposed for testing; not part of the [Loom] contract.
     */
    public fun advertiser(): MDNSServiceAdvertiser? = advertiser

    /**
     * This peer's [PeerId] — the `selfId` it was built with. Exposed so callers can build
     * [MDNSAdvertisement]s for the local session without an extra lookup, and so the self-dial
     * guard in [weave] has something to compare a discovered advertisement against.
     *
     * The same value on both paths: it is the identity advertised when hosting *and* the one
     * presented as `?peer=` when joining.
     */
    public val selfPeerId: PeerId get() = serverFactory.selfPeerId

    private suspend fun registerMDNS(pattern: Pattern, presenting: PeerId) =
        withContext(Dispatchers.IO) {
            val a =
                MDNSServiceAdvertiser(
                    serviceType = serviceType,
                    jmdns = jmdns,
                    displayName = pattern.sessionName,
                    port = port,
                    selfId = presenting,
                    wsPath = wsPath,
                    // Default-on room-bound admission (#1189): advertise the host's
                    // room identity when the Pattern declared one; null = permissive.
                    roomKey = pattern.roomKey,
                )
            a.register()
            advertiser = a
        }
}
