package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.Weft
import us.tractat.kuilt.core.fabric.peerMesh
import kotlin.random.Random

/**
 * A hub-spoke mesh client whose every dial says who it is: the peer id each link announces, and,
 * for a dial as a persona, the persona's statements, come from [weft] fresh on every [weave].
 *
 * [KtorMeshClientLoom] fixes its peer id when it is built. This loom takes it from the dial, so one
 * loom dials a hub as several of the device's personas, one link per persona, each under its own
 * key's [KeyedPeerId], and switching persona builds no new loom. A [DeviceProofDialer] makes the
 * dials:
 *
 * ```kotlin
 * val loom = KtorHubLinkLoom(httpClient, dispatcher, weft = { dialer.hubDialContext(url, actAs(), label) })
 * ```
 *
 * Each [weave] opens one WebSocket to the [WebSocketAdvertisement] URL, decorated by the dial's
 * [HubDialContext.dialContext], with `?peer=` set to its [HubDialContext.peerId]. A dial as a persona then
 * sends the persona's statements as the link's first frame, before the `MeshHello`, always; a dial
 * as the device sends its hello first, as [KtorMeshClientLoom] does. The two looms speak the same
 * wire to the same hub: a `MuxServerLoom`, or a hosted overlay over a `KtorConnectionSource`.
 *
 * **A hub's refusal is typed.** A hub proving personas closes a link it will not emit with one of
 * its [HubCloseCode]s, before its own `MeshHello`, and [weave] throws that as a
 * [HubLinkRefusedException] instead of a handshake that ran out of frames. A link the hub drops for
 * any other reason fails as the handshake does. That includes a hub that cannot read a persona's
 * graph frame (one on the request-only accept, or a build before personas): it reads the graph as a
 * malformed `MeshHello` and drops the link, which never reaches its roster, but it sends nothing a
 * dialer could tell from a link admitted and then dropped. A dial to it as a persona is never
 * attested, as the persona or as its bare key, and [weave] may return a seam that is torn at once.
 *
 * **Cancelling a dial** is as for [KtorMeshClientLoom]: the upgrade is [ownedWebSocketSession]'s, and
 * a dial cancelled after the upgrade closes its link before the cancellation reaches the caller.
 *
 * **HttpClient lifecycle:** the [httpClient] is not closed by this loom.
 *
 * @param httpClient the client every dial goes through, with Ktor's `WebSockets` installed.
 * @param dispatcher scheduler for each link's mesh read loop, passed to [peerMesh]; scheduling only.
 * @param weft supplies each dial: who the link is, and what its upgrade carries. Called once per
 *   [weave], so a reconnect proves its key afresh and may dial as someone else.
 * @param random source of each link's mesh nonce; a test passes a seeded one.
 * @param policy delivery policy for each spoke seam's inbound spool.
 * @see KtorMeshClientLoom the same spoke under one fixed peer id.
 * @sample us.tractat.kuilt.websocket.samplePersonaHubDial
 */
public class KtorHubLinkLoom(
    private val httpClient: HttpClient,
    private val dispatcher: CoroutineDispatcher,
    private val weft: Weft<HubDialContext>,
    private val random: Random = Random.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
) : Loom {
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = setOf(TransportRole.ServerRelay, TransportRole.Data),
            availability = FabricAvailability.Available,
        )

    /**
     * Dials one hub link: [Rendezvous.Existing] with a [WebSocketAdvertisement] only.
     *
     * @throws HubLinkRefusedException when the hub closed the link with one of its [HubCloseCode]s.
     * @throws UnsupportedOperationException for [Rendezvous.New].
     * @throws IllegalArgumentException if the tag is not a [WebSocketAdvertisement].
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New ->
                throw UnsupportedOperationException(
                    "KtorHubLinkLoom does not open sessions. Use join(WebSocketAdvertisement) to dial a hub.",
                )
            is Rendezvous.Existing -> {
                val advertisement = rendezvous.tag
                require(advertisement is WebSocketAdvertisement) {
                    "KtorHubLinkLoom only joins WebSocketAdvertisement, got ${advertisement::class}"
                }
                httpClient.dialHubLink(advertisement.url, weft(), dispatcher, random, policy)
            }
        }
}

/**
 * One hub link for [dial] to [url]: the upgrade, the dial's first frame if it has one, and the mesh
 * preamble. A hub's [HubCloseCode] on the way becomes a [HubLinkRefusedException]. The link is closed
 * before any failure, cancellation included, leaves here.
 */
internal suspend fun HttpClient.dialHubLink(
    url: String,
    dial: HubDialContext,
    dispatcher: CoroutineDispatcher,
    random: Random,
    policy: DeliveryPolicy,
): Seam {
    val session = ownedWebSocketSession(dial.dialContext.dialUrl(url, dial.peerId)) {
        dial.dialContext.headers.forEach { (key, value) -> header(key, value) }
    }
    val connection = WebSocketConnection(session)
    val firstFrame = dial.firstFrame
    try {
        if (firstFrame != null) connection.send(firstFrame)
        return peerMesh(selfId = dial.peerId, connections = listOf(connection), dispatcher = dispatcher, random = random, policy = policy)
    } catch (failure: Throwable) {
        // Shielded so the link closes when `failure` is this caller's own cancellation. The mesh closes
        // the link on its own failures already, and a second close is a no-op.
        withContext(NonCancellable) {
            try {
                connection.close()
            } catch (_: Throwable) {
                // Best-effort: a link refusing to close must not replace the failure being reported.
            }
        }
        currentCoroutineContext().ensureActive()
        throw dialFailure(failure, session.closeReason.settledCode(), sentGraph = firstFrame != null)
    }
}

/**
 * The code a link's [closeReason][io.ktor.websocket.DefaultWebSocketSession.closeReason] settled on,
 * or `null` when it settled on none within [CLOSE_BOUND]. A hub's close frame settles the reason
 * before the dial's own close could, since Ktor answers it first. The wait is bounded: a link that
 * failed some other way may never read a close.
 */
internal suspend fun Deferred<CloseReason?>.settledCode(): Short? =
    withTimeoutOrNull(CLOSE_BOUND) { await() }?.code

/**
 * What a hub dial that failed with [failure] throws: the hub's refusal when the link closed with
 * [code] naming one ([hubRefusalOf]), and [failure] otherwise.
 */
internal fun dialFailure(failure: Throwable, code: Short?, sentGraph: Boolean): Throwable =
    hubRefusalOf(code, sentGraph)?.let(::HubLinkRefusedException) ?: failure

/**
 * The refusal a link's close code [code] names, or `null` when it names none: one of the hub's own
 * [HubCloseCode]s, or 1009 on a dial that sent a graph frame, which only the graph frame comes near.
 */
internal fun hubRefusalOf(code: Short?, sentGraph: Boolean): HubCloseCode? =
    when (code) {
        null -> null
        CloseReason.Codes.TOO_BIG.code -> HubCloseCode.GraphTooLarge.takeIf { sentGraph }
        else -> HubCloseCode.fromCode(code)
    }
