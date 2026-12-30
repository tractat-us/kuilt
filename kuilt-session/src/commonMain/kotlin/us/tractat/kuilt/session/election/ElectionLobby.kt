package us.tractat.kuilt.session.election

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.admit.HostAdmission

/**
 * The elected host is the peer with the lowest [PeerId] value among those currently connected.
 *
 * Pure and deterministic: every peer computes the SAME function of the SAME membership set, so
 * they agree with no negotiation. [peers] must be non-empty ([us.tractat.kuilt.core.Seam.peers]
 * always includes this peer, so this holds for any live seam).
 *
 * **Same set, or no agreement.** The guarantee is only as good as the input. Applied to a
 * *discovery* roster rather than `Seam.peers` — peers seen but not yet connected — the sets
 * differ per peer and the results diverge, so the answer is **advisory** and must be recomputed
 * continuously rather than acted on once. See `docs/discovery-bootstrap.md` for why kuilt ships
 * no pre-`Seam` election primitive, and the documented pattern for fabrics that need one.
 */
public fun electHost(peers: Set<PeerId>): PeerId =
    requireNotNull(peers.minByOrNull { it.value }) { "electHost requires a non-empty peer set" }

/**
 * The elected host when peers carry an election priority: the peer with the highest priority, and
 * among peers tied at the top, the lowest [PeerId] value, which is [electHost]'s rule for a set
 * where every priority is equal. A peer missing from [priorities] counts as 0.
 *
 * Pure and deterministic like [electHost]: the answer depends on what [peers] and [priorities] hold,
 * never on the order they were built in, so every peer holding the same two inputs elects the same
 * host. An entry for a peer not in [peers] is ignored.
 *
 * An app biased the old rule by choosing a low peer id. A peer id derived from a key cannot be
 * chosen, so the priority is the lever instead. [us.tractat.kuilt.session.SeamRoomFactory.electLobby]
 * takes it and tells every peer its own.
 *
 * @sample us.tractat.kuilt.session.election.electHostWithPrioritySample
 */
public fun electHost(peers: Set<PeerId>, priorities: Map<PeerId, Int>): PeerId =
    requireNotNull(
        peers.minWithOrNull(compareByDescending<PeerId> { priorities[it] ?: 0 }.thenBy { it.value }),
    ) { "electHost requires a non-empty peer set" }

/** Thrown by [ElectionLobby.start] when this peer is not the currently-elected host. */
public class NotElectedHostException(message: String) : Exception(message)

/**
 * Thrown by [ElectionLobby.start] on a mid-2PC **peer-set collapse** — the co-elector(s) needed to
 * complete the freeze/ack round are gone. This covers both ways a fabric signals it: a **transport
 * tear** (the underlying seam latches [us.tractat.kuilt.core.SeamState.Torn], e.g. a 2-peer mesh whose
 * only link dropped) and a **membership drain** (`Seam.peers` collapses to `{self}` while `state`
 * stays `Woven` — the last member simply left the roster). **Retryable, not fatal:** the caller may
 * [ElectionLobby.leave] this lobby and re-run `electLobby(...)` to rejoin and re-elect. It exists so
 * the collapse surfaces a terminal signal the caller can act on, rather than suspending [start] forever.
 *
 * [ElectionLobby.awaitRoom] reports the same collapse as [ElectionOutcome.Torn] instead of throwing —
 * a member has a second, non-collapse way to stop being a member (it gets promoted), and a sealed
 * return makes the caller confront which one happened. See [ElectionOutcome].
 *
 * [reason] is the seam's own [us.tractat.kuilt.core.CloseReason] when it tore, or
 * [us.tractat.kuilt.core.CloseReason.Unreachable] for a membership drain with no tear.
 */
public class LobbyTornException(public val reason: us.tractat.kuilt.core.CloseReason) :
    Exception("lobby election collapsed mid-2PC: $reason")

/**
 * How a member's wait for the session ended — the result of [ElectionLobby.awaitRoom].
 *
 * There are three ways it can end, and two of them are **not** the session starting. Returning them
 * as a sealed value rather than as one adopted [Room] plus one exception is deliberate: the failure
 * mode this prevents is a caller not realising [BecameHost] exists at all, and documentation does not
 * prevent that (#1483).
 */
public sealed interface ElectionOutcome {
    /** The elected host froze the lobby and committed. [room] is this peer's joined session. */
    public data class Adopted(val room: Room) : ElectionOutcome

