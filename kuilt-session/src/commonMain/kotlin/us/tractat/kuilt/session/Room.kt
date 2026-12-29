package us.tractat.kuilt.session

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import kotlin.time.Duration

/**
 * A membership-aware session room built over a [us.tractat.kuilt.core.Seam].
 *
 * The key abstraction above [us.tractat.kuilt.core.Seam]: peers become [Member]s only
 * after completing the admit/identify handshake. Raw connected-but-unidentified peers
 * are invisible to consumers of [Room] — they do not appear in [roster] and their
 * frames are dropped from [incoming].
 *
 * All flows are coroutine-scope-bound (the [us.tractat.kuilt.core.Loom] backing this
 * room's [us.tractat.kuilt.core.Seam] drives the lifecycle). Call [leave] to clean up.
 */
public interface Room {
    /** This peer's own identifier (mirrors [us.tractat.kuilt.core.Seam.selfId]). */
    public val selfId: PeerId

    /**
     * The role this peer plays in the room.
     *
     * Fixed for the room's lifetime. Set to [SessionRole.Host] or [SessionRole.Joiner] by the
     * [RoomFactory] method that created the room ([RoomFactory.host] / [RoomFactory.join]), or by the
     * role the room was adopted with. When the role must be *resolved from the connected roster* rather
     * than chosen up front, use the host-election lobby
     * ([us.tractat.kuilt.session.election.ElectionLobby]) — it elects the host before any room exists,
     * then adopts with a now-fixed role.
     */
    public val role: StateFlow<SessionRole>

    /**
     * The live set of admitted members. Does NOT include this peer itself.
     *
     * A peer is absent until the admit/identify handshake completes.
     * A peer is removed on clean [leave] or transport disconnect.
     * A room that has itself called [leave], or lost its host, has no members: see [leave] and
     * [MembershipEvent.HostLost].
     *
     * **This is the authoritative, replay-safe source of current membership.** Being a
     * [StateFlow], a new collector immediately receives the current set. Reach for [roster]
     * (not [events]) to answer "who is in the room?" — it cannot miss a join or leave.
     *
     * The same holds for **liveness**: [Member.liveness] is the level, so prefer it over replaying
     * [MembershipEvent.Partitioned] / [MembershipEvent.Recovered] / [MembershipEvent.Resumed], and
     * read a seat-hold countdown from [Liveness.Partitioned.windowExpiresAt] rather than from a
     * [MembershipEvent.WindowOpened] a late collector may have missed (or a later one may supersede).
     *
     * Every [Member] here is *somebody else* — this set excludes this peer. For this peer's own
     * reachability, the self-attributed counterpart is [localFabric].
     *
     * **On a member, every entry is the host's word, and checked as such.** The host's own entry
     * carries the key that signed the exchange whose `Welcome` admitted this member, and is taken
     * only after that `Welcome` (#4429); its name and other fields are not signed. Every other entry
     * was added from a `Welcome` the host signed for this room, over that member's peer id, key, persona and
     * identity (protocol 18, #4123); one that is unsigned, signed by another key or for another room,
     * or rewritten on the way, is dropped and the roster stays as it was. So nobody on the link can add
     * an entry the host never made, for as long as this room lives: it pins the host key and room id
     * its first `Welcome` proved, and answers no other host's challenge when it reconnects (#4427; see
     * [roomId] for a host that restarted). The first `Welcome` is taken on trust: nothing here says
     * whose key a host *should* have. An entry taken before this member is admitted
     * is checked again when it is: one its host did not sign is withdrawn then, with a
     * `Left(LeaveReason.Error)` on [events]. What the signature does not say is *when*
     * either: an entry the host made for a member that has since left can be shown again (#4425). A
     * [Member.liveness] change, a departure, and the host's other word about its members are not
     * signed (#4426).
     */
    public val roster: StateFlow<Set<Member>>

