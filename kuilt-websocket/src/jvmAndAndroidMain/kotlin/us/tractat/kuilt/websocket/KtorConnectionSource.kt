package us.tractat.kuilt.websocket

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.channels.Channel
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.ConnectionSource
import us.tractat.kuilt.core.withPrincipal
import us.tractat.kuilt.websocket.KtorServerLoom.Companion.DEFAULT_PING_PERIOD
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/**
 * Server-side [ConnectionSource] backed by Ktor WebSockets — the Connection-aggregation (hub)
 * counterpart of [KtorServerLoom] (which is the 2-peer/relay topology). Mounts a WebSocket route
 * at its `path`; each accepted session is wrapped in the internal [WebSocketConnection] and emitted as
 * a raw [Connection] (a hub spoke), so a composer (`hostedOverlay`) can bond many into one hub.
 *
 * A WS session is *either* a relay seam ([KtorServerLoom]) *or* a hub spoke (this) — decided by
 * which accept object the server installs on the route.
 *
 * **Pairing:** feed this source to a [us.tractat.kuilt.core.MuxServerLoom] hub, and have spokes
 * join it with [KtorMeshClientLoom] — both sides speak the in-band `MeshHello` preamble. A
 * [KtorClientLoom] is the wrong client here: it returns a 2-peer [WebSocketSeam] with no in-band
 * handshake, so admit against this hub never completes. ([KtorClientLoom] pairs with the relay
 * topology — [KtorServerLoom]/[KtorRoomHost] — instead.)
 *
 * Two constructors decide what a link carries. One attests each link from its upgrade request
 * alone, through a `principalExtractor`. The other, session-aware, may also read the link's first
 * frame and close the link instead of emitting it, which is what a hub proving personas needs
 * ([KtorDeviceProof.principal] with a `graphFrameTimeout`).
 */
