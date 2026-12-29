package us.tractat.kuilt.game

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.RaftNode

/**
 * A running game session: the consensus [node] plus any named application channels riding the
 * same fabric.
 *
 * Returned by [gameNode], [gameHost], and [gameJoin]. Drive the game through [node] (typically
 * wrapped in a [TurnSequencer]); ride extra application traffic — chat, cursors, voice
 * signalling — over [appChannel].
 *
 * **App channels share the consensus fabric.** Each [appChannel] is a [NamedMux] view nested
 * under a reserved internal channel, so application frames travel over the very same [Seam] as
 * Raft without a second connection and without violating the ADR-034 single-collection contract
 * (the session owns the sole collector). The app wire-layout is identical across all three
 * bootstrap paths. The application owns the entire [appChannel] name namespace — there are no
 * reserved names, because internal channels never live in it.
 *
 * Calling [appChannel] subscribes that name before returning. The view buffers arriving frames
 * until the application collects its incoming flow, including replies to an immediate send.
 * Frames arriving before the peer creates that named channel are not replayed (`replay = 0`).
 */
public open class GameSession internal constructor(
    public val node: RaftNode,
    private val seam: Seam,
    private val appMux: NamedMux,
    /**
     * Lobby presence channel for this peer, non-null when this session was bootstrapped via
     * [gameJoin] or [gameHost]. Null for [gameNode] (roster-given path — no presence channel).
     *
     * Held to support [leave]: the departing peer publishes a vacate signal on the presence
     * channel so the host can evict immediately without waiting the reconnect window.
     *
     * Named `lobbyPresence` (not `presence`) so the name `presence` is free for the room-liveness
     * surface on the [RoomGameSession] subtype — the two are distinct concepts: this is the
     * appoint-the-host **lobby** vacate channel, `RoomGameSession.presence` is the backing room's
     * live membership/liveness stream.
     */
    internal val lobbyPresence: GamePresence? = null,
    /**
     * The host's [VoterLivenessMonitor], non-null only on a [gameHost] session with liveness
     * monitoring on. [close] cancels it first. Tests also read it.
     */
    internal val livenessMonitor: VoterLivenessMonitor? = null,
    /**
     * The host's admission loops, empty except on a [gameHost] session. [close] cancels them before it
     * stops the node, for the reason [VoterLivenessMonitor.cancel] gives.
     */
    private val admissionLoops: List<Job> = emptyList(),
) {
    /**
     * Returns the application [Seam] for the channel named [name], idempotent per name.
     *
     * The returned seam is single-collection like any other: collect its [Seam.incoming] once,
     * fan out with `shareIn` if needed.
     *
     * @throws IllegalArgumentException if [name]'s UTF-8 encoding is empty or exceeds 255 bytes.
     * @sample us.tractat.kuilt.game.sampleGameChat
     */
    public fun appChannel(name: String): Seam = appMux.channel(name)

    /**
     * Host-verified principals of currently-linked peers, keyed by the [PeerId] each one's link
     * announced — the hosted-path analogue of the relay path's `Member.principal`. A principal
     * vouches for the link, not for the id: on a mesh a second attested link can take an id over
     * (#2387; see [PrincipalRoster.attestedPrincipals]).
     *
     * Populated when this session rides a [PrincipalRoster] seam (a `gameHosted` hub whose
     * connection source attaches principals — e.g. a `KtorConnectionSource` with a
     * `principalExtractor`); a constant empty map on seams with no attestation concept (a
     * `gameJoin` spoke, `gameNode`, in-memory fabrics without attached principals).
     */
    public val attestedPrincipals: StateFlow<Map<PeerId, Principal>>
        get() = (seam as? PrincipalRoster)?.attestedPrincipals ?: EMPTY_ROSTER

    /**
     * The host-verified [Principal] of [peer], or `null` if that peer is not currently linked
     * with an attestation. A convenience snapshot of [attestedPrincipals].
     */
    public fun principalFor(peer: PeerId): Principal? = attestedPrincipals.value[peer]

    /**
     * Signals a voluntary departure from the game session.
     *
     * Publishes a vacate marker on the presence channel so the host immediately evicts this
     * voter via [RaftNode.changeMembership] without waiting the reconnect window. This frees
     * the seat for a replacement peer to join promptly.
     *
     * **Distinct from [close].** [leave] is a graceful cluster departure: it signals the
     * host and then returns; the caller is responsible for calling [close] afterward to tear
     * down the local session. [close] is always a hard local teardown with no cluster
     * signalling, and it can throw away a signal that is still queued on this device. To wait for
     * it, call `flush` on the seam in between.
     *
     * **Spectators and roster-given sessions.** Calling [leave] on a spectator or on a session
     * created by [gameNode] (no presence channel) is a no-op — those sessions are not voter
     * seats and cannot be "vacated" in the lobby-presence sense.
     *
     * **Reconnect-after-PeerLost** (resuming the old seat) is out of scope — a peer that
     * returns after eviction joins as a new voter via a fresh [gameJoin] into the freed seat.
     */
    public fun leave() {
        lobbyPresence?.declareVacate()
    }

    /**
     * Local teardown: stops the host's admission and liveness loops if this session runs them, then the
     * consensus [node]'s loops, then closes the underlying fabric. Idempotent — a second call is a no-op.
     *
     * Order matters: the node is stopped before the fabric is torn so its loops do not observe a
     * closed seam mid-shutdown. This is a **hard local teardown**, not a graceful cluster
     * departure — to leave a cluster cleanly, hand off leadership
     * ([RaftNode.transferLeadership]) and/or remove this peer from membership
     * ([RaftNode.changeMembership]) first. For a voluntary voter departure use [leave] before
     * calling [close].
     *
     * **It always finishes.** A caller that is cancelled, or whose timeout fires, still closes the node
     * and the fabric, so a timeout around this call does not bound a slow [Seam.close]. If the node's
     * close throws, the fabric is closed anyway and the caller gets the exception.
     */
    public open suspend fun close(reason: CloseReason = CloseReason.Normal) {
        livenessMonitor?.cancel()
        admissionLoops.forEach { it.cancel() }
        withContext(NonCancellable) {
            try {
                node.close()
            } finally {
                seam.close(reason)
            }
        }
    }

    private companion object {
        // Constant roster for a seam with no attestation concept — one shared instance, never mutated.
        private val EMPTY_ROSTER: StateFlow<Map<PeerId, Principal>> =
            MutableStateFlow<Map<PeerId, Principal>>(emptyMap())
    }
}
