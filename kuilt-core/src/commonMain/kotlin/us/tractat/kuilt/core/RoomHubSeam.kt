package us.tractat.kuilt.core

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.internal.FoldedStateFlow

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

    /** How much has come from the far end on this connection, or `null`, the default, when it cannot tell ([Seam.arrivedFrom]). */
    val arrived: Long? get() = null

    /**
     * What this spoke's link reads beyond a room's frames. [SpokeWire.Legacy], the default, is a
     * spoke that has not said it reads a room's chosen id: a client older than protocol 16, or a
     * hand-built sender in a test.
     */
    val wire: SpokeWire get() = SpokeWire.Legacy

    /**
     * Whether this link has let its far end go, for good. A failed [send] does not say so by itself. Once the far end's
     * stream has ended, in good order or not, the link takes no more frames, and its far end stays until the ones it
     * sent have been read.
     *
     * `false`, the default, is a sender that never says, and its member stays until [RoomHubSeam.deregister].
     */
    val lost: Boolean get() = false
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

    /** A spoke that reads a room's chosen id. */
    class ReadsRoomIds(val announce: Announce) : SpokeWire

    /** Tells a spoke a room's id, with a [HubControl.RoomId] on its link. */
    fun interface Announce {
        /**
         * Puts [word] behind what is queued for the link now and returns without waiting for it to go, so the caller can read on (#3620).
         * What is sent on the link after this returns comes after it.
         *
         * @param onOver called once [word] waits for room in the link's queue no longer, because it has some or because the link has gone.
         *   That may be before this returns. It says nothing about a link that dies later, while the word is in the queue. Of several calls
         *   for one word that still waits, only the last one's is called.
         * @return `false` if the link refused it at once, or is closed.
         */
        fun announce(word: HubControl.RoomId, onOver: () -> Unit): Boolean
    }
}

/**
 * What a hub's rooms do for a peer over its links. [Replaceable] is agreed on each link all the same, and applied by
 * nobody: `LinkRank` chooses between the links of one mesh, and here each link has a mesh of its own. A room has a rule
 * of its own for a peer that comes back, under *Reconnect / resume* on [RoomHubSeam].
 */