    /**
     * Stream of [MembershipEvent]s describing roster and liveness changes.
     *
     * Hot, backed by a shared flow with a **bounded replay cache**: a late collector still
     * receives the most recent membership events (so a [MembershipEvent.Joined] emitted in the
     * brief window before a `host { onRoom }` consumer subscribes is not lost — see #692), but
     * only the recent tail, not the full history. Treat events as **idempotent notifications**; the
     * authoritative levels are [roster] (membership and [Member.liveness]) and [localFabric] (this
     * peer's own reachability).
     */
    public val events: Flow<MembershipEvent>

    /**
     * Stream of [RoomFrame]s received from admitted members.
     *
     * Frames from unadmitted peers are silently dropped.
     * Hot; backed by a shared flow. Late collectors miss historical frames — including an admitted
     * member's first frames on a host room handed to a `host { onRoom }` consumer, which is started
     * and admitting before that consumer runs. A consumer that must not lose them reads
     * [incomingFrom] instead.
     */
    public val incoming: Flow<RoomFrame>

    /**
     * The frames of one admitted [member], **held from the instant it is admitted** — a collector
     * that starts after admission, even after the member's first frames arrived, still receives
     * them, in arrival order.
     *
     * This is the per-member reader [incoming] cannot be: a room admits and routes before a
     * `host { onRoom }` consumer runs, and a consumer that collects each member in its own coroutine
     * subscribes after that member's first frame by construction.
     *
     * **Never silently lossy.** The flow delivers every frame it held, in order, and then either
     * completes or fails with [FramesLost] saying what was lost:
     *
     * - **Per admission.** It completes, after delivering what it held, when the member's admission
     *   ends — eviction, a clean leave, or this room going terminal. A re-admit of a still-admitted
     *   member keeps its inbox; a member admitted again after leaving gets a fresh one, so call
     *   [incomingFrom] again. A peer with **no current admission** — never admitted, already evicted,
     *   or a room whose inboxes [leave] closed — reads as an empty, completed stream, because from here
     *   that is indistinguishable from an admission that has just ended.
     * - **Bounded.** An implementation holds a bounded number of unread frames per member — the depth
     *   its factory was built with (`SeamRoomFactory(memberInboxCapacity = …)`, 64 by default). Until
     *   [incomingFrom] is first called for the admission, an overflow releases what is held, so a
     *   consumer that reads only [incoming] pays for at most one inbox per member; once claimed, an
     *   overflow ends the stream after the held frames are delivered, because routing never waits for a
     *   slow collector. Either way the flow fails with [FramesLost], saying how many frames went and
     *   which of the two it was. **A consumer that never reads per-member frames builds its rooms with
     *   `memberInboxCapacity = 0`**, which holds nothing and makes this method throw
     *   [IllegalStateException] — a configuration error, deliberately not the completion that "no current
     *   admission" reads as, which a consumer acts on and would act on again at every call.
     * - **A failure is terminal for the admission.** Every later collection or claim fails the same way;
     *   nothing restarts the stream. Treat the member as lost — let its session drop and re-join, which
     *   is a new admission — rather than reading on.
     * - **Single-collection, lossless across re-collection.** Collecting while another collection of the
     *   same member is active throws [IllegalStateException] — including straight after `cancel()`, until
     *   the cancelled collection has finished, so `cancelAndJoin` the previous collection first. A
     *   collection that is cancelled leaves every frame its collector had not yet received for the next
     *   one, which resumes exactly where it stopped. A frame the consumer's own pipeline did receive is the
     *   consumer's, at-most-once as for any Flow — and that includes an operator that takes frames ahead of
     *   the consumer (`buffer`, `flowOn`, `conflate`, `produceIn`, `shareIn` / `stateIn`), which loses what
     *   it holds when cancelled. The guarantee reaches only as far as the first such operator.
     * - **A frame racing its member's eviction** is part of the admission only if it was routed before the
     *   eviction; routed after, it may still surface on [incoming] but is not held, because the admission
     *   it would belong to has ended and its flow completed.
     *
     * A frame is delivered both here and on [incoming]; a consumer reads one or the other.
     */
    public fun incomingFrom(member: PeerId): Flow<RoomFrame>