    /**
     * The election collapsed mid-2PC: the co-elector(s) needed to finish it are gone, either through
     * a transport tear or through a membership drain that left this peer alone. Retryable — call
     * [ElectionLobby.leave] on this lobby, then re-run `electLobby(...)` to rejoin and re-elect. [reason]
     * is the seam's own
     * [us.tractat.kuilt.core.CloseReason] when it tore, else
     * [us.tractat.kuilt.core.CloseReason.Unreachable].
     */
    public data class Torn(val reason: us.tractat.kuilt.core.CloseReason) : ElectionOutcome

    /**
     * **This peer is now the elected host, and the other members are still here.** The peer that was
     * hosting left the roster, [ElectionLobby.host] recomputed to [ElectionLobby.selfId], and a member
     * can never receive a `Freeze` from a host that is now itself — so the wait ended. Nothing
     * collapsed: the seam is live and the co-members are parked in their own `awaitRoom` on it.
     *
     * **The recovery is [ElectionLobby.start] on this SAME lobby.** The lobby's message collector is
     * still running, the seam is intact, and every co-member is already waiting for a `Freeze` on it —
     * so they ack the freeze round immediately and the session forms with no re-discovery.
     *
     * Two obvious alternatives are wrong, and both lose the co-members:
     * - **Re-running `electLobby(...)` starts a second lobby beside this one.** On most looms that is a
     *   *fresh* seam, and the co-members are still waiting on the old one. Nobody ever freezes them, and
     *   the promoted peer ends up hosting an empty lobby. A loom holding one session may answer with this
     *   same seam instead, which then has two lobbies reading it.
     * - **Calling [ElectionLobby.leave] first closes the shared seam,** collapsing every co-member that
     *   was waiting on it into a [Torn] of their own.
     *
     * Not emitted for the **weave-in transient** — this peer being momentarily the lowest id it has
     * seen, before a lower peer propagates. That is not a promotion, and acting on it would start a
     * session the real host is about to freeze anyway.
     */
    public data object BecameHost : ElectionOutcome
}

/**
 * A pre-session lobby over a symmetric mesh. **Not a [Room]** — during the lobby there is no admit
 * handshake and no admitted roster: just the live connected peers and a reactive elected host. A [Room]
 * is created exactly once, at [start]/[awaitRoom], by adopting the woven seam with a now-fixed role. See
 * `docs/host-election-design.md`.
 *
 * A lobby does run a heartbeat. Every lobby answers pings from the moment it exists, so a host may take
 * as long as its user likes to call [start]. [start] and [awaitRoom] also watch their counterparts, so a
 * peer that stays connected but stops answering ends the election. A lobby that answers is only open,
 * though, not necessarily taking part, so **a peer abandoning a lobby must call [leave]**.
 */
public interface ElectionLobby {
    /** This peer's own identifier. */
    public val selfId: PeerId

    /**
     * Live set of connected peers (includes [selfId]). Join / leave / two-group-merge are all just
     * set changes. Sourced from [us.tractat.kuilt.core.Seam.peers] — never a discovery roster such
     * as `NwLoom.visiblePeers`, which accumulates and never removes.
     */
    public val peers: StateFlow<Roster>

    /**
     * The election priority each peer has announced, this peer's own included. The lobby tells every
     * peer it sees its own priority, the one given to
     * [us.tractat.kuilt.session.SeamRoomFactory.electLobby], and records the first priority each peer
     * tells it while that peer stays. A peer that leaves is forgotten, so one that comes back under the
     * same id is heard afresh. A peer missing here counts as 0: either its announcement has not arrived
     * yet, or it runs a build from before the priority and never sends one.
     *
     * So a peer that has joined but not yet announced can still move [host] when its priority lands.
     * A peer from before the priority never gets an entry here.
     */
    public val priorities: StateFlow<Map<PeerId, Int>>

    /**
     * The elected host, `electHost(peers, priorities)`, reactive: the highest priority, and the lowest
     * peer id among peers tied at it. Every peer computes the same value once it holds the same peers
     * and priorities.
     *
     * An announcement can only raise a peer above the 0 it counted as, so one arriving never makes
     * this peer the host. Only a peer leaving does that.
     *
     * Once the lobby has ended, because it was left or because [start] or [awaitRoom] returned a [Room],
     * this keeps its last value and follows [peers] no longer. Ask the [Room] what happens after that.
     */
    public val host: StateFlow<PeerId>

    /**
     * The underlying seam's own lifecycle — `Weaving` / `Woven` / `Torn` — exposed so a consumer can
     * distinguish the two ways liveness can collapse mid-election (#1466): a **transport tear**
     * ([SeamState.Torn]) versus a **membership drain** ([peers] shrinking while [state] stays
     * [SeamState.Woven]). Sourced from [us.tractat.kuilt.core.Seam.state] — same value the lobby's own
     * collapse detection races against.
     */
    public val state: StateFlow<SeamState>

