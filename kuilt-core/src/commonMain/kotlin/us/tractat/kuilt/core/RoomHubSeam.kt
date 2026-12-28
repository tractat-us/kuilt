package us.tractat.kuilt.core

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures

/**
 * Outbound delivery handle for one registered connection in a room — the server's way to send
 * a frame to exactly one admitted spoke. Identity-comparable so a reconnect's deregister can
 * tell a stale connection's handle apart from a fresh one for the same [PeerId].
 */
internal fun interface OutboundSender {
    /**
     * Send [payload] to this connection on the room's channel. Throws if the link did not take it, and never
     * returns as if it had: [RoomHubSeam.sendTo] has nothing else to tell its caller by (#4523).
     *
     * @throws PayloadTooLarge if [payload] is over [maxPayloadBytes], in that number's terms.
     */
    suspend fun send(payload: ByteArray)

    /**
     * The largest payload [send] can carry on this connection, or `null` when it cannot tell —
     * the per-connection input to [RoomHubSeam.maxPayloadBytes] (#2058).
     *
     * Net of whatever framing [send] applies on the way down, so the hub can fold these without
     * knowing how a sender is wired. `null` (the default) means unknown, never unbounded: a
     * hand-built sender in a test says nothing about a ceiling, and the hub must not invent one
     * from it.
     */
    val maxPayloadBytes: Int? get() = null

    /**
     * What this spoke's link reads beyond a room's frames. [SpokeWire.Legacy], the default, is a
     * spoke that has not said it reads a room's chosen id: a client older than protocol 16, or a
     * hand-built sender in a test.
     */
    val wire: SpokeWire get() = SpokeWire.Legacy
}

/**
 * Whether an id whose live link was attested as this principal is held against a link attested as
 * [claimant]: against every other principal and against none, and never against the same one. An
 * unattested holder (`null`) holds it against nobody.
 */
internal fun Principal?.holdsAgainst(claimant: Principal?): Boolean = this != null && this != claimant

/** What a hub can tell one spoke's link about a room, beyond the room's frames (protocol 16). */
internal sealed interface SpokeWire {
    /**
     * A spoke that has not said it reads a room's chosen id, as no client older than 16 can. It
     * would credit a room's frames to the id its link knows the hub by, so a hub hosting a room as a
     * chosen id does not admit it.
     */
    data object Legacy : SpokeWire

    /**
     * A spoke that reads a room's chosen id: [announce] sends it a [HubControl.RoomId] on its link,
     * encoded afresh for each send.
     */
    class ReadsRoomIds(val announce: suspend (HubControl.RoomId) -> Unit) : SpokeWire
}