    /**
     * Host-verified principals of currently-linked peers, keyed by the [PeerId] each one's link
     * announced — the roster analogue of the per-member [Member.principal]. A principal vouches for
     * the link, not for the id. On a mux hub an entry names one principal for as long as that
     * principal's link lives (#3790); on a mesh a second link can take the id over, so an entry can
     * change principal while the peer stays (#2387; see
     * [us.tractat.kuilt.core.PrincipalRoster.attestedPrincipals]).
     *
     * [Member.principal] stays the *primary* per-member surface (it co-locates the self-asserted
     * `deviceId` and the verified principal on one object, where a mismatch check is a single field
     * comparison while walking [roster]). This accessor is the uniform cross-facade view — the same
     * map [us.tractat.kuilt.core.PrincipalRoster] exposes and that `GameSession.attestedPrincipals`
     * mirrors — for consumers that want the roster directly.
     *
     * Populated when this room rides a [us.tractat.kuilt.core.PrincipalRoster] seam (a mux-hub
     * `RoomHubSeam` whose connections carry attested principals); a constant empty map on seams with
     * no attestation concept (a 2-peer relay seam — where [Member.principal] is the surface — or an
     * in-memory fabric without attached principals). Roster-first, mirroring `GameSession`.
     */
    public val attestedPrincipals: StateFlow<Map<PeerId, Principal>>

    /**
     * Whether **this peer's own end of the fabric carrying this room** can carry frames now.
     *
     * Session-scoped, never device-scoped: a peer in two rooms over two fabrics has two
     * independent values and neither speaks for the other. A room over a bonded `CompositeSeam`
     * reports [FabricAvailability.Unavailable] only when every woven ply is down.
     *
     * [FabricAvailability.Unknown] means the fabric has no live path observer. Treat it as
     * "kuilt cannot tell", never as either answer — and expect it: it is the value every fabric
     * but a path-observing one reports, so it is the common case rather than an error.
     *
     * **This is the authoritative, replay-safe level.** Being a [StateFlow], a late collector
     * immediately reads the current value and so cannot miss a drop, where
     * [MembershipEvent.LocalFabricLost] / [MembershipEvent.LocalFabricRestored] on [events] are
     * only notifications that it moved.
     *
     * The level is never *staler* than an edge — so it never claims the fabric is up while an
     * emitted [MembershipEvent.LocalFabricLost] says otherwise. It can, however, be **ahead** of the
     * edge you are handling: events are buffered, so under a rapid flap
     * (`Available → Unavailable → Available`) a handler may read `Available` while processing the
     * `LocalFabricLost`, with the matching `LocalFabricRestored` still queued behind it. Treat the
     * edges as idempotent notifications and this level as authoritative; do not assert that the level
     * matches the edge in hand (#1712).
     *
     * Deliberately has **no** interface default. An implementation that silently inherited
     * `Unknown` would be claiming it cannot tell, when a `Room` implementation — a fake above all —
     * is exactly the thing that can.
     */
    public val localFabric: StateFlow<FabricAvailability>

    /**
     * Broadcast [bytes] to all other admitted members.
     *
     * **Best-effort for valid application payloads.** A member the transport cannot
     * currently reach — including, on a star, the relaying host itself — is silently skipped, and
     * so is a payload whose encoded frame will not fit the fabric. Use the roster and the membership events to reason
     * about who is present; do not read a returned `Unit` as delivery. Deliberately weaker than
     * [sendTo], which is addressed and does report.
     *
     * ## Reserved leading bytes
     *
     * The room protocol discriminates its own frames by the payload's **first byte**, so five
     * values are spoken for — `0x61`, `0x63`, `0x65`, `0x6b`, `0x72`, ASCII `a c e k r`
     * ([RoomFramePrefix]). A non-terminal room refuses raw payloads classified as protocol traffic
     * with [ReservedRoomPrefix], naming the family, before any direct or relayed send.
     * Terminal rooms retain their silent no-op behaviour.
     *
     * The reservation is **not** uniform, because each family's real classifier differs:
     *
     * | Byte | Family | What is refused |
     * |---|---|---|
     * | `0x61` | admit handshake | **every** payload leading with it |
     * | `0x65` | host election | **every** payload leading with it |
     * | `0x72` | host relay | **every** payload leading with it |
     * | `0x63` | channel framing | only payloads of **3 bytes or more** |
     * | `0x6b` | liveness ping/pong | only the literal `"kuilt.heartbeat.ping"` / `"…pong"` prefixes |
     *
     * Empty payloads, 1- or 2-byte payloads beginning with `c`, and ordinary `k` payloads such as
     * `"keepalive"` remain valid. The check uses [RoomFramePrefix.classifies], matching inbound
     * routing. Use a [channel] view to carry arbitrary bytes inside channel framing.
     *
     * @throws ReservedRoomPrefix if a non-terminal room classifies [bytes] as protocol traffic.
     * @sample us.tractat.kuilt.session.arbitraryRoomPayloadSample
     */
    public suspend fun broadcast(bytes: ByteArray)