    /**
     * **HOST-ONLY.** Close the lobby and begin the session: run the freeze/ack round, then adopt the
     * seam as [us.tractat.kuilt.session.SessionRole.Host]. Retries internally while membership churns
     * and while a live member has not acknowledged; returns the admitted [Room] once every member has.
     *
     * **There is no overall bound.** A member whose lobby is open with nothing waiting in it answers
     * this peer's pings and never acknowledges, so this keeps retrying until that member calls [leave],
     * goes silent, or this call is cancelled. An app that wants a limit sets its own.
     *
     * This device's key is read first, and the room is open before the members are told to join it. So if
     * the key cannot be read or the room cannot open, this throws and the lobby can be started again or
     * left. Cancelling this once the members are being told closes the seam with the room, since nobody
     * else holds it, and so does [leave].
     *
     * **The room can come back with nobody in it.** A member that could not be told in time, behind a link
     * that stalled, gives up on its own ([ElectionOutcome.Torn]). Read [Room.roster] for who was admitted.
     *
     * [admission] decides who the adopted room lets in, as it does for
     * [us.tractat.kuilt.session.RoomFactory.host]. It is asked here, on the call only the elected host
     * makes, so a member waiting in [awaitRoom] never supplies a policy it would not use.
     *
     * @throws NotElectedHostException if this peer is not currently [host].
     * @throws LobbyTornException if the underlying seam tears mid-election, or a member drains away or
     *   goes silent (co-electors permanently gone). Terminal and retryable.
     */
    public suspend fun start(memberName: String? = null, admission: HostAdmission): Room

    /**
     * Await the session as a member: suspend until the elected host freezes the lobby, acknowledge it,
     * and adopt the seam as [us.tractat.kuilt.session.SessionRole.Joiner]. (The host obtains its [Room]
     * from [start] instead.)
     *
     * Ends one of three ways — see [ElectionOutcome]. [ElectionOutcome.Adopted] is the session
     * starting; [ElectionOutcome.Torn] is a mid-2PC collapse; [ElectionOutcome.BecameHost] means the
     * hosting peer left and **this** peer is now the elected host, whose recovery is [start] on this
     * same lobby. All three are terminal and reached within a bound: [awaitRoom] never suspends
     * forever on a mid-2PC peer-set collapse.
     *
     * It **does** suspend indefinitely while the lobby is simply empty or still weaving in, or while
     * the elected host is alive and has not called [start] — waiting is what a lobby is for, and is not
     * a collapse. An app that wants a limit sets its own: cancel this call, then [leave].
     *
     * The joiner sends this device's id, which the lobby reads once from its
     * [us.tractat.kuilt.session.SeamRoomFactory]'s device-id provider when this is called (a lobby
     * acting as a persona sends the persona's own id and reads no provider), and the host
     * records it as the member's [us.tractat.kuilt.session.MemberIdentity.deviceId], exactly as
     * [us.tractat.kuilt.session.SeamRoomFactory.join] sends it (#3868). Who the room speaks as, its
     * [us.tractat.kuilt.session.ActAs], was fixed when the lobby was made, and this call does not read
     * the factory's provider again. The key for that choice is read here, at the same moment as the id:
     * the device store's key for [us.tractat.kuilt.session.ActAs.Device], the persona's key on this
     * device for [us.tractat.kuilt.session.ActAs.Persona]. So the room adopted later proves the key that
     * went with that id. A wipe while this waits — `DeviceKeyStore.forget` and a new id — does not reach
     * the room: it joins as the old device, which is why a wipe ends every room and lobby on the store
     * first.
     *
     * @throws IllegalArgumentException if that id is empty or could not be signed into a key proof (an
     *   unpaired surrogate, or UTF-8 longer than 65 535 bytes), before the election runs.
     */
    public suspend fun awaitRoom(memberName: String? = null): ElectionOutcome

    /**
     * Leave the lobby, closing the underlying seam — unless [start] or [awaitRoom] has returned a [Room],
     * which owns it from then on. While [start] is still running this ends it. Idempotent.
     *
     * **Abandoning a lobby requires this**, including after [ElectionOutcome.Torn], after a [start] that
     * threw, after cancelling [awaitRoom], or when [awaitRoom] was never called. Until then this peer
     * stays on the mesh and can keep answering its peers' pings, so a host's [start] can wait forever
     * for an acknowledgement that is never coming.
     */
    public suspend fun leave()
}