/**
 * Server-side hub [Seam] for one named room — the structural per-room isolation primitive.
 *
 * A [RoomHubSeam] is the server's view of a single room. A frame broadcast here reaches
 * **only** the connections that have been admitted to this room; a non-member is never in
 * the fanout list, so a cross-room leak is structurally unrepresentable — isolation by
 * construction, not by guard.
 *
 * ## Deterministic delivery
 *
 * Frames are **pushed** into the room by [MuxServerLoom], which performs a *single* collection
 * of each connection's underlying seam and demultiplexes by channel name inline. A room never
 * collects a per-channel flow itself — so registration and forwarding do not depend on the
 * replay-0 subscription timing of a [NamedMux] channel view. Inbound frames land in a bounded
 * [Spool] (a buffered channel), so a frame delivered before the room's consumer subscribes is
 * retained rather than dropped. This is what makes the path deterministic under virtual time.
 *
 * ## Membership / registration
 *
 * A connection joins a room via two gates, both applied by [deliver] on the first frame:
 * 1. **Authorization** — [authorizer] is invoked with the peer's id and this room's
 *    [channelName]. A `false` return structurally excludes the connection: it is never added
 *    to [peers], the fanout, or the inbound stream.
 * 2. **First-frame admission** — only if the authorizer returns `true` is the connection
 *    registered. All subsequent frames from that connection on this channel are then
 *    forwarded to [incoming] and the connection appears in [peers].
 *
 * A connection is deregistered via [deregister] when its underlying link tears.
 *
 * ## Reconnect / resume
 *
 * Registration is keyed by [PeerId]. A returning peer (same id, fresh connection) replaces the
 * stale entry; the stale connection's later [deregister] is a no-op because its [OutboundSender]
 * is no longer the registered one — the resumed membership survives the old connection's teardown.
 *
 * ## An id held under one principal
 *
 * **An id held under one principal is never taken over under another while its link lives; the same
 * principal may always reconnect** (#2357, #3790). A peer id is self-asserted and public, so without
 * this anyone who can open a link could take a verified peer's roster entry and unicast route. A link
 * attested as a different principal, or as none, is refused while the holder's link is registered.
 * Both halves are refused together: the roster entry and the sender.
 *
 * - **"Its link lives" means registered here**: from the frame that registered the link until
 *   [deregister]. The hub cannot tell a dead link it has not noticed from a quiet one, so an id stays
 *   held until the transport reports the drop. That wait falls only on a *different* principal.
 * - **The same principal replaces its own link on its first frame**, noticed dead or not. So a
 *   principal must be stable across a peer's reconnects: one naming a session or a token, not an
 *   account or a device, locks a returning peer out until its old link is noticed dead.
 * - **A refusal is silent**, as an authorizer denial is. The link stays open, its frame is dropped,
 *   and its next frame is judged afresh, so the frame after the holder's link ends may register it.
 * - **An unattested link holds nothing against an attested one**, which replaces it. Two unattested
 *   links replace each other, so a hub that attests nothing is unaffected.
 *
 * The first principal to announce a free id holds it. The hub does not know whose id it "should" be.
 * So [attestedPrincipals] says who the link this id reaches now was authenticated as, and not that
 * the id belongs to that principal. A frame you read from [incoming] was delivered earlier, off a
 * spool: if its link has ended since, the roster may already name the id's next holder (#3808).
 *
 * This is a hub's rule. A `Mesh` keeps one link per id, chosen by a tiebreak both ends must agree on,
 * so it cannot refuse on what one end alone knows (#2387). Its defence is a `LinkAdmission`.
 *
 * ## Thread safety
 *
 * All mutable state ([registered] and the [attestedPrincipals] roster) is guarded by a reentrant
 * lock. Suspend calls (authorizer, sends, spool delivery) are always performed **outside** the lock.
 * The terminal lifecycle runs through a [SeamStateGate]: [close] latches `Torn` single-shot (no more
 * non-CAS `if (_state is Torn) return`), and the roster-resurrection hazard — an in-flight [deliver]
 * re-registering a peer after `close()` collapsed the roster — is closed by folding the [closed] check
 * into the **same** critical section that mutates [registered]/[_peers]/[principals], so a post-close
 * [deliver] can never republish membership. The check is that marker and not a read of `state`
 * because [Seam.peers] requires the roster collapse to be published **before** the `Torn` latch, so
 * mid-close there is an instant at which the roster is collapsed and `state` is not yet terminal.
 *
 * ## A room hosted as a chosen id (protocol 16)
 *
 * [selfId] can differ from [linkId], the id every spoke's link already knows the hub by: a
 * [MuxServerLoom] hosts a room as the id its [Rendezvous] chose. A spoke's link names [linkId] on
 * every frame, so before admitting a spoke that reads it ([SpokeWire.ReadsRoomIds]) the hub tells it
 * the room's id, and the spoke's channel view presents the hub under it. It tells every such spoke,
 * whatever the room's id: a room hosted as [linkId] says so too, which undoes what an earlier room
 * of the same name, hosted as a chosen id, told the same link.
 *
 * A spoke that cannot read the id ([SpokeWire.Legacy]) is refused by a room whose [selfId] is not
 * [linkId], structurally as an authorizer denial is: admitted, it would credit the room's frames to
 * [linkId]. A room whose [selfId] is [linkId] admits it exactly as before 16.
 *
 * What the refused spoke is told is [oldClients], chosen by whoever chose the room's id. On
 * [ChosenHostId.OldClients.Refuse] the room sends it the refusal's payload through the spoke's own
 * [OutboundSender], so on this room's channel and no other, once per link: a later frame from the
 * same link is refused with nothing said. Its link is never closed, since it carries the spoke's other
 * rooms. On [ChosenHostId.OldClients.TellNothing] the refusal is silent, and the spoke waits out its
 * own deadline.
 *
 * Both happen only once every other check has admitted the spoke, so a room's id is told only to a
 * client the room would have, and the checks run again as the spoke registers. A spoke whose own id
 * is [selfId] is refused before any of them: admitted, the room would list it as itself, and its
 * channel view would refuse the room's word as naming its own id.
 *
 * @param roomId the room's name, matching the [NamedMux] channel tag clients use, and the peer id
 *   it presents as: [channelName] and [selfId]. Built, and so checked, before the hub exists.
 * @param linkId the peer id the spokes' links know this hub by: the [MuxServerLoom]'s own. Equal to
 *   [selfId] for a hub built through the public constructor.
 * @param oldClients what a spoke that cannot read [selfId] is told when this room refuses it: only
 *   ever sent by a room whose [selfId] is not [linkId]. [ChosenHostId.OldClients.TellNothing] for a
 *   hub built through the public constructor, which refuses no such spoke.
 * @param authorizer required authorization policy — invoked on first frame from each
 *   connection. Use [RoomAuthorizer.AllowAll] for open-access rooms and in tests.
 * @param onClose internal-constructor only; not part of the public API. Told this hub on every [close],
 *   before the roster collapses. It is how the [MuxServerLoom] that owns the hub drops it from its
 *   room table, so a [MuxServerLoom.host] of [channelName] arriving after [close] starts gets a
 *   fresh room rather than this closed one (#3041). It must tolerate repeat calls. A hub built
 *   through the public constructor has no owner, so nothing is told.
 */