    /**
     * The largest [bytes] a single [broadcast] or [sendTo] may carry, or `null` when this room
     * cannot tell.
     *
     * `null` means **unknown, not unbounded** — the honest answer from a room over a fabric that
     * names no frame ceiling. A non-null value is a promise about the **instant it is read**: a
     * payload of that size or smaller will not be refused for being too big, *whatever route the
     * frame ends up taking*.
     *
     * ## A reading, not a lease
     *
     * The promise is route-independent, not time-independent, and the two are different guarantees.
     * A mesh fabric reports the **minimum** ceiling across its live links, so a peer attaching over
     * a tighter transport lowers this number under a caller that has already read it — the refusal
     * that follows is correct (the frame genuinely cannot reach the new peer), and it is the
     * *caller's* cached value that went stale. Re-read per send rather than once per batch; a
     * long chunking loop that reads the budget once and trusts it for every chunk is the shape
     * that gets caught out.
     *
     * It is a promise, **not** the refusal threshold. The refusal is measured on the encoded frame,
     * so a payload above this budget that still fits the wire — a direct send on a full mesh, where
     * no envelope is applied — is delivered rather than rejected. The budget under-promises by
     * design; that is the safe direction, and it is what makes the number route-independent.
     *
     * ## Why it is smaller than the fabric's own limit, always
     *
     * On a star, a spoke's frame reaches only the host, so once this member's roster diverges from
     * what the transport can address the payload is wrapped in a relay envelope and forwarded
     * ([broadcast]). That wrapper costs bytes, and this budget holds them back **unconditionally**
     * — not only while a relay is actually in use.
     *
     * The unconditional part is the whole point. Routing flips the instant the roster diverges, and
     * a member entering its reconnect window is enough to do it. A budget that moved with the route
     * would be a TOCTOU trap: a caller that read it, found its payload in budget, and then sent
     * would still overflow, because the route changed in between. So the number is stable and
     * conservative, and a payload that respects it survives both routes. This mirrors
     * `RoutedRaftTransport`, which subtracts its own header budget on the same reasoning.
     *
     * A [channel] view reports a further-reduced budget — its framing costs bytes too.
     *
     * ## What happens past it
     *
     * This number is a promise, not the refusal threshold. A payload above it whose encoded frame still
     * fits the fabric on the route it takes is delivered. When the frame will not fit, each send keeps
     * its own contract. [sendTo] is addressed, so it reports:
     * [us.tractat.kuilt.core.PayloadTooLarge], named for the overflow and carrying the budget.
     * [broadcast] is lossy-without-error, so it drops the frame with a debug log and returns
     * normally — a `Quilter`'s timer-driven broadcast that threw would kill the coroutine driving
     * anti-entropy.
     *
     * Defaults to `null` so a test double is not obliged to model a fabric ceiling it does not have.
     */
    public val maxPayloadBytes: Int? get() = null