internal val HUB_FEATURES: LinkFeatures = LinkFeatures.of { feature ->
    when (feature) {
        Paced -> FeatureSupport.Shared
        Replaceable -> FeatureSupport.None("each link has a mesh of its own: a room writes to the link it last heard the peer on")
    }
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
 * A connection is deregistered via [deregister] when its underlying link tears. A send that finds the link dead first
 * ([OutboundSender.lost]) takes a member with no later link out at once, from this room only: its other rooms list it
 * until a send of their own, or the teardown. What it had sent before is still read here, and does not bring it back (#4587).
 *
 * ## Reconnect / resume
 *
 * Registration is keyed by [PeerId]. A returning peer (same id, fresh connection) replaces the
 * stale entry; the stale connection's later [deregister] is a no-op because its [OutboundSender]
 * is no longer the registered one — the resumed membership survives the old connection's teardown.
 *
 * The old link may still have frames to read then. They are read, and what they do to the entry depends on that link. One
 * that is alive takes the place back, since a room writes to the link it last heard the peer on. One that is dead
 * ([OutboundSender.lost]) does not (#4721).
 *
 * When a link that took the place back ends, or a send finds it dead, the member moves to the latest link still alive that
 * joined the room after it, under the same principal, and never leaves [peers] (#4739). It never moves to an earlier link. A
 * peer dials again once its old link is gone, so when its latest link ends it has left, even if the hub has not yet
 * noticed that the old one is dead. An earlier link that is alive after all brings the member back with its next frame.
 *
 * A move asks the [authorizer] nothing: it let that link in already. To put a member out, end all of its links. Where no link
 * is attested, the later link may be a stranger's, who could have taken the id with a frame in any case.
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
 *   [deregister], or a send that finds it dead, if the member has no later link to move to. The hub
 *   cannot tell a dead link it has not noticed
 *   from a quiet one, so an id stays held until one of the two. That wait falls only on a *different*
 *   principal, and through a [MuxServerLoom] it lasts until the teardown.
 * - **The same principal replaces its own link on its first frame**, whether the old one is noticed dead or not. So a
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
 * All mutable state ([registered], [admitted] and the [attestedPrincipals] roster) is guarded by a reentrant
 * lock. Suspend calls (authorizer, sends, spool delivery) are always performed **outside** the lock.
 * The roster and the lifecycle are one [RosterGate]. [close] tears it, once, and a [deliver] still under way is then
 * refused, so it can bring nobody back.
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

    /** A link this room has let in, and whom the host verified on it. */
    private class Admitted(val sender: OutboundSender, val principal: Principal?)

    /**
     * Every link let in for each id, in the order they joined, the registered one among them. Guarded by [lock]. A
     * link leaves at its [deregister], or when a send finds it dead, and the map empties at [close].
     */
    private val admitted = mutableMapOf<PeerId, List<Admitted>>()

    /**
     * Host-verified principals of currently-registered peers ([PrincipalRoster]). Maintained under
     * [lock] in the SAME critical sections that mutate [registered] and [roster], so its key set can
     * never desync from the live membership: an entry is added only alongside a registration and
     * removed only in [releaseLocked] or [close].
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
     * same critical sections. An entry ends with the connection it describes, or passes with the id to a
     * later connection of the same principal.
     */
    private val principals = mutableMapOf<PeerId, Principal>()

    /**
     * The links whose spoke this room has sent its [oldClients] refusal, by sender identity, so each
     * is sent it once. Guarded by [lock]. A sender is one link's handle for this room's channel, so it
     * leaves at that link's [deregister], and the set empties at [close].
     */
    private val refusedOldClients = mutableSetOf<OutboundSender>()

    /**
     * The dead links that the loom has not torn down yet: those a send found dead ([letGoIfLost]), and those that spoke
     * once their member was here on another ([deliver]). Guarded by [lock]. The loom is still reading each of
     * them, so its [deregister] is still to come and takes it out. The set empties at [close].
     */
    private val letGo = mutableSetOf<OutboundSender>()

    // The hub is a peer in its own room (#1506), and it is as good between joiners as with them.
    private val roster = RosterGate(selfId, EmptyRoster.SaysNothing)
    override val peers: StateFlow<Set<PeerId>> = roster.peers
    override val state: StateFlow<SeamState> = roster.state

    private val _attestedPrincipals = MutableStateFlow<Map<PeerId, Principal>>(emptyMap())

    // Through the roster, so that a principal is never named for somebody who is not in it, a closed hub's included.
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>> =
        FoldedStateFlow(_attestedPrincipals, roster.peers) { attested, there -> attested.filterKeys { it in there } }

    override val capability: StateFlow<TransportCapability> = MutableStateFlow(
        TransportCapability(
            roles = emptySet(),
            availability = FabricAvailability.Unknown("no live path observer on this fabric"),
            encrypted = Claim.No("a hub does not say for the links its spokes came in on"),
            confirmsFlush = Claim.No("a hub cannot tell what its spokes' links still hold"),
            watchesPath = Claim.No("a hub does not follow its spokes' paths"),
            reach = Reach.ROUTED,
            features = HUB_FEATURES,
        ),
    ).asStateFlow()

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

    private val tally = ArrivalTally<OutboundSender>(peers)

    /** The connection carries the frames of all its rooms, and those of the others count too: its device is there. */
    override fun arrivedFrom(peer: PeerId): Long? = tally.read(peer) {
        val sender = lock.withLock { registered[peer] }
        if (sender == null) emptyMap() else mapOf(sender to sender.arrived)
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
        val (alreadyRegistered, isLetGo) = lock.withLock { (registered[connPeerId] === sender) to (sender in letGo) }
        if (isLetGo) {
            // Sent before its link died, so it is read. Registered again, it would bring back a member who has left, or
            // take the place of the link she is on now, until the loom's teardown. Somebody else may hold the id by now, and the frame is not theirs.
            if (lock.withLock { refusesLocked(connPeerId, principal) }) return
        } else if (!alreadyRegistered) {
            // A spoke dialing as the room's own id would be listed as the room itself. Refused first,
            // so nothing about the room, its id included, is ever sent to it.
            if (connPeerId == selfId) return
            if (!authorizer.authorize(connPeerId, channelName)) return
            // Every refusal runs before the room's id is told, so it is told only to a client the room
            // would have. They run again under the registration lock below, since the hub can close
            // and a link can be attested while this one is suspended here.
            if (lock.withLock { refusesLocked(connPeerId, principal) }) return
            val introduced = introduce(connPeerId, sender)
            // Asked after the announcement, which a dead link can refuse. One that dies while the word still waits lets the member go then.
            // Outside [lock], as every answer of a sender's is.
            val deadButReadable = canRead(sender) && sender.lost
            if (!introduced && !deadButReadable) return
            val mayDeliver = lock.withLock {
                if (refusesLocked(connPeerId, principal)) return@withLock false
                // A send found it dead since it was asked. Read, and not registered, as above.
                if (sender in letGo) return@withLock true
                if (deadButReadable && connPeerId in registered) {
                    // She is here on another link. This one never registers again: it would take the live link's place,
                    // and its own teardown would then take her out (#4721).
                    letGo += sender
                    return@withLock true
                }
                if (!introduced) return@withLock false
                // The hub can have closed since the line above. Then nothing is registered either.
                if (roster.update { it + connPeerId } == RosterUpdate.REFUSED) return@withLock false
                registered[connPeerId] = sender
                val links = admitted[connPeerId].orEmpty()
                if (links.none { it.sender === sender }) admitted[connPeerId] = links + Admitted(sender, principal)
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
            if (!mayDeliver) return
            // It can have died since it was asked, and then the end of the announcement found nobody to let go.
            if (!deadButReadable) letGoIfLost(connPeerId, sender)
        }
        inboundSpool.deliver(frame)
    }

    /**
     * Whether this hub refuses to register [connPeerId]'s link, attested as [principal], as things
     * stand now. Caller holds [lock]; [deliver] asks before telling the spoke anything and again in
     * the registration critical section.
     */
    private fun refusesLocked(connPeerId: PeerId, principal: Principal?): Boolean {
        // [deliver] can have been suspended in the authorizer or in a refusal while the hub closed.
        if (state.value is SeamState.Torn) return true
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
        // construction (both are mutated only in [deliver], [releaseLocked] and [close], and an
        // entry is only ever added in [deliver] alongside a registration), so an entry IS a live
        // attested link. A peer whose link dropped is out of both maps and rejoins freely,
        // attested or not.
        //
        // A [MuxServerLoom] refuses most such links before they reach a room, since it holds an id
        // across all its rooms. This one still decides alone for the link the loom let in while the
        // id was held unattested, and keeps the room's own maps true whoever drives it.
        //
        // Refusal is structural and silent — not registered, not in [peers], frame dropped —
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
     * this hub was). That does not wait for the link: a large frame of another room can be ahead of it, and the
     * loom reads nothing more from this link before [deliver] returns. `false` when the link refuses it at once: a link
     * already tearing, which the loom deregisters, so it costs only the registration it was for.
     *
     * A spoke that does not ([SpokeWire.Legacy]) is told nothing on the link's control channel, and
     * this is the one place that decides whether it is admitted: only to a room presenting as the id
     * its link knows the hub by. Any other room refuses it, telling it [oldClients] ([refuseOldClient]).
     */
    private suspend fun introduce(connPeerId: PeerId, sender: OutboundSender): Boolean = when (val wire = sender.wire) {
        SpokeWire.Legacy -> canRead(sender) || refuseOldClient(sender)
        is SpokeWire.ReadsRoomIds -> wire.announce.announce(roomId) { letGoIfLost(connPeerId, sender) }
    }

    /** Whether [sender]'s spoke can tell who this room is: by the room's own id, or because its link knows the hub by it. */
    private fun canRead(sender: OutboundSender): Boolean = selfId == linkId || sender.wire is SpokeWire.ReadsRoomIds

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
     * The `Torn` term is reachable only on a multi-threaded dispatcher. [deliver] checks it
     * under [lock] just before calling here, with no suspension point between, so on a single-threaded
     * one no [close] can run in between and no test there can make the term matter.
     */
    private suspend fun refuseOldClient(sender: OutboundSender): Boolean {
        val payload = when (val told = oldClients) {
            ChosenHostId.OldClients.TellNothing -> return false
            is ChosenHostId.OldClients.Refuse -> told.payload
        }
        val first = lock.withLock { state.value !is SeamState.Torn && refusedOldClients.add(sender) }
        if (first) runCatchingCancellable { sender.send(payload) }
        return false
    }

    /**
     * Deregister [connPeerId] when its underlying link tears — but only if [sender] is still the
     * registered handle. A reconnect (same id, fresh connection) may have already replaced the
     * entry; the stale connection's teardown must not evict the live re-registered membership.
     * A member with a later link that is alive moves to it ([release]).
     *
     * Thread-safe.
     */
    internal fun deregister(connPeerId: PeerId, sender: OutboundSender) {
        release(connPeerId, sender) {
            refusedOldClients.remove(sender)
            letGo.remove(sender)
        }
    }

    /**
     * Let [connPeerId]'s link go if it is [OutboundSender.lost]. Asked after a send to it failed, once the room's id waits for it no
     * longer, and once it is registered. A member who has come back on
     * another link meanwhile stays, and one with a later link that is alive moves to it. The link is marked in either case,
     * since it may be about to speak again ([deliver]). The loom's [deregister] follows, and finds nobody to remove.
     */
    private fun letGoIfLost(connPeerId: PeerId, sender: OutboundSender) {
        // Read outside [lock], as every answer of a sender's is.
        if (!sender.lost) return
        release(connPeerId, sender) { wasHere -> if (wasHere) letGo += sender }
    }

    /**
     * Drop [sender] from [connPeerId]'s links. If it was the registered one, the member moves to the latest of the
     * [laterLinksLocked] that is alive, or leaves if there is none. [alongside] runs in the same critical section, and is told
     * whether [sender] was one of the links at all.
     *
     * A link is asked whether it is alive outside [lock], so another call can change the links meanwhile. It then
     * starts again. Each new start needs another link to have come, gone or spoken, so it ends.
     */
    private inline fun release(connPeerId: PeerId, sender: OutboundSender, alongside: (wasHere: Boolean) -> Unit) {
        var released = false
        while (!released) {
            val later = lock.withLock { laterLinksLocked(connPeerId, sender) }
            val next = later.lastOrNull { !it.sender.lost }
            lock.withLock {
                if (laterLinksLocked(connPeerId, sender) == later) {
                    alongside(releaseLocked(connPeerId, sender, next))
                    released = true
                }
            }
        }
    }

    /**
     * The links [connPeerId] can move to when [sender] goes: those that joined after it, under the same principal. None
     * unless [sender] is the registered one. Caller holds [lock].
     */
    private fun laterLinksLocked(connPeerId: PeerId, sender: OutboundSender): List<Admitted> {
        if (registered[connPeerId] !== sender) return emptyList()
        val links = admitted[connPeerId].orEmpty()
        val at = links.indexOfFirst { it.sender === sender }
        return links.drop(at + 1).filter { it.principal == links[at].principal }
    }

    /**
     * Drop [sender], and put [next] in its place if it was [connPeerId]'s registered link, or remove the member if [next]
     * is `null`. Says whether it was one of the id's links. The principal stays with the id, since [next] has the same one. Caller holds [lock].
     */
    private fun releaseLocked(connPeerId: PeerId, sender: OutboundSender, next: Admitted?): Boolean {
        val links = admitted[connPeerId].orEmpty()
        val left = links.filterNot { it.sender === sender }
        if (left.size == links.size) return false
        if (left.isEmpty()) admitted.remove(connPeerId) else admitted[connPeerId] = left
        if (registered[connPeerId] === sender) {
            if (next != null) {
                registered[connPeerId] = next.sender
            } else {
                registered.remove(connPeerId)
                roster.update { it - connPeerId }
                if (principals.remove(connPeerId) != null) _attestedPrincipals.value = principals.toMap()
            }
        }
        return true
    }

    /**
     * Send to every member at once. One that has stopped reading keeps this call waiting, and no other member (#4572).
     */
    override suspend fun broadcast(payload: ByteArray) {
        checkOpen()
        val targets = lock.withLock { registered.toList() }
        coroutineScope {
            for ((peer, sender) in targets) {
                // Undispatched, so each link's place in its queue is taken here, in the order of the calls.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        sender.send(payload)
                    } catch (_: Exception) {
                        // Best-effort: the caller is not told of a spoke that did not take it.
                        currentCoroutineContext().ensureActive()
                        letGoIfLost(peer, sender)
                    }
                }
            }
        }
    }

    /**
     * Send to one member, on the link that is registered for it now. What that link's failure becomes (#4523):
     *
     * - **[PayloadTooLarge] goes through.** Nothing was sent, and the link is as good as before.
     * - **Any other exception is [PeerNotConnected], with the link's own as its cause.** A link that will not
     *   take a frame is news about that member and never about this room, whatever type it came as. A torn link
     *   throws a [SeamTorn] and may make up a cancellation. Passed on as they are, the first would
     *   say that this room is closed, and the second would end the caller without a word. If the link has let the member
     *   go, so has this room by the time it throws, unless she has a later link: [peers] does not name a member no frame can
     *   reach (#4587).
     * - **After [close] it is the closed room's [SeamTorn]** (#2448).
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
            if (state.value is SeamState.Torn) throw SeamTorn(closedMessage, refused)
            letGoIfLost(peer, target)
            throw PeerNotConnected(peer, refused)
        }
    }

    override suspend fun close(reason: CloseReason) {
        // Leave the owner's room table FIRST, before the roster is torn. This guarantees only that a
        // host of this name arriving AFTER close() starts never gets a hub already marked closed
        // (told after that instead, a host landing in between would be handed this hub,
        // closed and still listed: #3041 in a narrower window). It does not stop a host that landed
        // BEFORE the owner's close reached here: the room table is idempotent and drops the entry
        // only through this hook, so that host got this hub, which then closes. Callers must
        // finish closing the old room before re-hosting its name (see [MuxServerLoom]).
        // A frame already past the loom's room lookup can likewise still reach this hub, because
        // the lookup and the [deliver] are not atomic; the torn [roster] refuses it. Outside [lock], so the owner's own lock is never
        // taken inside this hub's.
        onClose(this)
        // The roster's gate ends both the roster and the state, and after it no [deliver] can register anybody. So what
        // is cleared next stays clear. Not under [lock]: it can run a collector's code, which may call this hub.
        val ended = roster.tear(reason)
        lock.withLock {
            registered.clear()
            admitted.clear()
            principals.clear()
            refusedOldClients.clear()
            letGo.clear()
            _attestedPrincipals.value = emptyMap()
        }
        if (!ended) return
        inboundSpool.close()
    }

    private val closedMessage get() = "RoomHubSeam for '$channelName' is closed"

    private fun checkOpen() {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
    }

    // A spoke is an OutboundSender, which cannot be asked. Closing the hub closes no spoke's link.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
