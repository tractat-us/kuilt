package us.tractat.kuilt.webrtc

import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.webrtc.internal.BrowserRtcFacadeFactory
import us.tractat.kuilt.webrtc.internal.DEFAULT_HANDSHAKE_TIMEOUT_MS
import us.tractat.kuilt.webrtc.internal.HandshakeRunner
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import us.tractat.kuilt.webrtc.internal.WebRTCPeerLink
import us.tractat.kuilt.webrtc.internal.webRtcCapability

/**
 * Establishes a [Seam] over a WebRTC `RTCDataChannel`. Signaling
 * (SDP / ICE exchange) is delegated to [signaling]; first available
 * impl is [WebSocketSignalingChannel].
 *
 * Room-scoped: one factory instance targets one signaling [room]. To
 * host or join multiple rooms, construct one factory per room. The
 * [Tag] passed to [join] is read for its `displayName`
 * (used to label the remote peer); its `peerKey` is informational —
 * the room is already pinned by this factory.
 *
 * Wasm-only at launch.
 *
 * ## Where this stands against the universal factory convention (#1430)
 *
 * This is a [Loom] with a **public** constructor, so the convention's shared knobs do apply to it.
 * The epic's survey table lists this fabric as having no identity, policy, timeout *or* dispatcher
 * wiring, and its option (a) states outright that "WebRTC has no timeout wiring"; three of those
 * four entries are wrong, so what is actually here is recorded below.
 *
 * - **`selfId` — genuinely exempt.** Identity is chosen per weave: the rendezvous's
 *   [Rendezvous.selfId] when it names one (#3954), otherwise minted from the rendezvous's own
 *   `sessionName` (`"<displayName>-<8 random letters>"`). Either way it is what labels this peer at
 *   the far end once the id frame crosses the data channel. A loom-level
 *   `selfId` would either be overwritten per weave — the silently-ignored argument the convention
 *   exists to prevent — or would displace the display-name labelling this fabric's [Loom.join]
 *   contract promises. Same conclusion as `InMemoryLoom` and `NearbyLoom`, for the same reason.
 *   Test determinism already has its seam here: the `random` parameter.
 * - **`policy` — real wiring, unreachable.** `buildLink` takes a [DeliveryPolicy] and feeds it to
 *   the user-payload [Spool], but its single call site passes nothing, so every seam this factory
 *   weaves is pinned to [DeliveryPolicy.Reliable] whatever the consumer asked for — the same
 *   defect `:kuilt-nearby` found and fixed. The `handshaking` barrier that blocked the knob on
 *   `:kuilt-tcp` is not in the way here: this fabric builds its seam directly.
 * - **`weaveTimeout` — not offered; the narrower `handshakeTimeout` is (#2695).** `HandshakeRunner`
 *   wraps the data-channel wait in a `withTimeout`, and the wait for the far peer is inside it, so a
 *   weave nobody joins fails at the deadline rather than hanging. But the relay dial
 *   (`signaling.open(room)`), the host's offer creation and send and signaling cleanup all sit outside
 *   that clock, and the peer-id exchange has a clock of its own, as long again. Naming it `weaveTimeout` would promise the bound
 *   [us.tractat.kuilt.core.LoomDefaults.WEAVE_TIMEOUT] describes, which this fabric does not keep,
 *   so the constructor exposes the clock under its real name instead.
 * - **`dispatcher` — omitted, following the convention as amended.** The 2026-07-13 second review
 *   dropped `dispatcher` from the universal set: new fabrics inherit caller context at weave time
 *   and dispatcher params stay fabric-specific, which is why `:kuilt-nearby` omits it too.
 *   [WebRTCPeerLink] does take one for its internal scope and this factory constructs it without
 *   one, pinning it to [kotlinx.coroutines.Dispatchers.Default] — worth knowing, but not a knob
 *   this convention asks for.
 *
 * The policy reachability gap remains a separate follow-up.
 *
 * @param handshakeTimeout positive, finite deadline for the data-channel connection wait. The far end then has as
 *   long again to say who it is, or the seam closes as [us.tractat.kuilt.core.CloseReason.Unreachable].
 *   Defaults to 30 seconds. Increase it when a peer may be slow to boot, for example
 *   `WebRTCPeerLinkFactory(signaling, room, handshakeTimeout = 90.seconds)`.
 *   Rounded up to whole milliseconds, so the deadline never fires before the configured time.
 *   [openWithServerRoleResult] uses it as its default too; an explicit per-call timeout there
 *   takes precedence.
 */