    /**
     * Send [bytes] to one specific admitted member.
     *
     * **Reports an undeliverable first hop**, unlike [broadcast]: an addressed send names a peer,
     * so failing to reach it is information the caller asked for. Wrap in `runCatchingCancellable`
     * for best-effort semantics.
     *
     * The send-time refusal documented on [broadcast] applies here identically. Use [channel]
     * for arbitrary application bytes. Terminal rooms retain their silent no-op behaviour.
     *
     * @throws ReservedRoomPrefix if a non-terminal room classifies [bytes] as protocol traffic.
     *
     * @throws us.tractat.kuilt.core.PayloadTooLarge if the encoded frame will not fit the fabric —
     *   measured on the frame, so a direct send is charged no envelope and a relayed one is charged
     *   exactly what its own envelope cost. Raised before the frame reaches the fabric, so the caller
     *   gets a budget it can use rather than the fabric's own frame error.
     * @throws us.tractat.kuilt.core.PeerNotConnected if the hop this member must perform cannot be
     *   made. Where the frame is relayed via a host, the peer named is that **host** — the hop that
     *   failed — rather than [peer], to which this member has no direct route. Delivery beyond the
     *   first hop is not reported either way.
     */
    public suspend fun sendTo(peer: PeerId, bytes: ByteArray)

    /**
     * **Which room this is** — the identity every member of one session agrees on, or null while
     * this peer does not know it yet.
     *
     * One value per *room instance*, not per device: two rooms the same peer hosts in a row have
     * two different ids, and so do the rooms either side of an app restart. That is what makes it
     * usable as a per-session key — a per-game log scope, a table name, a lobby identifier — rather
     * than merely as a label for the host. It is not half of a `(room, device) → seat` record: the
     * seat is the host's, keyed by the member's [Member.key], which is also what names a device
     * across launches.
     *
     * Both roles read the same value, but they learn it at different moments:
     * - **Host** — non-null from construction. [RoomFactory.host] mints it (or uses the one the
     *   caller supplied) before the room exists, so it is readable immediately.
     * - **Joiner** — **null until admitted.** The host sends its id in the admit `Welcome`, so
     *   this stays null through the handshake and flips once, to the host's value, when the joiner
     *   is admitted. Collect it (or read it after the roster becomes non-empty) rather than
     *   sampling it right after [RoomFactory.join] returns.
     *
     * **A host signs this id into every admission challenge**, so a joiner's proof of its device key
     * is good only in the room that asked for it.
     *
     * **A joiner's room is pinned to one host for its life** (#4427): the device key and the room id
     * its first `Welcome` proved. A host that restarts under the same peer id with another key or
     * another room id is not that host, and nothing on the wire tells it from a forger. So the room
     * does not answer it, and neither one can end the join by itself: the reconnect runs out its
     * window ([us.tractat.kuilt.liveness.HeartbeatConfig.reconnectWindow], a minute by default), and
     * the room ends with [MembershipEvent.HostLost]. Join again with a fresh [Room] to be admitted by
     * the restarted host.
     *
     * An id the factory mints is new each time, so an ordinary host restart ends the join this way.
     * Only a host back with the **same** key and the **same** id keeps its joiners' rooms in session,
     * and even then without their seats. It has no memory of the peer — an empty roster and an empty
     * reconnect-window registry — so a device that comes back to it is a new member
     * ([MembershipEvent.Readmitted]).
     *
     * Deliberately has **no** interface default. A default would let an implementation — a test
     * double above all — silently answer "this room has no identity" for a room that plainly has
     * one, and a test written against that answer would pass while asserting nothing.
     */
    public val roomId: StateFlow<RoomId?>

    /**
     * **Which member hosts this room**, or null while this peer does not know it yet.
     *
     * For an app whose host is the authority for something: compare it with [RoomFrame.sender] to tell the host's
     * frames from another member's, and pass it to [sendTo] for what is meant for the host alone.
     *
     * - **Host** — this peer's own [selfId], from construction.
     * - **Joiner** — **null until admitted**, then the peer whose `Welcome` admitted it. It moves that once. The room is
     *   pinned to one host for its life ([roomId]), so a resume or a readmission leaves it as it was, and it still
     *   names that host after [MembershipEvent.HostLost]. A room joined afresh learns its own.
     *
     * Has no interface default, for the reason [roomId] gives.
     */
    public val hostId: StateFlow<PeerId?>