public class RoomHubSeam internal constructor(
    private val roomId: HubControl.RoomId,
    private val linkId: PeerId,
    internal val oldClients: ChosenHostId.OldClients,
    private val authorizer: RoomAuthorizer,
    private val onClose: (RoomHubSeam) -> Unit,
) : Seam, PrincipalRoster {

    /**
     * A hub no loom owns: closing it tells nobody. Its spokes' links know it by [selfId].
     *
     * @throws IllegalArgumentException if [channelName] does not encode to 1..255 UTF-8 bytes, so no
     *   [NamedMux] channel could reach it, or [selfId] is blank.
     */
    public constructor(
        channelName: String,
        selfId: PeerId,
        authorizer: RoomAuthorizer,
    ) : this(
        HubControl.RoomId(channelName, selfId),
        linkId = selfId,
        oldClients = ChosenHostId.OldClients.TellNothing,
        authorizer = authorizer,
        onClose = {},
    )

    /** The room name, matching the [NamedMux] channel tag clients use. */
    internal val channelName: String get() = roomId.room

    /** The peer id this room presents as. */
    override val selfId: PeerId get() = roomId.id

    private val lock = reentrantLock()

    /** Registered (authorized) connections: peerId → outbound sender for that connection. */
    private val registered = mutableMapOf<PeerId, OutboundSender>()

    /**
     * Host-verified principals of currently-registered peers ([PrincipalRoster]). Maintained under
     * [lock] in the SAME critical sections that mutate [registered]/[_peers], so its key set can
     * never desync from the live membership: an entry is added only alongside a registration and
     * removed only alongside a deregistration or [close].
     *
     * A peer that has **never** been admitted with an attestation is absent from the map — never a
     * `null`-valued entry.
     *
     * **Presence here is what makes an id defended (#2357, #3790).** An entry means the host verified
     * this peer on a link that is still live, and [deliver] refuses the id to a link attested as
     * anyone else, or as nobody — so this map and [registered] cannot come to describe different
     * connections for one peer. It follows that the two agree on more than their key sets: whatever
     * [attestedPrincipals] reports for a peer is a verification of the connection [sendTo] reaches.
     *
     * Its keys are therefore always a **subset** of [registered]'s, maintained under [lock] in the
     * same critical sections, and an entry outlives only the connection it describes.
     */
    private val principals = mutableMapOf<PeerId, Principal>()

    /**
     * The links whose spoke this room has sent its [oldClients] refusal, by sender identity, so each
     * is sent it once. Guarded by [lock]. A sender is one link's handle for this room's channel, so it
     * leaves at that link's [deregister], and the set empties at [close].
     */
    private val refusedOldClients = mutableSetOf<OutboundSender>()

    private val _attestedPrincipals = MutableStateFlow<Map<PeerId, Principal>>(emptyMap())
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>> = _attestedPrincipals.asStateFlow()

    // The hub is a peer in its own room roster: [Seam.peers] must include [selfId] (contract in
    // Seam.kt). Initial value is `{ selfId }`; admission adds spokes, deregister removes only the
    // departing spoke, so selfId stays present on any live (non-Torn) roster. #1506.
    private val _peers = MutableStateFlow<Set<PeerId>>(setOf(selfId))
    override val capability: StateFlow<TransportCapability> = MutableStateFlow(
        TransportCapability(
            roles = emptySet(),
            availability = FabricAvailability.Unknown("no live path observer on this fabric"),
            encrypted = Claim.No("a hub does not say for the links its spokes came in on"),
            confirmsFlush = Claim.No("a hub cannot tell what its spokes' links still hold"),
            watchesPath = Claim.No("a hub does not follow its spokes' paths"),
            reach = Reach.ROUTED,
            features = LinkFeatures.none("a hub does not open its links with the shared layer (#4572)"),
        ),
    ).asStateFlow()
    override val peers: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    // Set by [close], read by [deliver]'s registration block — both under [lock], never apart. NOT a
    // second lifecycle latch ([stateGate] is still the single-shot close gate): it exists because the
    // roster collapse must be published BEFORE `Torn` becomes observable ([Seam.peers]), which leaves
    // a window in which the hub is collapsed but not yet Torn. A registration landing there would
    // resurrect membership on a closed hub, so the guard is this marker rather than a read of
    // `state`. Check and write share one critical section — not the check-then-set [SeamStateGate]
    // bans, whose whole problem is that the two steps are apart.
    private var closed = false

    private val stateGate = SeamStateGate(SeamState.Woven)
    override val state: StateFlow<SeamState> = stateGate.state

    /**
     * The **tightest** budget across the registered connections (#2058).
     *
     * This hub is the one decorator in #2058 with **no delegate [Seam]** to forward: it fans out
     * through one [OutboundSender] per admitted connection, so the number it can publish is the
     * minimum of what those senders name — a [broadcast] goes to every one of them, and a frame that
     * overflows the narrowest is over budget for the room. Each sender's value is already net of the
     * room's own channel header, so nothing is subtracted here.
     *
     * A connection that names no ceiling is **skipped** rather than collapsing the answer to `null`,
     * the same call [us.tractat.kuilt.core.fabric.MeshSeam] makes across a mesh of one bounded and
     * one unknown link. A hub nobody has joined reports `null`, and so does a closed one: with no
     * registered connection there is nothing to be bounded by.
     *
     * So this **loosens and tightens over a room's life** — read it per send, never cache it. The
     * senders are snapshotted under [lock] and their budgets read **outside** it, exactly as
     * [broadcast] snapshots its targets before sending: a sender's number can come from the
     * connection's own seam, which is a lock this hub must not acquire one of its own inside.
     */
    override val maxPayloadBytes: Int?
        get() {
            val targets = lock.withLock { registered.values.toList() }
            return targets.mapNotNull { it.maxPayloadBytes }.minOrNull()
        }

    /**
     * Merged inbound stream: frames from all registered connections, pushed here by the loom.
     * A bounded buffered [Spool] — a frame pushed before the room's single consumer subscribes
     * is buffered, not dropped, which is what makes registration+delivery deterministic.
     */
    private val inboundSpool = Spool<Swatch>(DeliveryPolicy.Reliable)
    override val incoming: Flow<Swatch> = inboundSpool.incoming

    /**
     * Deliver one inbound [frame] from connection [connPeerId] into this room.
     *
     * On the first frame from a not-yet-registered connection, [authorizer] is consulted; a
     * rejection structurally excludes the connection (it is never registered, never appears in
     * [peers], and its frame is dropped). On admission (or for an already-registered connection)
     * the frame is forwarded to [incoming]. [sender] is the outbound handle stored for this
     * connection so the room can fan broadcasts back to it.
     *
     * [principal] is the host-verified identity for this connection (the mesh admitted the link
     * before the room ever sees a frame). It is recorded in [attestedPrincipals] at registration; a
     * `null` principal leaves a first-time peer unattested (absent from the roster).
     *
     * A reconnect (same [connPeerId], fresh [sender]) re-registers when it carries the same principal,
     * or when the id was held unattested. While an attested link holds the id, a link attested as
     * another principal or as none is refused structurally, exactly as an authorizer rejection is; see
     * [refusesLocked]. A deployment that attests nothing never meets that guard.
     *
     * Suspends only outside the lock (authorizer + spool delivery). Thread-safe.
     */
    internal suspend fun deliver(
        connPeerId: PeerId,
        frame: Swatch,
        sender: OutboundSender,
        principal: Principal?,
    ) {
        if (state.value is SeamState.Torn) return
        val alreadyRegistered = lock.withLock { registered[connPeerId] === sender }
        if (!alreadyRegistered) {
            // A spoke dialing as the room's own id would be listed as the room itself. Refused first,
            // so nothing about the room, its id included, is ever sent to it.
            if (connPeerId == selfId) return
            if (!authorizer.authorize(connPeerId, channelName)) return
            // Every refusal runs before the room's id is told, so it is told only to a client the room
            // would have. They run again under the registration lock below, since the hub can close
            // and a link can be attested while this one is suspended here.
            if (lock.withLock { refusesLocked(connPeerId, principal) }) return
            if (!introduce(sender)) return
            val admitted = lock.withLock {
                if (refusesLocked(connPeerId, principal)) return@withLock false
                registered[connPeerId] = sender
                _peers.update { it + connPeerId }
                // With the guard in [refusesLocked], a `null` principal here means this id has no
                // attestation to erase, and a non-null one either adds an entry or rewrites the same.
                //
                // The republication stays UNCONDITIONAL: `deliver`'s contract is that the roster has
                // decided about this peer by the time it returns, and a harness may be awaiting the
                // emission itself rather than a change in the value.
                if (principal != null) principals[connPeerId] = principal
                _attestedPrincipals.value = principals.toMap()
                true
            }
            if (!admitted) return
        }
        inboundSpool.deliver(frame)
    }

    /**
     * Whether this hub refuses to register [connPeerId]'s link, attested as [principal], as things
     * stand now. Caller holds [lock]; [deliver] asks before telling the spoke anything and again in
     * the registration critical section.
     */
    private fun refusesLocked(connPeerId: PeerId, principal: Principal?): Boolean {
        // Checked INSIDE the registration critical section too: a close() may have collapsed the
        // roster while [deliver] was suspended in the authorizer or the announcement. Registering
        // then would resurrect membership after the collapse (#1364). Folding the check into the
        // same lock that clears the roster makes it unrepresentable.
        //
        // The check is [closed], not `state`: the collapse is published BEFORE the `Torn` latch
        // ([Seam.peers]'s ordering obligation), so between the two this hub is closed while `state`
        // still reads non-terminal. Reading `state` here would admit exactly the registration this
        // guard exists to reject.
        if (closed) return true
        // THE DISPOSSESSION GUARD (#2357, #3790). An id the host verified on a link that is still
        // live goes to no link attested as anyone else, or as nobody.
        //
        // Everything an attacker needs is the peer id, and that is not a secret — it is the
        // self-asserted preamble field every peer broadcasts. Dial a second connection
        // alongside the victim's (hers is never torn), announce her id, send one frame, and
        // before this guard you took both halves of her identity: `principals` stopped naming
        // her and `registered` became your sender, so `sendTo(her, …)` delivered to you.
        // `authorizer` cannot stop it — [RoomAuthorizer.authorize] never receives a
        // [Principal], so the policy is not merely unimplemented but unexpressible.
        //
        // It has to be BOTH halves. Keeping the roster entry while still handing over
        // `registered` is worse than either: the room would report `alice → verified-alice`
        // while her bytes went elsewhere, so a consumer that gates a send on the roster —
        // the security-conscious pattern — flips from accidentally fail-CLOSED to fail-OPEN.
        //
        // Keyed on [principals] alone: `principals`' keys are a subset of `registered`'s by
        // construction (both are mutated only in [deliver], [deregister] and [close], and an
        // entry is only ever added in [deliver] alongside a registration), so an entry IS a live
        // attested link. A peer whose link dropped is out of both maps and rejoins freely,
        // attested or not.
        //
        // A [MuxServerLoom] refuses most such links before they reach a room, since it holds an id
        // across all its rooms. This one still decides alone for the link the loom let in while the
        // id was held unattested, and keeps the room's own maps true whoever drives it.
        //
        // Refusal is structural and silent — not registered, not in [_peers], frame dropped —
        // byte-identical in shape to an authorizer denial. Silent because kuilt-core is
        // logger-free by contract, and because the only caller of [deliver] is a
        // per-connection read loop that a throw would tear down. The cost is that a
        // deployment cannot see it is under attack (#2388).
        return principals[connPeerId].holdsAgainst(principal)
    }

    /**
     * Tell [sender]'s spoke what it must know of this room before it is admitted, so its link carries
     * that ahead of every frame the room sends it. `false` for a spoke this room cannot admit.
     *
     * A spoke that reads a room's id is told it, whatever it is ([roomId] was built and checked when
     * this hub was). `false` when its link refuses the send: a link already tearing, which the loom
     * deregisters, so swallowing the failure costs only the registration it was for.
     * `runCatchingCancellable` rethrows this coroutine's own cancellation, and a link's send is not
     * one that mints one.
     *
     * A spoke that does not ([SpokeWire.Legacy]) is told nothing on the link's control channel, and
     * this is the one place that decides whether it is admitted: only to a room presenting as the id
     * its link knows the hub by. Any other room refuses it, telling it [oldClients] ([refuseOldClient]).
     */
    private suspend fun introduce(sender: OutboundSender): Boolean = when (val wire = sender.wire) {
        SpokeWire.Legacy -> selfId == linkId || refuseOldClient(sender)
        is SpokeWire.ReadsRoomIds -> runCatchingCancellable { wire.announce(roomId) }.isSuccess
    }

    /**
     * Refuse [sender]'s spoke, which cannot read this room's id, sending it the [oldClients] refusal
     * if there is one and this link has not been sent it yet. Always `false`: the spoke is refused
     * whatever it is told.
     *
     * Sent on this room's channel, through [sender], and best-effort as [broadcast] is: a link tearing
     * as it is refused is the loom's to deregister. Whether to send is decided in the same critical
     * section that records it, so a refusal is never *decided* after [close] collapsed the room. The
     * send itself runs outside [lock], so a close racing it can still let that one refusal out, which
     * is harmless: the spoke is refused either way.
     *
     * The `!closed` term is reachable only on a multi-threaded dispatcher. [deliver] checks [closed]
     * under [lock] just before calling here, with no suspension point between, so on a single-threaded
     * one no [close] can run in between and no test there can make the term matter.
     */
    private suspend fun refuseOldClient(sender: OutboundSender): Boolean {
        val payload = when (val told = oldClients) {
            ChosenHostId.OldClients.TellNothing -> return false
            is ChosenHostId.OldClients.Refuse -> told.payload
        }
        val first = lock.withLock { !closed && refusedOldClients.add(sender) }
        if (first) runCatchingCancellable { sender.send(payload) }
        return false
    }

    /**
     * Deregister [connPeerId] when its underlying link tears — but only if [sender] is still the
     * registered handle. A reconnect (same id, fresh connection) may have already replaced the
     * entry; the stale connection's teardown must not evict the live re-registered membership.
     *
     * Thread-safe.
     */
    internal fun deregister(connPeerId: PeerId, sender: OutboundSender) {
        lock.withLock {
            refusedOldClients.remove(sender)
            if (registered[connPeerId] === sender) {
                registered.remove(connPeerId)
                _peers.update { it - connPeerId }
                if (principals.remove(connPeerId) != null) _attestedPrincipals.value = principals.toMap()
            }
        }
    }

    override suspend fun broadcast(payload: ByteArray) {
        checkOpen()
        val targets = lock.withLock { registered.values.toList() }
        targets.forEach { sender ->
            runCatchingCancellable { sender.send(payload) }
                .onFailure { /* best-effort: torn spoke — ignore */ }
        }
    }

    /**
     * Send to one member, on the link that is registered for it now. What that link's failure becomes (#4523):
     *
     * - **[PayloadTooLarge] goes through.** Nothing was sent, and the link is as good as before.
     * - **Any other exception is [PeerNotConnected], with the link's own as its cause.** A link that will not
     *   take a frame is news about that member and never about this room, whatever type it came as. A torn link
     *   throws an [IllegalStateException] and may make up a cancellation. Passed on as they are, the first would
     *   say that this room is closed, and the second would end the caller without a word.
     * - **After [close] it is the closed room's [IllegalStateException]** (#2448).
     * - **The caller's own cancellation stays one**, whatever the link threw because of it.
     *
     * The member may have had the frame all the same, so it is not sent again here. That holds too when the member has
     * come back on a new link meanwhile: it is still in [peers], and the caller's next frame uses that link.
     */
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        checkOpen()
        // `registered` holds the spokes, never the hub itself, so without this a self-send fell out
        // as PeerNotConnected for an id the hub's own `peers` names (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        val target = lock.withLock { registered[peer] }
            ?: throw PeerNotConnected(peer)
        try {
            target.send(payload)
        } catch (tooLarge: PayloadTooLarge) {
            throw tooLarge
        } catch (refused: Exception) {
            currentCoroutineContext().ensureActive()
            if (state.value is SeamState.Torn) throw IllegalStateException(closedMessage, refused)
            throw PeerNotConnected(peer, refused)
        }
    }

    override suspend fun close(reason: CloseReason) {
        // Leave the owner's room table FIRST, before `closed` is set. This guarantees only that a
        // host of this name arriving AFTER close() starts never gets a hub already marked closed
        // (told after the collapse instead, a host landing in between would be handed this hub,
        // closed and still listed: #3041 in a narrower window). It does not stop a host that landed
        // BEFORE the owner's close reached here: the room table is idempotent and drops the entry
        // only through this hook, so that host got this hub, which then closes. Callers must
        // finish closing the old room before re-hosting its name (see [MuxServerLoom]).
        // A frame already past the loom's room lookup can likewise still reach this hub, because
        // the lookup and the [deliver] are not atomic; the roster collapse plus the [closed]
        // re-check in [deliver] contain it. Outside [lock], so the owner's own lock is never
        // taken inside this hub's.
        onClose(this)
        // Collapse the roster to { selfId } BEFORE latching Torn. [Seam.peers] makes that an ORDERED
        // obligation — a consumer woken by the terminal state must already observe the collapse — and
        // it is `{ selfId }`, not `emptySet()`: the hub is a peer in its own room roster, so an empty
        // set overshoots the contract in the other direction (see the [_peers] note above).
        //
        // The [closed] marker set in the SAME critical section is what replaces the old latch-first
        // order. That order existed so a [deliver] acquiring the lock after the clear would read
        // `Torn` and decline; with the collapse now ahead of the latch there is a window in which the
        // hub is collapsed but not yet Torn, so the guard can no longer be a read of `state`. Marking
        // and clearing atomically closes that window instead of narrowing it — and it is strictly
        // stronger than the state read, since it cannot be observed half-applied.
        //
        // [lock] is deliberately NOT held across `tear`: that write resumes `state` collectors, which
        // can run consumer code inline and re-enter this hub, inverting the lock order against
        // [deliver]. Clearing before the (still single-shot) latch is safe for a losing caller too —
        // everything in the block is idempotent.
        lock.withLock {
            closed = true
            registered.clear()
            principals.clear()
            refusedOldClients.clear()
            _peers.value = setOf(selfId)
            _attestedPrincipals.value = emptyMap()
        }
        if (!stateGate.tear(reason)) return
        inboundSpool.close()
    }

    private val closedMessage get() = "RoomHubSeam for '$channelName' is closed"

    private fun checkOpen() {
        check(state.value !is SeamState.Torn) { closedMessage }
    }

    // A spoke is an OutboundSender, which cannot be asked. Closing the hub closes no spoke's link.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