public class KtorConnectionSource private constructor(
    application: Application,
    path: String,
    pingPeriod: Duration,
    private val decide: Decide,
) : ConnectionSource {
    /**
     * The one decision every constructor reduces to; private, so the public constructors stay
     * distinct. [firstFrameBound] is the session's frame limit while it decides, or `null` for a
     * decision that reads no frame and so leaves the limit alone.
     */
    private class Decide(
        val firstFrameBound: Long?,
        val decide: suspend (call: ApplicationCall, firstFrame: HubFirstFrame) -> HubLinkAcceptance,
    )

    /**
     * A source that attests each link with what [principalExtractor] reads off its upgrade request,
     * and never reads a frame or closes a link.
     *
     * @param pingPeriod WebSocket ping period for every accepted spoke. A ping unanswered past the pong
     *   timeout (which tracks this value) tears the session down, so a **half-open** hub spoke — silently
     *   dead TCP, no FIN/RST — is reaped in ~2×[pingPeriod] rather than the multi-minute TCP-RTO window.
     *   Defaults to [us.tractat.kuilt.websocket.KtorServerLoom.DEFAULT_PING_PERIOD]. Same pre-installed-plugin
     *   trap as [KtorServerLoom]: if the host [Application] already installed `WebSockets` without a ping
     *   period, this value silently does not apply — a warning is logged. The spoke client must also enable
     *   pings for its own half-open detection.
     * @param principalExtractor Derives a host-verified [Principal] from the accepting
     *   [ApplicationCall] (e.g. `call.principal<MyAuth>()?.let { Principal(it.id) }`). Runs in the
     *   WebSocket accept handler — the only point on the hosted path with access to the call object,
     *   after Ktor auth plugins have run — and the result rides the emitted [Connection] (via
     *   [withPrincipal]), landing on the hub's per-peer roster at mesh admission. No out-of-band
     *   `peer → principal` map. Defaults to no attestation.
     *
     *   It may suspend, to check a signature or ask a store, say. The connection is emitted only once
     *   it answers, so a slow extractor holds back that one upgrade and nobody else's.
     *
     *   **Extraction alone enforces nothing.** An extractor without a matching
     *   [us.tractat.kuilt.core.fabric.LinkAdmission] on the consuming mesh/overlay collects
     *   attestations but admits every connection anyway — pair it with an admission policy
     *   (`hostedOverlay(admission = ...)` / `gameHosted(admission = ...)`) to actually gate entry.
     *
     *   **The principal vouches for the connection, not for the peer id it announces** (#3790). That
     *   id is the client's say-so. A [us.tractat.kuilt.core.MuxServerLoom] refuses a live peer's id to
     *   a connection authenticated as someone else, so derive a principal that stays the same when a
     *   client reconnects: an account or a device, not a session or a token. A changed one is refused
     *   until the old connection is noticed dead (see [pingPeriod]). On a `hostedOverlay` a second
     *   connection can take the id over, and a `LinkAdmission` that binds an id to its principal
     *   refuses that. See [us.tractat.kuilt.core.RoomHubSeam].
     */
    public constructor(
        application: Application,
        path: String,
        pingPeriod: Duration = DEFAULT_PING_PERIOD,
        principalExtractor: suspend (ApplicationCall) -> Principal? = { null },
    ) : this(
        application,
        path,
        pingPeriod,
        Decide(firstFrameBound = null) { call, _ -> principalExtractor(call)?.let(HubLinkAcceptance::Attest) ?: HubLinkAcceptance.Unattested },
    )

    /**
     * A source whose [accept] decides each link once it may read the link's first frame, and may
     * close the link instead of emitting it: [KtorDeviceProof.principal]'s session-aware form, which
     * reads the persona graph a device dialling as a persona sends first.
     *
     * [accept] runs in the WebSocket accept handler, as `principalExtractor` does, and the link is
     * emitted only once it answers: carrying [HubLinkAcceptance.Attest]'s principal, carrying none
     * for [HubLinkAcceptance.Unattested], or not at all for [HubLinkAcceptance.Close], which closes
     * it with that code. The [HubFirstFrame] it gets reads the link's first frame once; a frame it
     * read never reaches the mesh, and every frame it did not read does. An [accept] that does not
     * read leaves the link's first frame to the mesh, as `principalExtractor` does.
     *
     * **The first frame is at most [PersonaGraphFrame.MAX_FRAME_BYTES].** From the start of the
     * session's handler until [accept] answers, the session's own `maxFrameSize` is that bound, or
     * the host's limit when that is lower, so Ktor refuses a longer frame from its header (closing
     * the link with 1009) before buffering any of it. The host's limit is back before the link is
     * emitted, so the mesh's frames are bounded by the host's `maxFrameSize` alone. A frame whose
     * header Ktor read before the handler began, which a dialler can force by sending it behind its
     * upgrade request, escapes the lowered limit, so a host still sets its own.
     *
     * Bound [accept]'s wait for a frame itself: a link that sends nothing holds only its own upgrade.
     * What [accept] decides is enforced as it is for `principalExtractor`: only by a
     * [us.tractat.kuilt.core.fabric.LinkAdmission] on the consuming mesh.
     *
     * [pingPeriod] has no default here, so a call naming every argument cannot reach the other
     * constructor by accident: pass [KtorServerLoom.DEFAULT_PING_PERIOD] for the usual one.
     */
    public constructor(
        application: Application,
        path: String,
        pingPeriod: Duration,
        accept: suspend (ApplicationCall, HubFirstFrame) -> HubLinkAcceptance,
    ) : this(application, path, pingPeriod, Decide(firstFrameBound = PersonaGraphFrame.MAX_FRAME_BYTES.toLong(), accept))

    private val connections = Channel<Connection>(capacity = Channel.UNLIMITED)

    init {
        installWebSocketsWithPing(application, pingPeriod)
        application.routing {
            webSocket(path) {
                // First, before anything suspends: Ktor checks a frame's length against this limit
                // when it reads the frame's header, so it bounds only a header read after this line.
                val hostLimit = maxFrameSize
                decide.firstFrameBound?.let { maxFrameSize = minOf(hostLimit, it) }
                val read = AtomicBoolean(false)
                val firstFrame = HubFirstFrame {
                    check(read.compareAndSet(false, true)) { "a hub link's first frame is read once; the rest are the mesh's" }
                    (incoming.receiveCatching().getOrNull() as? Frame.Binary)?.readBytes()
                }
                val decided = try {
                    decide.decide(call, firstFrame)
                } finally {
                    maxFrameSize = hostLimit
                }
                when (decided) {
                    is HubLinkAcceptance.Close -> {
                        close(CloseReason(decided.code.code, decided.code.reason))
                        return@webSocket
                    }
                    is HubLinkAcceptance.Attest -> connections.send(WebSocketConnection(this).withPrincipal(decided.principal))
                    HubLinkAcceptance.Unattested -> connections.send(WebSocketConnection(this))
                }
                // Hold the handler open for the connection's lifetime so Ktor does not close the
                // session out from under the consuming Mesh.  The consuming Mesh owns `incoming` —
                // do NOT read session.incoming here (single-collection contract); [accept] read at
                // most one frame of it, before the link was emitted.
                closeReason.await()
            }
        }
    }

    override suspend fun accept(): Connection = connections.receive()
}