    /**
     * Returns a [Seam] view scoped to this channel [id].
     *
     * The returned [Seam] provides:
     * - **`peers`** — the admitted roster plus self, reactive to [MembershipEvent.Joined] /
     *   [MembershipEvent.Left]. Raw transport peers that have not completed the admit
     *   handshake are **never** included.
     * - **`incoming`** — frames from admitted members tagged with this channel [id], with
     *   channel framing stripped. Frames from unadmitted peers are silently dropped.
     * - **`broadcast` / `sendTo`** — send channel-framed payloads over the Room's
     *   underlying transport. No-ops when the room is terminal (HostLost / closed).
     * - **`state`** — forwards the underlying [us.tractat.kuilt.core.SeamState].
     * - **`close`** — no-op. The Room owns lifecycle; closing the channel view does not
     *   tear down the Room.
     *
     * ## Admit-gating guarantee for replicators
     *
     * A [us.tractat.kuilt.quilter.Quilter] running over this [Seam]
     * uses `peers` to maintain its membership book, so:
     *
     * - **FullState** (the convergence base) is sent via `sendTo` only to peers in
     *   `peers` — i.e. admitted members. An unadmitted transport peer never receives
     *   FullState and therefore cannot reconstruct the replicated state.
     * - **Ack and Resend** are also `sendTo` gated on admitted peers.
     * - **Delta** frames are broadcast via `seam.broadcast` and reach all connected
     *   transport peers, including unadmitted ones. Unadmitted peers have no FullState
     *   base to apply deltas to, so the frames are harmless noise. This is the documented
     *   behaviour: channel framing and admit-gated `peers` prevent the replicator from
     *   *targeting* unadmitted peers and from FullState-syncing them; they do **not**
     *   encrypt or withhold broadcast bytes at the wire level.
     *
     * ## Wire framing
     *
     * Channel frames are prefixed with [RoomChannel.CHANNEL_PREFIX] (`0x63`, 'c' for
     * "channel") followed by a 2-byte sub-id derived deterministically from [id] via
     * [RoomChannel.channelSubId]. This keeps frame headers small (3 bytes overhead)
     * and requires no registration handshake — both peers independently compute the
     * same sub-id for the same String. Sub-id collisions across distinct channel names
     * are theoretically possible (1/65536 per pair) but negligible for typical usage
     * (< 100 channels).
     *
     * Raw [broadcast] / [sendTo] refuse payloads of 3 bytes or more starting with
     * [RoomChannel.CHANNEL_PREFIX]. This channel view supplies that framing internally, so its
     * application payload may contain any bytes. See [broadcast] for the full reserved set.
     *
     * ## Idempotency
     *
     * Multiple calls with the same [id] return the same [Seam] instance.
     *
     * ## Late-subscriber semantics
     *
     * The shared upstream uses `replay = 0`. Frames emitted before [incoming] is
     * collected are dropped. Safe for [us.tractat.kuilt.quilter.Quilter]
     * (gaps heal via FullState + resend) but **not** for raw at-least-once consumers.
     */
    public fun channel(id: String): Seam

