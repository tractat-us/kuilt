package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Weft
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkMemories
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.core.freshPeerId
import kotlin.random.Random

/**
 * Client-side [Loom] that joins a **hub-spoke mesh** — the spoke counterpart of a
 * [us.tractat.kuilt.core.MuxServerLoom] hub.
 *
 * [join] opens a WebSocket to the [WebSocketAdvertisement] URL and returns a mesh spoke
 * [Seam]: it exchanges the in-band greeting
 * ([us.tractat.kuilt.core.fabric.MeshSeam]'s Hello) so both ends learn each other's
 * [PeerId] over the wire. This is exactly what a `MuxServerLoom` hub requires — it
 * handshakes every accepted connection as a mesh spoke — and it is why this loom exists:
 * pointing a [KtorClientLoom] at a `MuxServerLoom` hub silently never completes admit
 * (a [KtorClientLoom] returns a 2-peer [WebSocketSeam] with **no** in-band handshake, so
 * the hub's preamble is never satisfied). Before this loom, every consumer hand-rolled the
 * `peerMesh(memory, listOf(WebSocketConnection(session)), dispatcher)` base itself.
 *
 * **Pairing:** `KtorMeshClientLoom` ↔ [us.tractat.kuilt.core.MuxServerLoom] hub — hub-spoke
 * mesh with a greeting. Contrast [KtorClientLoom] ↔ [KtorServerLoom]/[KtorRoomHost] —
 * a 2-peer relay with no in-band handshake.
 *
 * **PeerId discovery:**
 *  - This spoke's own [PeerId] is the one the rendezvous chooses ([Rendezvous.selfId]), or else
 *    [selfPeerId], fixed at construction. It is appended as `?peer=<id>` on the dial (mirroring
 *    [KtorClientLoom]) and, redundantly, carried in the in-band Hello.
 *  - The remote hub's [PeerId] is learned from the greeting it sends back — it does
 *    **not** come from [WebSocketAdvertisement.serverPeerId] (the mesh handshake is authoritative).
 *
 * **Keep one loom for as long as you dial.** It remembers how often this end has let the hub go. A hub that has one
 * mesh for all who dial it, such as `hostedMesh` or `hostedOverlay` in `:kuilt-gossip`, needs that number to see that your new link is
 * later than the dead one it may still hold. With a new loom for each dial, such a hub may never let you back in by
 * dialling alone ([us.tractat.kuilt.core.fabric.LinkMemory]). A [us.tractat.kuilt.core.MuxServerLoom] does not need
 * the number: it writes to the link it last heard you on, so your new one takes over with its first frame.
 *
 * **Stable identity across reconnects:** supplying [selfPeerId] gives this loom a fixed fabric
 * identity reused on every call to [weave]/[join] — required wherever a server derives a stable
 * learner identity from the admitted [PeerId]. The default mints a fresh random identity per loom
 * instance.
 *
 * **Per-dial credentials:** [weft] is invoked fresh inside every [weave] call, the first dial and
 * every redial, exactly as on [KtorClientLoom]. A [DeviceProofDialer] is the weft that proves this
 * device's key to the hub on every upgrade: `weft = { dialer.dialContext(url) }`.
 *
 * **Cancelling a dial:** on the **CIO** or **Darwin** engine, a [weave] cancelled before it returns
 * leaves no socket behind, whatever the handshake had reached: [ownedWebSocketSession] covers the
 * upgrade, and the mesh covers its preamble. The **OkHttp** engine does not abort a dial the far end
 * has not answered, so that socket lasts until OkHttp lets go. [ownedWebSocketSession] states the
 * exceptions.
 *
 * **HttpClient lifecycle:** the [httpClient] is not closed by this loom. Callers are responsible
 * for closing it when all connections are done.
 *
 * @param dispatcher Scheduler for the mesh spoke's per-link read loop; passed **directly** to
 *   [peerMesh] (which guards its own state with primitives — the dispatcher is scheduling-only,
 *   never a serialization crutch). Production default is [Dispatchers.Default]; tests inject a
 *   dispatcher derived from the test scheduler.
 * @param selfPeerId The fabric identity this loom presents on every join whose rendezvous chooses
 *   none. Defaults to a random UUID minted once at construction; supply a deterministic value for
 *   stable identity across reconnects.
 * @param random Source of the per-connection mesh nonce. Production defaults to [Random.Default];
 *   tests pass a seeded [Random] so the dedup tiebreak is deterministic.
 * @param policy Delivery policy for the spoke seam's inbound spool. Defaults to
 *   [DeliveryPolicy.Reliable].
 * @param weft Supplies a [WebSocketDialContext] fresh on every dial: its query params join the
 *   `?peer=` one, which a `peer` key in them never overrides, and its headers go on the upgrade.
 *   Defaults to an empty context. Appended **last**, so no positional caller is re-bound.
 *
 * @see KtorClientLoom the 2-peer relay client (pairs with [KtorServerLoom]/[KtorRoomHost]).
 * @see us.tractat.kuilt.core.MuxServerLoom the hub this spoke joins.
 * @see peerMesh the composition this loom produces — a peer-mesh spoke that latches Torn when the
 *   hub drops its single link (honouring the incoming-completes-on-Torn contract).
 */
public class KtorMeshClientLoom(
    private val httpClient: HttpClient,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    public val selfPeerId: PeerId = freshPeerId(),
    private val random: Random = Random.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val weft: Weft<WebSocketDialContext> = { WebSocketDialContext() },
) : Loom {
    /** Kept here and not in a seam, since a hub's client gets a new seam at each dial. One for each id it announces. */
    private val memories = LinkMemories()

    override fun capability(): TransportCapability =
        webSocketCapability(
            roles = setOf(TransportRole.ServerRelay, TransportRole.Data),
            watchesPath = Claim.No("a mesh does not follow its links' paths"),
            features = LinkFeatures.of { FeatureSupport.Shared },
        )

    /**
     * Establishes a mesh spoke [Seam]:
     * - [Rendezvous.New] — not meaningful for a client; throws [UnsupportedOperationException].
     * - [Rendezvous.Existing] — connects to the [WebSocketAdvertisement] URL and returns a mesh
     *   spoke [Seam] over one [WebSocketConnection], completing the greeting.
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
                    "KtorMeshClientLoom does not open sessions. " +
                        "Use join(WebSocketAdvertisement) to connect to a MuxServerLoom hub.",
                )
            is Rendezvous.Existing -> {
                val advertisement = rendezvous.tag
                require(advertisement is WebSocketAdvertisement) {
                    "KtorMeshClientLoom only joins WebSocketAdvertisement, got ${advertisement::class}"
                }
                val announced = rendezvous.selfId ?: selfPeerId
                httpClient.dialHubLink(
                    advertisement.url,
                    HubDialContext(weft(), announced),
                    memories.of(announced),
                    dispatcher,
                    random,
                    policy,
                )
            }
        }
}