public class WebRTCPeerLinkFactory
    internal constructor(
        private val signaling: SignalingChannel,
        private val room: String,
        private val iceConfig: IceConfig = IceConfig.DefaultStun,
        private val facadeFactory: RtcPeerConnectionFacadeFactory,
        private val random: Random = Random.Default,
        handshakeTimeout: Duration = DEFAULT_HANDSHAKE_TIMEOUT_MS.milliseconds,
    ) : Loom {
        init {
            require(handshakeTimeout.isPositive() && handshakeTimeout.isFinite()) {
                "handshakeTimeout must be positive and finite, was $handshakeTimeout"
            }
        }

        private val handshakeTimeoutMs: Long =
            handshakeTimeout.inWholeMilliseconds.let { whole ->
                if (handshakeTimeout > whole.milliseconds) whole + 1 else whole
            }

        /**
         * The fabric's **static** self-report: what a WebRTC data channel can do on this runtime.
         * Deliberately not the live signal — that is a woven seam's
         * [Seam.capability], driven from the peer connection's ICE state (#1544).
         */
        override fun capability(): TransportCapability =
            webRtcCapability(FabricAvailability.Available)

        public constructor(
            signaling: SignalingChannel,
            room: String,
            iceConfig: IceConfig = IceConfig.DefaultStun,
            random: Random = Random.Default,
            handshakeTimeout: Duration = DEFAULT_HANDSHAKE_TIMEOUT_MS.milliseconds,
        ) : this(signaling, room, iceConfig, BrowserRtcFacadeFactory(), random, handshakeTimeout)

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            when (rendezvous) {
                is Rendezvous.New ->
                    connect(
                        isHost = true,
                        selfId = rendezvous.selfId ?: mintedId(rendezvous.pattern.sessionName, isHost = true),
                        session = signaling.open(room),
                        handshakeTimeoutMs = handshakeTimeoutMs,
                    )
                is Rendezvous.Existing ->
                    connect(
                        isHost = false,
                        selfId = rendezvous.selfId ?: mintedId(rendezvous.tag.sessionName, isHost = false),
                        session = signaling.open(room),
                        handshakeTimeoutMs = handshakeTimeoutMs,
                    )
            }

        /**
         * Create the facade for this [isHost] role, run the WebRTC offer/answer/ICE
         * handshake over the already-opened [session], then build the peer link presenting
         * [selfId], which the id frame then carries to the far end. The session source differs by caller — [weave] opens a fresh
         * `signaling.open(room)` per branch, while [openWithServerRoleResult] reuses the
         * single role-assigning session — so it is acquired by the caller, not here.
         *
         * A connect that fails or is cancelled leaves neither the session nor a peer connection open.
         */
        private suspend fun connect(
            isHost: Boolean,
            selfId: PeerId,
            session: SignalingSession,
            handshakeTimeoutMs: Long,
        ): Seam {
            val facade = try {
                facadeFactory.create(iceConfig, hostInitiated = isHost)
            } catch (failure: Throwable) {
                withContext(NonCancellable) { session.close() }
                throw failure
            }
            try {
                if (isHost) {
                    HandshakeRunner.runHost(facade, session, handshakeTimeoutMs)
                } else {
                    HandshakeRunner.runJoiner(facade, session, handshakeTimeoutMs)
                }
            } catch (failure: Throwable) {
                withContext(NonCancellable) { facade.close() }
                throw failure
            }
            return buildLink(selfId, facade, handshakeTimeoutMs.milliseconds)
        }

        /**
         * Exchange [selfId] with the remote peer over the data channel so both sides
         * know each other's stable [PeerId]. The first frame sent and received on the
         * data channel is the peer-id frame; all subsequent frames are user payload.
         *
         * The exchange is non-blocking: a background demux coroutine reads the first
         * incoming frame as the remote's selfId and routes subsequent frames to the
         * user-payload channel. [WebRTCPeerLink] receives the [senderIdDeferred] and
         * awaits it lazily when incoming frames are collected — so host-only tests
         * that never collect [Seam.incoming] do not hang waiting for the remote's ID.
         *
         * Both sides call this symmetrically — order of the selfId frames doesn't
         * matter because the data channel is buffered; the frames cross in flight.
         */
        private suspend fun buildLink(
            selfId: PeerId,
            facade: RtcPeerConnectionFacade,
            idTimeout: Duration,
            policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        ): WebRTCPeerLink {
            facade.sendBytes(selfId.value.encodeToByteArray())

            val senderIdDeferred = CompletableDeferred<PeerId>()
            val userSpool = Spool<ByteArray>(policy)
            // Construct the link first so its scope exists, then launch the demux on
            // that scope — no orphan CoroutineScope; the demux dies when the link closes.
            val link = WebRTCPeerLink(selfId, senderIdDeferred, facade, userSpool.incoming, idTimeout)
            link.scope.launch {
                var idReceived = false
                facade.incomingBytes.collect { bytes ->
                    if (!idReceived) {
                        idReceived = true
                        senderIdDeferred.complete(PeerId(bytes.decodeToString()))
                    } else {
                        userSpool.deliver(bytes)
                    }
                }
                userSpool.close()
            }
            // Return immediately — senderIdDeferred resolves in the background when the
            // remote's ID frame arrives, and the link is Weaving until it does, or until idTimeout closes it.
            return link
        }

        /**
         * Open a peer link using server-assigned role assignment.
         *
         * Connects to the signaling relay, reads the leading [SignalingMessage.Role]
         * frame sent by the server (which observes attach order and assigns host vs.
         * joiner), then dispatches to [runHost] or [runJoiner] accordingly.
         *
         * Requires [signaling] to be a [WebSocketSignalingChannel] — the only
         * implementation that supports server-side role assignment. The role frame is
         * consumed via [Channel.receive] directly so the rest of [incoming] remains
         * collectible by [HandshakeRunner].
         *
         * Use this instead of [open]/[join] for symmetric peers (e.g. a peer-to-peer
         * session) where neither tab knows in advance which role it should take.
         *
         * Prefer [openWithServerRoleResult] when the caller needs both the assigned
         * role and the link — it avoids a second signaling session.
         */
        public suspend fun openWithServerRole(config: Pattern): Seam = openWithServerRoleResult(config).second

        /**
         * Like [openWithServerRole] but surfaces the relay-assigned role alongside
         * the established [Seam], using a **single** signaling session.
         *
         * The signaling relay caps each room at 2 peers. A caller that opens one
         * session to detect the role and a second for the handshake would fill the
         * room before the partner connects. This method avoids that by reading the
         * role frame and completing the WebRTC handshake on the same session.
         *
         * Returns `Pair<isHost, Seam>` where `isHost == true` means this peer took
         * the host role and `false` means it took the joiner role. The caller is
         * responsible for branching behaviour accordingly.
         *
         * Requires [signaling] to be a [WebSocketSignalingChannel].
         *
         * @param handshakeTimeoutMs overrides the constructor's handshake deadline for this call.
         *   Bounds only the data-channel connection wait; opening signaling, receiving the role,
         *   the host's initial offer creation/send and cleanup are outside it. The far end then has as
         *   long again to say who it is.
         */
        public suspend fun openWithServerRoleResult(
            config: Pattern,
            handshakeTimeoutMs: Long = this.handshakeTimeoutMs,
        ): Pair<Boolean, Seam> {
            val wsChannel =
                signaling as? WebSocketSignalingChannel
                    ?: error("openWithServerRoleResult requires a WebSocketSignalingChannel; got $signaling")
            val (isHost, session) = wsChannel.openWithRole(room)
            val link = connect(isHost, mintedId(config.sessionName, isHost), session, handshakeTimeoutMs)
            return isHost to link
        }

        /**
         * The id a weave presents when its rendezvous chooses none: the session's display name, or the
         * role when that is blank, then 8 random letters.
         */
        private fun mintedId(displayName: String, isHost: Boolean): PeerId =
            PeerId(randomToken(displayName.ifBlank { if (isHost) "host" else "peer" }))

        private fun randomToken(prefix: String): String =
            buildString {
                append(prefix)
                append('-')
                repeat(8) { append(('a' + random.nextInt(26))) }
            }
    }