    /**
     * Leave the room cleanly. Idempotent.
     *
     * **A room that has left has no members, on either role.** Its [roster] reads empty, each of its
     * [channel] views lists only this peer and reads [us.tractat.kuilt.core.SeamState.Torn], and every
     * [incomingFrom] flow completes. The `Torn` is how a consumer holding only a channel view learns
     * the room has ended, including a view it first asks for after the leave. The roster empties
     * first, so a reader that sees its flow complete already reads the empty roster. That keeps one
     * inference sound: a member's flow completed while the member is still listed means a newer
     * admission, never the end of this room. No [MembershipEvent.Left] is emitted for those members,
     * because none of them left; this room stopped.
     *
     * A leave failure must **not** be reported as a cancellation — the obligation
     * [us.tractat.kuilt.core.Seam.close] states in full (#1826). A host calls this from a teardown path
     * that is itself usually already cancelled, under a best-effort guard, so a callee-minted
     * `CancellationException` here costs that host the rest of its cleanup rather than failing one leave.
     *
     * **Leaving does not wait for anything to drain.** A frame an earlier [sendTo] or [broadcast]
     * accepted can still be queued on this device, and the transport can close under it. To send a last
     * frame and then leave, call [flush] first.
     *
     * **To join the same room again over the same loom, wait for this call to return** (#3046). It says
     * goodbye to the host before it closes the channel, and a join made in between can be handed the
     * channel this room is about to close. **On a link that stays up**, such as one another room of the
     * same identity still rides, nothing else has to be waited for: the host reads the goodbye before the
     * new room's `Hello`, and seats a new member. A persona's link closes with its last room, so its next
     * join dials a new one, and nothing orders the old link's goodbye before the new link's `Hello`. Read
     * late, that goodbye removes the new member, so there wait until the host no longer lists it.
     *
     * **A leave that has started always finishes, and no call returns before it has** (#3043). The first
     * call ends the room. Any other waits for it, unless it is made from inside the room's own close, on the
     * same coroutine, where it returns at once. Cancelling the first call does not stop it: the room still
     * ends, and then that call throws the cancellation. Cancelling a second call while it waits makes it throw
     * at once, with the room still ending. A caller that was cancelled before it called, first or second, gets
     * the whole leave and a normal return. When the transport's close fails, the first call throws that failure
     * and a waiting second one returns normally.
     *
     * The goodbye is given one heartbeat interval, and never more than 5 seconds, so a peer that has stopped
     * reading does not hold a leave up for longer. That works by cancelling the send, so a transport whose
     * send ignores cancellation can still take longer. The transport's own close has no bound at all.
     *
     * **One member whose app has stopped can cost a leaver all of that time.** Some transports cannot tell what they still hold, and there the
     * leave waits until each linked member's kuilt has read what this one sent it, the host's or not.
     */
    public suspend fun leave(reason: LeaveReason = LeaveReason.Normal)

    /**
     * Wait, up to [timeout], until a [leave] cannot throw away what this room accepted before this call:
     * the frames it was waiting to forward or announce, then the fabric's own.
     *
     * Send a last frame, flush, then [leave]: without the flush the last frame can be lost to the leave,
     * and a `delay` only guesses at how long that takes.
     *
     * **Some rooms answer [us.tractat.kuilt.core.FlushOutcome.Unsupported] today**, having drained their
     * own queues, because the fabric under them cannot tell: a room on `RoomHubSeam` or `NwSeam` among
     * them. Deleting a working `delay` there just loses the frame sooner, so keep it or an
     * acknowledgement until your fabric answers. What confirms a drain, a list that only grows: a `LinkSeam`
     * or a mesh over WebSockets, TCP or WebRTC, and `InMemoryLoom`. A `LinkSeam` over WebRTC does so only if the far end's kuilt reports what it has read.
     *
     * @sample us.tractat.kuilt.session.flushThenLeaveSample
     *
     * [us.tractat.kuilt.core.FlushOutcome.Drained] **never means another member received anything.** It
     * says this room handed the frames to the fabric, and a fabric close that follows goes out behind
     * them, with the limits [us.tractat.kuilt.core.FlushOutcome.Drained] lists. For receipt, have the
     * other member answer.
     *
     * A barrier, as [us.tractat.kuilt.core.Seam.flush] describes: a frame sent after this call begins is
     * not waited for, and neither is an announcement the room raises after it begins.
     *
     * Three things it does **not** count as a failure, because the room already gives no promise about
     * them:
     * - a frame the room forwarded for another member and dropped on overload (relayed traffic is
     *   lossy, and `Quilter` anti-entropy heals it);
     * - an announcement or forward to one member whose send failed, or outlasted its own budget, and was
     *   dropped and logged as it always is;
     * - anything queued for a member who has since left the roster.
     *
     * The outcomes:
     * - [us.tractat.kuilt.core.FlushOutcome.TimedOut]: not confirmed in time. One member's stalled link
     *   is enough, and it holds up the whole answer. The room stays up, and frames stay queued.
     * - [us.tractat.kuilt.core.FlushOutcome.Unsupported]: the fabric under this room cannot tell. Its
     *   queues have drained by then, but nothing is proven about the fabric's.
     * - [us.tractat.kuilt.core.FlushOutcome.Failed]: the room had already left or lost its host, or the
     *   fabric tore.
     *
     * The interface default is `Unsupported`, so that a room that never looked does not claim a drain.
     *
     * Does not cover the farewell a later [leave] sends: that frame does not exist yet.
     *
     * @param timeout how long to wait in all. [kotlin.time.Duration.INFINITE] waits as long as it takes;
     *   zero or less does not wait.
     */
    public suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}

/**
 * Creates [Room]s this peer **hosts**, backed by a [us.tractat.kuilt.core.Loom].
 *
 * This is the whole of what a device that never joins needs — a server, a relay — and it has no way
 * to join, so it needs no device id. A device that joins uses a [RoomFactory], which adds
 * [RoomFactory.join]. [SeamHostRoomFactory] is the implementation for a host-only device, and
 * [SeamRoomFactory] the one for a device that joins (#3868).
 */
public interface HostRoomFactory {
    /**
     * Host a new room. The caller's peer becomes the [SessionRole.Host].
     *
     * [memberName] is this peer's own roster name — the label other members see for it.
     * It defaults to null, in which case the peer's own id ([Room.selfId]) is used. It is
     * deliberately *not* derived from [Pattern.sessionName]: the session name names the
     * session, not this member (#1177).
     *
     * [roomId] is this room's identity ([Room.roomId]). It defaults to null, in which case the
     * factory **mints a fresh one** — a new room every time, which is what makes [Room.roomId] a
     * per-session key rather than a per-device one (#1594).
     *
     * Supply it when the identity is **decided outside kuilt** and the room must adopt it rather
     * than invent its own: a lobby code or invite link the players already hold, a game id a
     * matchmaking service assigned, or an id a durable record was keyed on before the room could be
     * woven. Every member then reads that exact value off [Room.roomId].
     *
     * It does **not** make a host restart resumable — see [Room.roomId]: a restarted host holds no
     * seats, and reusing an id does not give it any.
     *
     * [admission] decides who comes in: the room asks its [HostAdmission.policy] about every newcomer
     * whose proven key holds no seat to restore, and reads [HostAdmission.revocations] so that a device
     * revoked since its seat was admitted does not get that seat back. A device whose seat is gone and
     * that presents a good pass is let back in without the policy; the pass is checked against the
     * room's own device key and those revocations (#3222). It is required, and last, so a host is never opened without one and
     * a forwarding factory that drops it does not compile. `HostAdmission(AdmissionPolicy.open(),
     * RevocationList.inMemory(), PersonaCache.inMemory(64))` admits everyone.
     */
    public suspend fun host(
        pattern: Pattern,
        memberName: String? = null,
        roomId: RoomId? = null,
        admission: HostAdmission,
    ): Room
}

/**
 * Creates [Room]s backed by a [us.tractat.kuilt.core.Loom], for a device that joins rooms and may
 * host them too.
 *
 * The [RoomFactory] wraps one [us.tractat.kuilt.core.Loom] instance and creates
 * rooms via [host] (new session) or [join] (existing session).
 */
public interface RoomFactory : HostRoomFactory {
    /**
     * Join an existing room. The caller's peer becomes a [SessionRole.Joiner].
     *
     * [memberName] is this peer's own roster name — the label other members see for it.
     * It defaults to null, in which case the peer's own id ([Room.selfId]) is used. It is
     * deliberately *not* derived from the discovered [Tag.sessionName]: the session name
     * names the session being joined, not this joiner (#1177).
     *
     * The device id the joiner sends is not a parameter: every join from one factory speaks for one
     * device, so the factory holds it. [SeamRoomFactory] takes it as a required provider it reads at
     * each join, and the host records it as the member's [MemberIdentity.deviceId] (#3868). A room
     * acting as a persona sends the persona's own id instead, and one acting as an ephemeral persona
     * sends none; neither reads the provider.
     */
    public suspend fun join(tag: Tag, memberName: String? = null): Room
}
