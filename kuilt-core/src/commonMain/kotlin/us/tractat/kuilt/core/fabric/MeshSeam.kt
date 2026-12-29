@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import us.tractat.kuilt.core.ArrivalTally
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.RosterGate
import us.tractat.kuilt.core.RosterUpdate
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.flushBelow
import us.tractat.kuilt.core.internal.least
import us.tractat.kuilt.core.leastCertain
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import us.tractat.kuilt.core.SeamTorn

/**
 * A [Seam] over a fully-connected N-peer mesh of point-to-point [Connection]s, with support for
 * admitting links that arrive after construction.
 *
 * Obtain one from [meshSeam]. Beyond the [Seam] contract it adds [addLink] for dynamic peer-join,
 * and it is a [PrincipalRoster]: host-verified principals attached to admitted connections (via
 * [us.tractat.kuilt.core.withPrincipal]) are observable per peer, maintained atomically with the
 * link set.
 *
 * **A principal vouches for a link, not for a peer id** (#3790). A peer id is whatever a link's
 * greeting says, and a second link announcing a live peer's id contends for it in dedup. Its
 * winner holds the id, and [attestedPrincipals] then names the winner's principal, or none
 * (#2387). So a link attested as a different principal can take an id over. To refuse that, give
 * the mesh a [LinkAdmission] that binds an id to the principal it may be announced under; #3781's
 * key-bound ids make the id itself prove its key. A
 * [us.tractat.kuilt.core.RoomHubSeam] has no such hook and needs none for this: it refuses the second
 * principal itself, which a mesh cannot, since both ends must derive the same winner.
 *
 * **Each peer has a queue of its own**, for what is still to be sent to it. A [broadcast] returns once the frame is in every queue, so a
 * slow peer holds up nobody, and it waits while one of them is full ([DEFAULT_MESH_MAX_QUEUED_BYTES]). Frames leave in the order of the calls,
 * also when another link replaces the peer's. A link whose far end shows no sign of reading is dropped, as one
 * whose send fails is: see [DEFAULT_MESH_STALL_BOUND]. A peer that leaves [peers] loses what was queued for it, and gets none of it when it
 * comes back. `broadcast` does not say so.
 *
 * **[sendTo] returns once the transport has all of the frame**, behind what was queued before. It throws [PeerNotConnected] if the peer goes
 * first. The peer may have had the frame all the same: a link can fail after the last byte has gone. So if another link had
 * replaced the one that failed, the frame is sent again there, unless its last bytes had gone. Then it throws too, and the peer is still
 * in [peers].
 *
 * **To send and then close, call [flush] in between.** [close] throws the queues away.
 *
 * **Cancelling drops no peer**, and the caller leaves at once. A cancelled `sendTo` takes its frame back, and a cancelled broadcast takes it back from
 * the queues that had no room for it yet. If the first bytes of a frame had gone to the transport, the link finishes it.
 */
public interface Mesh : Seam, PrincipalRoster {
    /**
     * The peers that are kept out for now, because they have stopped reading again and again. **Do not dial
     * them:** the link would be cut before either end lists the other. Dial one again once it has left this set.
     *
     * The first time a peer stops reading it is let go, and may come back at once, since a phone that froze looks the same. After the
     * second time it is kept out for the stall bound, which is 10 s by default. Each further time doubles that, up to two
     * minutes. **It starts again from the beginning** once it has been let back in and has then either kept up for a stall
     * bound, or not stopped within two minutes. A peer keeps up as long as it reads on, or there is nothing for it to read.
     *
     * **An outage of the network can look the same.** Where the transport does not watch its path, as TCP and WebSocket do not
     * ([LinkTraits.path]), one that outlasts the stall bound while something is being sent counts as a peer that stopped. Outages
     * do not add up, since a healthy peer keeps up in between. If they come so close together that it cannot, it may be in here for a while.
     *
     * A peer is in here before it leaves [peers], so whoever sees it leave can look here first. It is emptied right after the seam has
     * become [SeamState.Torn], so a peer that leaves it while the seam is woven may come back.
     */
    public val refused: StateFlow<Set<PeerId>>

    /**
     * Admit a [Connection] to a peer that dialed in after construction.
     *
     * Greets the far end ([FormedLink.greet]) to learn its [PeerId], applies the mesh's
     * [LinkAdmission] policy, dedups against existing links using the same canonical rule as
     * construction (see [meshSeam]), updates [peers], and launches the link's read loop.
     * Suspends through the greeting and admission policy; adopted readers start in the seam scope.
     *
     * The admission check runs **within** the greeting, before link publication — the first
     * moment the joiner's self-asserted [PeerId] is known, and the last moment before the
     * link can contend in duplicate-link dedup or receive frames. A rejected connection is
     * closed and never published — it never reaches the dedup tiebreak (so a forged link can
     * never displace a live one), never joins [peers], and never lands in [attestedPrincipals].
     *
     * **Reject-and-continue:** rejection affects **only** the one link. It is surfaced as a
     * [LinkRejectedException] — the per-link signal a hub accept-pump (`hostedOverlay`) absorbs and
     * debug-logs — and never tears down the seam or any other admitted link. Because the mesh
     * admits many joiners one at a time, an unauthorized joiner cannot disturb the live session or
     * concurrent legitimate ones.
     *
     * **The answer says what became of the link,** and so what to do next. See [AddedLink]. Four of its cases take no link, and are no fault of
     * the link either.
     *
     * @throws LinkRejectedException if the mesh's [LinkAdmission] policy rejects the link — a
     *   non-fatal per-link signal; the seam and all other links stay intact. The next dial has the same answer until the policy has another.
     * @throws LinkNotOpenedException if the link does not open: it breaks, or the far end says a good Hello and does not let
     *   this one in. **A far end that keeps this one out after a stall is this exception too,** and it does not say for how long. Dial
     *   again, with a back-off.
     * @throws HelloFormatException if the far end says no Hello within 10 s, or a bad one. Dial again, with a back-off.
     * @throws us.tractat.kuilt.core.SeamTorn if the mesh had ended before the call.
     * @param conn A fresh, unread [Connection]. The mesh wraps it with [singleCollection] before reading,
     *   so the greeting and the read loop share ONE collection of [Connection.incoming] — a cold,
     *   single-collection conn (a stream fabric's `framed()`) works as well as a hot channel-backed
     *   one, exactly as construction does.
     *
     *   The mesh takes ownership on entry. An exit before adoption closes [conn] (and its wrapper
     *   pump), including cancellation during the greeting or admission policy. After adoption,
     *   reader and drain startup belong to the seam: cancelling this call cannot strand them or
     *   close an adopted connection. Callers must not close [conn] merely because this call was
     *   cancelled; the seam owns disposal of both live links and draining dedup losers.
     * @param redialOf the peer that you dialled although it is in [peers], because you doubt the link to it. **Name it, or the new link may lose
     *   to a dead one.** Say a phone comes back to the front, and neither end has noticed that their link died. With
     *   nothing else to go by, a random draw decides between the two links. With `redialOf` the new one wins at both ends. The peer
     *   stays in [peers], and the old link is closed once the app has all that arrived on it.
     *
     *   **Do it for a reason to doubt the link,** such as an app that came back or a network that changed, and name the peer on each dial for
     *   that reason until one opens. Never do it each time a discovery service sights the peer: every such dial that opens replaces the
     *   link, a healthy one too, and one that is replaced again and again never settles.
     *
     *   **Go on dialling a peer that is not in [peers].** A dead link can still beat the first dial after a loss in two rare cases, and the next
     *   dial wins. Either two links were opening at the same moment, and one of them died, or was given up by the end that had dialled it. Or
     *   this mesh lost more than 1,024 other peers while the link was opening. The peer then leaves [peers] again after about 2 s, or the answer is
     *   [AddedLink.Stale].
     *
     *   It costs nothing to name a peer that has left [peers] meanwhile: then this is an ordinary dial. If somebody else answers, that
     *   is an ordinary link to them, and no error.
     * @return what became of [conn].
     * @sample us.tractat.kuilt.core.fabric.sampleRedial
     */
    public suspend fun addLink(conn: Connection, redialOf: PeerId? = null): AddedLink
}

/** One link of a mesh. Only a [FormedLink] that agreed on [Replaceable] can be one, since a mesh has to rank its links. */
private class Link(private val formed: FormedLink, replaceable: BothEnds, scope: CoroutineScope) {
    val remoteId: PeerId = formed.remoteId
    val conn: Connection = formed.connection
    val principal: Principal? = formed.principal
    private val farSettings = Replaceable.settings.read(replaceable.theirs)
    val rank: LinkRank = LinkRank.of(Replaceable.settings.read(replaceable.mine), farSettings)

    /** The far end said here that it had no link to this end that it trusts. */
    val farTrustsNoLink: Boolean get() = farSettings.standing.trustsNoLink

    /** Which link of its seam it is, in the order in which they opened. Set as the seam takes it, and guarded by the seam's lock. */
    var place: Long = 0

    /** The far end has said that it writes nothing more here. It can say so before this end has seen the other link. */
    val farGoodbye = CompletableDeferred<Unit>()

    suspend fun awaitLost(): LinkLoss = formed.awaitLost()

    /** How long the far end gave no cause for complaint here ([PacedConnection.wasGoodFor]). */
    val wasGoodFor: Duration get() = (conn as? PacedConnection)?.wasGoodFor ?: Duration.ZERO

    /** How much has come from the far end here ([FormedLink.arrived]). */
    val arrived: Long? get() = formed.arrived

    /** Whether a feature of the link has found it lost. Then [awaitQuiet] returns too. */
    val isLost: Boolean get() = formed.lost.isCompleted

    /** Set where the transport paces by itself. */
    private val oneByOne: GivenOneByOne? = if (conn is PacedConnection) null else GivenOneByOne(conn, scope)

    /**
     * Give [frame] its place here ([GivenFrame]). Called under the seam's lock.
     *
     * @param last this end sends nothing here after it.
     */
    fun give(frame: ByteArray, last: Boolean = false): GivenFrame =
        oneByOne?.give(frame) ?: (conn as PacedConnection).give(frame, last)

    /** Why a payload of [bytes] cannot go here, or `null`. */
    fun oversizeOrNull(bytes: Int): PayloadTooLarge? = conn.oversizeOrNull(bytes, reservedBytes = MeshWire.TYPE_BYTES)

    /** Suspends until nothing is under way here ([PacedConnection.awaitQuiet]). A transport that paces by itself does not say. */
    suspend fun awaitQuiet() {
        (conn as? PacedConnection)?.awaitQuiet()
    }

    /** Give the far end [within] to show that it still reads here ([PacedConnection.doubt]). */
    fun doubt(within: Duration) {
        (conn as? PacedConnection)?.doubt(within)
    }
}

/**
 * Build a fully-connected N-peer mesh [Seam] from a set of raw point-to-point connections.
 *
 * Each [Connection] in [connections] is greeted ([FormedLink.greet]) to learn the remote [PeerId]. Both ends of a
 * link greet at once, and all links are greeted at once. Each link is read as soon as it opens, and this function
 * returns when every one has opened or failed. A far end
 * must be able to agree on [Paced] and [Replaceable], and an older kuilt that cannot is turned away.
 *
 * **Links that do not open:** whatever a far end or its link does wrong costs that link alone, and the mesh is built from the
 * others. The far end may be asleep, and say nothing for 10 s. It may be an older kuilt whose Hello this one cannot read.
 * It may not let this end in. If no link is left, the first such failure is thrown: a [HelloFormatException] for no Hello or
 * a bad one, and a [LinkNotOpenedException] otherwise. [admission] is your own code. If it turns a link away or runs out of a
 * time limit of its own, that costs that link alone. If it throws anything else, that is likely a bug, so the whole call
 * fails with it and every link is cut.
 *
 * **Dedup (cross-node agreement):** if two connections resolve the same remote id (duplicate links from
 * a simultaneous dial, or a peer that dials again while its old link looks alive), both ends keep the
 * same one, by what the two ends said on each link. One that opened after an end had lost the other, or while it
 * doubted their link, is the later one and wins. At a tie the smaller nonce does. `docs/architecture/nw-rejoin.md` has the rule.
 *
 * The loser is **drained, not closed** (#2485): it keeps a read loop, is sent one in-band goodbye, and
 * is disposed of only once the remote's goodbye comes back — so the frames a remote that deduped first
 * had already written are still delivered, ahead of the surviving link's, rather than dying at a close.
 * One case is out of order: a surviving link that opens here before the loser has opened may have had
 * frames delivered by then. The loser's come behind them, as one run in their own order ([Seam.incoming]). This is the same treatment [Mesh.addLink] gives a later duplicate; passing duplicate connections here
 * is supported, not merely tolerated.
 *
 * **Per-link failure:** if a link's remote peer disconnects or errors, that peer is removed from
 * [Seam.peers] and the mesh continues operating. The seam remains [SeamState.Woven] until
 * [Seam.close] is called.
 *
 * **Dynamic join:** admit a link that arrives later via [Mesh.addLink].
 *
 * @param selfId this peer's id.
 * @param connections Raw [Connection]s to each prospective peer. These must be fresh and unread. Each is
 *   wrapped with [singleCollection] before reading, so the greeting and the per-link read
 *   loop share ONE collection of [Connection.incoming] — a cold, single-collection connection (a stream
 *   fabric's `framed()`) works as well as a hot channel-backed one
 *   ([us.tractat.kuilt.test.fabric.connectionPair]).
 * @param dispatcher The scope for the per-link `readLoop` coroutines (scheduling only — see the
 *   thread-safety note on the returned seam). Production callers pass `Dispatchers.Default`; test
 *   callers pass a dispatcher derived from the test scheduler so seam internals share the same
 *   virtual clock as the test's `withTimeout`.
 * @param random Source of per-connection nonces. Production defaults to [Random.Default]; tests
 *   pass a seeded [Random] so the dedup tiebreak is deterministic.
 * @param policy Delivery policy for the seam's inbound [Spool]. Defaults to [DeliveryPolicy.Reliable]
 *   (bounded, backpressured). Pass [DeliveryPolicy.Lossy] for a lossy radio-style fabric or
 *   [DeliveryPolicy.Strict] in tests that assert no overflow.
 * @param admission Per-link admission policy, applied within each link's greeting and before it is
 *   published — both to construction-time connections and to every later [Mesh.addLink]. Defaults
 *   to [LinkAdmission.AcceptAll] (byte-identical to today's open behaviour); once supplied, the
 *   policy is authoritative for **every** link, including unattested ones. **Reject-and-continue:**
 *   a construction-time connection the policy declines is closed and dropped, and the mesh is still
 *   built from the surviving links — one rejected joiner never fails construction nor cancels the
 *   concurrent sibling greetings. A rejected link is never published, so it can never contend in
 *   dedup, join [Seam.peers], or land in the [attestedPrincipals] roster.
 * @param drainBound how long a link that another has replaced waits for the far end's goodbye, once nothing is under way
 *   on it. It is also how long such a link has to show that it is alive, if the far end says on a newer link that it has none it trusts. No
 *   replaced link is kept for more than 30 s, however large this is. See [DEFAULT_MESH_DRAIN_BOUND].
 * @param orderingHoldCapacity how many frames of a peer's newer link are held while the app has still to read what arrived
 *   on an older one. See [DEFAULT_MESH_ORDERING_HOLD_CAPACITY].
 * @param onDisplacement raised when a displaced link finishes draining, and when a peer's ordering
 *   hold is full. `kuilt-core` is logger-free, so this is how those surface to a consumer's own
 *   logger. Best-effort and non-suspending; defaults to a silent absorb. See [MeshDisplacement].
 */
@Deprecated(
    message = "meshSeam is ambiguous — it carries hub semantics (never self-torns on drain) under a " +
        "name that reads like a generic mesh. Choose by role: a peer/spoke session whose life ends " +
        "when its last/only peer leaves wants peerMesh (latches Torn on drain, honouring the " +
        "incoming-completes-on-Torn contract); a start-empty-and-grow host that legitimately sits " +
        "empty between joiners wants hubMesh (the byte-identical successor to this behaviour). " +
        "Pre-1.0: no reason to carry three names for two behaviours. The mechanical replacement is " +
        "hubMesh (behaviour-preserving); switch to peerMesh where the site is a genuine spoke.",
    replaceWith = ReplaceWith("hubMesh(selfId, connections, dispatcher, random, policy, admission)"),
    level = DeprecationLevel.WARNING,
)
public suspend fun meshSeam(
    selfId: PeerId,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    onDisplacement: (MeshDisplacement) -> Unit = {},
): Mesh = buildMesh(
    selfId, connections, dispatcher, random, policy, admission,
    latchTornWhenDrained = false, drainBound, orderingHoldCapacity, onDisplacement, DEFAULT_MESH_STALL_BOUND, onLinkNotOpened = { _, _ -> },
)

/**
 * Build a symmetric **peer-mesh** [Seam] — the contract-conforming N-peer fabric.
 *
 * Identical to [meshSeam]/[hubMesh] except for the drain contract: when a peer-mesh that was
 * non-empty loses its **last** link, it latches [SeamState.Torn] and completes [Seam.incoming]
 * together — single-shot and ordered (`Torn` is latched inside the teardown lock; the inbound
 * spool then closes) — honouring the "`incoming` completes once the seam reaches `Torn`, whether
 * via local close or a remote disconnect" invariant on [Seam.incoming]. Use this for a genuine
 * peer-to-peer session whose life ends when every peer has gone.
 *
 * The seam ends once the app's queue has all that the peers before had sent. That can be a little after the last of them has gone from
 * [Seam.peers], when a link was replaced shortly before (#4572). What the last peer itself sent is waited for if it left in good order, and
 * not if its link was lost. [Seam.close] does not wait.
 *
 * Because "was non-empty, now empty" cannot distinguish a drained peer-mesh from a hub that simply
 * lost its one joiner, the role is explicit at construction — it is not inferred. A hub uses
 * [hubMesh] instead.
 *
 * **A peer-mesh MAY start empty and grow.** Pass an empty [connections] list for the deliberate
 * start-empty → grow-via-[Mesh.addLink] → drain lifecycle (e.g. a voter mesh both ends of which
 * dial each other in via `addLink`): the seam is born [SeamState.Woven], and only latches
 * [SeamState.Torn] once it has been **non-empty and then drained back to empty**. The drain latch
 * keys on that runtime "was non-empty, now empty" transition (via [Mesh.addLink] then link loss) —
 * never on the construction list.
 *
 * **Reject-all at construction is dead on arrival.** A construction that *requests* connections but
 * has them **all** rejected by [admission] is born [SeamState.Torn] (the "A2" rule) — it asked for
 * peers, got none, and has nothing that could ever drain, so it must not sit `Woven` forever with an
 * empty roster. This is a quiet born-`Torn`, consistent with "rejection never fails construction" —
 * not a thrown constructor.
 *
 * This makes for one honest asymmetry: `peerMesh(listOf(rejectedConn))` is born-`Torn`, but a
 * `peerMesh(emptyList())` whose *first* [Mesh.addLink] is later rejected stays `Woven`. Construction
 * is a closed roster claim (you named the peers you expect); `addLink` is open-ended (a hub-style
 * accept-pump feeding an initially empty roster). Requesting peers and being denied all of them is
 * failure; requesting none and then having a speculative joiner declined is not.
 *
 * All other parameters behave exactly as documented on [meshSeam].
 *
 * @param stallBound how long a peer may show no sign of reading before the mesh lets it go. See [DEFAULT_MESH_STALL_BOUND]. It is also how
 *   long a peer is first kept out, and how long it has to keep up to start again from the beginning: see [Mesh.refused].
 * @param maxQueuedBytes how much may wait for one peer before a [Seam.broadcast] waits. See [DEFAULT_MESH_MAX_QUEUED_BYTES].
 * @param onLinkNotOpened called for each of [connections] that does not open, as it fails, with that one of [connections]
 *   and the reason. `kuilt-core` has no logger, and a mesh that goes on without a peer throws nothing. So **write a log
 *   line here** if you pass several. A link that [admission] turned away is not told, since that was your own choice. It
 *   must not throw.
 * @sample us.tractat.kuilt.core.fabric.sampleDialAgain
 */
public suspend fun peerMesh(
    selfId: PeerId,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    onDisplacement: (MeshDisplacement) -> Unit = {},
    @IntroducedAt("0.7.10") stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
    @IntroducedAt("0.7.10") maxQueuedBytes: Int = DEFAULT_MESH_MAX_QUEUED_BYTES,
    @IntroducedAt("0.7.10") onLinkNotOpened: (link: Connection, why: Exception) -> Unit = { _, _ -> },
): Mesh = buildMesh(
    selfId, connections, dispatcher, random, policy, admission,
    latchTornWhenDrained = true, drainBound, orderingHoldCapacity, onDisplacement, stallBound, onLinkNotOpened,
    maxQueuedBytes = maxQueuedBytes,
)

/**
 * Build a **hub-mesh** [Seam] — the start-empty-and-grow topology (a host admitting joiners).
 *
 * A hub legitimately sits at an **empty** link set: it is constructed with `connections = emptyList()`
 * and grows via [Mesh.addLink] as joiners dial in, and it may drain back to empty between joiners
 * without its session ending. A hub therefore **never** self-torns on drain — it terminates only via
 * [Seam.close]. This is exactly today's [meshSeam] behaviour, named explicitly.
 *
 * Contrast [peerMesh], which latches [SeamState.Torn] when its last link drops. All parameters
 * behave exactly as documented on [meshSeam].
 *
 * @param stallBound as on [peerMesh].
 * @param maxQueuedBytes as on [peerMesh].
 * @param onLinkNotOpened as on [peerMesh].
 */
public suspend fun hubMesh(
    selfId: PeerId,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    onDisplacement: (MeshDisplacement) -> Unit = {},
    @IntroducedAt("0.7.10") stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
    @IntroducedAt("0.7.10") maxQueuedBytes: Int = DEFAULT_MESH_MAX_QUEUED_BYTES,
    @IntroducedAt("0.7.10") onLinkNotOpened: (link: Connection, why: Exception) -> Unit = { _, _ -> },
): Mesh = buildMesh(
    selfId, connections, dispatcher, random, policy, admission,
    latchTornWhenDrained = false, drainBound, orderingHoldCapacity, onDisplacement, stallBound, onLinkNotOpened,
    maxQueuedBytes = maxQueuedBytes,
)

/**
 * How long a link that another has replaced waits for the far end's goodbye: 2 seconds.
 *
 * It starts once nothing is under way there: the far end has read all that was sent to it and is not in the middle of a frame,
 * and the app here has read what arrived. So a slow link is not cut in the middle of a frame, for 30 seconds at most
 * (#4572). A goodbye mostly comes at once, and this is for a link that is dead.
 *
 * It has a second use. If the far end says on a newer link that it has none it trusts, the old one may well be dead, and it has this long to
 * show a sign of life. `docs/architecture/nw-send.md` has the rule.
 */
public val DEFAULT_MESH_DRAIN_BOUND: Duration = 2.seconds

/**
 * How many frames of a peer's newer link are held while the app has still to read what arrived on an older one: 256.
 *
 * When that many wait, the newer link's far end has to wait too, and the order stays. So that it is not taken for a stall, one more
 * frame is held every so often while the app goes on. `docs/architecture/nw-send.md` has the figures (#4572).
 */
public const val DEFAULT_MESH_ORDERING_HOLD_CAPACITY: Int = DeliveryPolicy.DEFAULT_CAPACITY

/**
 * How long a mesh waits for a peer that shows no sign of reading: 10 seconds, as in `:kuilt-nw`. A starting value to
 * tune, not a derived one (#4402).
 *
 * Each end tells the other how much it has read. So a peer that reads slowly is kept, however slow it is, and one that
 * has stopped is let go: its link is cut and it leaves [Seam.peers] (#4546). It may dial in again at once the first time, and
 * is kept out for this long the second time: see [Mesh.refused].
 * `docs/architecture/link-stall.md` has the rule.
 *
 * Frames for a slow peer wait in a queue of its own, so they hold up nobody else until it is full: see [DEFAULT_MESH_MAX_QUEUED_BYTES].
 */
public val DEFAULT_MESH_STALL_BOUND: Duration = 10.seconds

/**
 * How many bytes a mesh queues for one peer: 4 MiB, as `:kuilt-nw` does. Each frame counts for 128 bytes more than its own, about what it
 * costs in memory, so that many tiny frames have a limit too.
 *
 * While there is room, [Seam.broadcast] returns at once. Once the queue of one peer is full, a broadcast waits for that peer: until it has read
 * on, or for [DEFAULT_MESH_STALL_BOUND] if it has stopped. A server may hold this much for each of its clients. A frame larger than
 * the whole limit waits until the queue is empty, and then goes in alone.
 *
 * **A small frame waits behind all that is queued ahead of it.** With a full queue that is about 4 s on a link of 1 MB/s, and 0.4 s on one of
 * 10 MB/s. So if you send in bulk over a slow link:
 *
 * - **A heartbeat's answer can come too late.** At 200 KB/s, and with the default `HeartbeatConfig`, a healthy peer that only listens is
 *   reported unresponsive after 15 s. If both ends send heartbeats, it is not.
 * - **Raft on the same mesh could hold needless elections.** 0.4 s is over its default election timeout of 150 to 300 ms.
 *
 * A smaller limit makes both less likely, and a broadcast then waits sooner for the slowest peer.
 */
public const val DEFAULT_MESH_MAX_QUEUED_BYTES: Int = 4 * 1024 * 1024

/** How long a link that another has replaced may take in all, however much is still under way on it. */
private val DRAIN_LIMIT: Duration = 30.seconds

/** How often within one stall bound a full hold takes one more frame, so that the far end hears of progress in good time. */
private const val EXTRAS_PER_STALL_BOUND = 3

/**
 * Shared construction for the mesh factories: a [MeshSeam] with no links, which then takes [connections] as
 * [Mesh.addLink] would, all at once. [latchTornWhenDrained] carries the
 * role (peer-mesh `true`, hub `false`) into the seam — the ONLY behavioural difference between the
 * public factories.
 *
 * @param time what the links read the time from ([LinkSettings.time]). Only a test names one, here or as a [LinkTime].
 */
internal suspend fun buildMesh(
    selfId: PeerId,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random,
    policy: DeliveryPolicy,
    admission: LinkAdmission,
    latchTornWhenDrained: Boolean,
    drainBound: Duration,
    orderingHoldCapacity: Int,
    onDisplacement: (MeshDisplacement) -> Unit,
    stallBound: Duration,
    onLinkNotOpened: (Connection, Exception) -> Unit,
    @OptIn(CoreInternalApi::class) time: TimeSource = dispatcher[LinkTime]?.source ?: TimeSource.Monotonic,
    maxQueuedBytes: Int = DEFAULT_MESH_MAX_QUEUED_BYTES,
): Mesh {
    require(stallBound.isPositive()) { "stallBound must be positive (got $stallBound): with none, every send that waits at all drops its peer" }
    // A non-positive hold would give up on the FIRST live-link frame of every drain — the send-order
    // promise silently switched off by a tuning knob. Refused here rather than absorbed: this is the
    // shape of "optional ≠ tuning", and a caller that means "no hold" means "no drain", which is not
    // on offer.
    require(orderingHoldCapacity > 0) {
        "orderingHoldCapacity must be positive (got $orderingHoldCapacity): a hold of zero depth " +
            "disables the mesh's send-order guarantee across a dedup swap rather than tuning it"
    }
    require(maxQueuedBytes > 0) { "maxQueuedBytes must be positive (got $maxQueuedBytes)" }
    val settings = LinkSettings(offers = MESH_FEATURES, needs = MESH_FEATURES, stallBound = stallBound).withTime(time)
    return MeshSeam(
        selfId, dispatcher, random, policy, admission, latchTornWhenDrained,
        drainBound, orderingHoldCapacity, onDisplacement, settings, maxQueuedBytes,
    ).also { it.takeAll(connections, onLinkNotOpened) }
}

/** The far end stalled a short while ago, more than once, and is kept out for now ([StalledPeers]). */
@OptIn(CoreInternalApi::class)
private class KeptOutException(val answer: AddedLink.Refused) :
    Exception("${answer.peer.forLog()} stalled again and is kept out for ${answer.wait}")

/** What a mesh offers on each of its links, and turns a far end away for lacking. */
private val MESH_FEATURES: Set<LinkFeature> = setOf(Paced, Replaceable)

/**
 * Greet the far end of [conn] ([FormedLink.greet]). The link is cut on every way out without one.
 *
 * A far end that is this very peer gives `null`: a dial can lead back to where it came from, and that is no fault.
 */
@OptIn(CoreInternalApi::class)
private suspend fun openLink(
    conn: Connection,
    selfId: PeerId,
    settings: LinkSettings,
    admission: LinkAdmission,
    dispatcher: CoroutineContext,
    random: Random,
    scope: CoroutineScope,
    standing: (PeerId) -> LinkStanding,
): Link {
    val formed = FormedLink.greet(conn, selfId, settings, admission, dispatcher, random, standing = standing)
    formed.agreed[Replaceable]?.let { return Link(formed, it, scope) }
    // [Replaceable] is a rule about two links, so no transport can have it by itself.
    withContext(NonCancellable) { formed.connection.abort() }
    throw LinkFeatureException(Replaceable, "the transport of the link to ${formed.remoteId.forLog()} says it has this by itself, and only a mesh can")
}

/**
 * Close [conn] best-effort: the *conn's* failure to close must not cancel the work that follows (#1834).
 *
 * Every unshielded close in this file goes through here. **The trigger is not "a loop" — it is whether
 * anything the mesh still owes follows the close.** #1834 originally scoped itself to the two multi-item
 * loops and filed the single-item closes as unaffected ("nothing follows them to skip"); that is wrong
 * for two of them, and the item count was never the right axis:
 *
 *  - [MeshSeam.close] — the rest of the roster follows. A half-open leak, and unbounded on a hub,
 *    which accepts arbitrarily many spokes.
 *  - what `MeshSeam.letGo` still holds of a seam that ended with its last peer.
 *
 * A drained dedup loser (#2474) is no longer one of them: `MeshSeam.endDrain` ends it in a coroutine of its own, so
 * that neither a failure nor a wait of the transport's reaches the peer's ordering hold.
 *
 * **Not `runCatchingCancellable`.** That helper discriminates on TYPE, and type cannot separate "my
 * job was cancelled" from "the callee minted one" — most often a `Connection.close` wrapped in
 * `withTimeout(closeTimeout)`, which throws `TimeoutCancellationException` *to its caller* without
 * cancelling that caller's job. `Seam.close` carries no *"must not report failure as cancellation"*
 * obligation — that contract sits only on `sendTo`/`broadcast`/`Loom.weave` — so a consumer minting
 * one here is not even a contract violation, and this library cannot trust consumer impls regardless.
 *
 * **The `ensureActive` is live, not dead.** This is the asymmetry with the `NonCancellable`-shielded
 * sites (the nine fixed in #1824): inside a shield our own
 * job can never be cancelled, so every `CancellationException` reachable there is necessarily
 * callee-minted and `ensureActive` cannot fire. Here there is no shield, so the caller's cancellation is
 * real and must still propagate — [ensureActive] is exactly the discriminator that lets it, while a
 * callee-minted one falls through. This is the remedy `Seam.sendTo`'s KDoc prescribes for callers that
 * cannot afford to trust the contract, and it is why #1824's lexical guard neither flags these sites nor
 * could: without a shield the two cases really are ambiguous.
 *
 * Shielding these sites instead would be the wrong trade — a caller that cancels `close()` would then be
 * unable to stop it — and it is also the shape #1824's guard rejects.
 */
private suspend fun closeBestEffort(conn: Connection) {
    try {
        conn.close()
    } catch (_: Throwable) {
        // Genuinely our own cancellation → rethrow. Anything else — including a CancellationException
        // the conn minted itself — is this conn's failure alone; whatever follows still happens.
        currentCoroutineContext().ensureActive()
    }
}

/**
 * ## When one link replaces another (#2474, #4572)
 *
 * Two links to one peer can be open at once: both ends dialled, or one end has lost a link that the other still
 * thinks is good. Both ends keep the same one ([LinkRank]). `docs/architecture/nw-send.md` has the rules below, and why.
 *
 * **The other one is drained, and not closed at once.** It is no longer in [links], which is where a send looks. It is
 * read until the far end's [MeshFrameType.Goodbye], and this end says its own as the last thing it writes there. Both
 * ends drain, whichever link each of them had first.
 *
 * **It is closed once both goodbyes are through and the far end has read all that was sent to it.** [drainOut] says
 * when it is cut instead.
 *
 * **What the app gets stays in order.** The peer wrote to the older link first, so newer links' frames wait until the app
 * has all that arrived on it. That goes for a link that was lost, too. [PeerArrivals] sees to it, and says what happens
 * when many frames wait.
 */
private class MeshSeam(
    override val selfId: PeerId,
    private val dispatcher: CoroutineContext,
    private val random: Random,
    policy: DeliveryPolicy,
    admission: LinkAdmission,
    // Role signal (peerMesh true, hubMesh false). When true, draining to an empty link set latches
    // Torn; when false, the seam sits at an empty link set (the hub pattern) until close().
    private val latchTornWhenDrained: Boolean,
    private val drainBound: Duration,
    private val orderingHoldCapacity: Int,
    private val onDisplacement: (MeshDisplacement) -> Unit,
    private val settings: LinkSettings,
    private val maxQueuedBytes: Int,
) : Mesh {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Where links that are over are closed. Not [scope], which ends with the seam. */
    private val closing = CoroutineScope(SupervisorJob() + dispatcher)

    // `links` is shared between `broadcast`/`sendTo` (caller threads) and each `readLoop`'s
    // teardown / per-link send-failure removal (dispatcher threads), and `addLink`. It is guarded
    // by `lock`: every read and mutation happens under the lock. A frame gets its place on a link under
    // it too, which suspends nobody. Links are set to work, waited for and closed outside it.
    private val lock = reentrantLock()
    private val links = mutableMapOf<PeerId, Link>()

    /** How many links have opened here so far, whoever they led to. Guarded by [lock]. */
    private var linksSoFar = 0L

    /** What waits to be sent to each peer. Its keys are those of [links], and it is guarded by [lock], as they are. */
    private val outboxes = mutableMapOf<PeerId, PeerOutbox>()

    /**
     * The rank of the link with which each peer was last let go. The next link to that peer goes on from its number. A peer that falls
     * out of here while a link to it is opening may need one more dial. Guarded by [lock].
     */
    private val lastLost = Recent<PeerId, LinkRank>(cap = 1_024)

    private val stalledPeers = StalledPeers(settings.stallBound, settings.time, scope)
    override val refused: StateFlow<Set<PeerId>> get() = stalledPeers.keptOut

    /**
     * The app's own policy, and then no peer that is kept out after a stall. Asked before this end's `Open`, so a far end that is
     * turned away never lists this one. A link that is past this when its peer stalls is refused by [refusalOf].
     */
    private val mayOpen = LinkAdmission { principal, peer ->
        admission.admit(principal, peer).also { letIn -> if (letIn) stalledPeers.refusalOf(peer)?.let { throw KeptOutException(it) } }
    }

    /**
     * The links that another has replaced. None of them is in [links]. Two to one peer are possible, so the key is the
     * link itself. It stays here until its reader is through with it. Guarded by [lock].
     */
    private val draining = mutableMapOf<Link, Drain>()

    /** A link that another has replaced. All but [job] is guarded by [lock]. */
    private class Drain(val arm: MeshDisplacement.Arm, val job: Job) {
        /** Null while the link is open. */
        var outcome: MeshDisplacement.Outcome? = null

        /** How many frames came on it since. */
        var frames: Int = 0
    }

    private val inbox = AppInbox(policy)

    /** For each peer, its links that still have something for the app or may get it, in order. Guarded by [lock]. */
    private val arrivals = mutableMapOf<PeerId, PeerArrivals<Link>>()

    /** Its others are the keys of [links]. Both change in one critical section, so neither can lag the other. */
    private val roster = RosterGate(
        selfId,
        whenEmpty = if (latchTornWhenDrained) EmptyRoster.Ends(CloseReason.RemoteRequested) else EmptyRoster.SaysNothing,
    )

    /**
     * [takeAll] still waits for a link. A peer that leaves meanwhile does not end a peer mesh, though nobody else is
     * there yet: another may be about to open. Guarded by [lock].
     */
    private var forming = false
    override val peers: StateFlow<Set<PeerId>> = roster.peers
    override val state: StateFlow<SeamState> = roster.state

    // Written with [roster], under [lock]: a link that comes or goes can change the least that the links claim.
    private val _capability = MutableStateFlow(leastOf(emptyList()))
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    private fun leastOf(live: Collection<Link>): TransportCapability = TransportCapability(
        roles = emptySet(),
        availability = FabricAvailability.Unknown("no live path observer on this fabric"),
        encrypted = live.map { it.conn.traits.encrypted }.least(none = "there is no link"),
        confirmsFlush = live.map { it.conn.traits.flush.claim }.least(none = "there is no link"),
        watchesPath = Claim.No("a mesh does not follow its links' paths"),
        reach = Reach.DIRECT,
        features = LinkFeatures.of { feature ->
            if (live.isNotEmpty() && live.all { feature in it.conn.traits.native }) FeatureSupport.Native else FeatureSupport.Shared
        },
    )

    /** [close] was called. A peer mesh that lost its last peer is [SeamState.Torn] without it. */
    private val closedHere = atomic(false)

    /**
     * The **tightest** ceiling across the live links, since one payload goes to all of them
     * verbatim — a frame that overflows any single link is over budget for this seam (#2047).
     *
     * Links that cannot name a ceiling are skipped rather than collapsing the answer to `null`:
     * `null` means "unknown", so a mesh of one bounded and one unknown link is still bounded by
     * what it does know. An empty (or wholly unknown) link set reports `null` — there is nothing to
     * be bounded by yet, and a mesh's link set grows.
     *
     * So this value **tightens over a mesh's life**: a hub with no links yet, or a peer-mesh still
     * `Weaving`, reports "unknown", and the number appears — and may shrink again — as links
     * attach. Read it per send rather than caching it at construction.
     *
     * It is the tightest link ceiling **less [MeshWire.TYPE_BYTES]** (#2474): the self-describing
     * body spends one byte of every frame on its type, and that byte is taken out of the caller's
     * budget rather than added to the wire — which is why it is reported as `reservedBytes` on a
     * refusal and not hidden. Floored at zero, so a pathological one-byte link reports `0` rather
     * than a negative budget.
     */
    override val maxPayloadBytes: Int?
        get() = lock.withLock {
            links.values.mapNotNull { it.conn.traits.sends.bytesOrNull }.minOrNull()
                ?.let { (it - MeshWire.TYPE_BYTES).coerceAtLeast(0) }
        }

    private val tally = ArrivalTally<Link>(peers)

    // A link that has been replaced still brings the rest of what the peer wrote there. Wholly under [lock], which a caller may
    // hold already: `peers` is published under it, and a collector can run in place.
    override fun arrivedFrom(peer: PeerId): Long? = lock.withLock {
        tally.read(peer) { (draining.keys.filter { it.remoteId == peer } + listOfNotNull(links[peer])).associateWith { it.arrived } }
    }

    // Host-verified principals of currently-linked peers (PrincipalRoster). Updated ONLY under
    // `lock`, in the same critical sections that mutate `links`, so it can never desync from the
    // live link set.
    private val _attestedPrincipals = MutableStateFlow<Map<PeerId, Principal>>(emptyMap())
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>> = _attestedPrincipals.asStateFlow()

    override val incoming: Flow<Swatch> = inbox.incoming

    private val closedMessage get() = "MeshSeam for $selfId is closed"

    /**
     * Take the links that this seam starts with. Each is read, and its far end answered, as soon as it opens. An end that
     * waited for the last link first would leave the far ends of the others without an answer, and one that sends at once
     * takes ten seconds of that for a peer that has stopped.
     *
     * Returns when every link has opened or failed. It throws, with every link cut, if none has opened and one failed, if
     * [admission] threw something that is not a link's failure, and if the caller is cancelled.
     */
    suspend fun takeAll(connections: List<Connection>, onLinkNotOpened: (Connection, Exception) -> Unit) {
        if (connections.isEmpty()) return
        lock.withLock { forming = true }
        try {
            val outcomes = coroutineScope {
                // Undispatched, so that each greeting has its link in hand before a cancellation can skip it (#2711).
                connections.map { conn ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            Result.success(take(conn))
                        } catch (_: LinkRejectedException) {
                            Result.success(null)
                        } catch (failure: HelloFormatException) {
                            Result.failure(failure.also { onLinkNotOpened(conn, it) })
                        } catch (failure: LinkNotOpenedException) {
                            Result.failure(failure.also { onLinkNotOpened(conn, it) })
                        }
                    }
                }.awaitAll()
            }
            val opened = outcomes.any { it.getOrNull() is AddedLink.Live || it.getOrNull() is AddedLink.Duplicate }
            if (!opened) outcomes.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
            // Whoever asked for peers and has none left would wait on a live, empty seam for ever.
            val alone = lock.withLock { forming = false; links.isEmpty() }
            if (alone && latchTornWhenDrained && !endIfOver(if (opened) CloseReason.RemoteRequested else CloseReason.Unreachable)) {
                scope.launch { endIfTheAppHasStopped() }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val wakes = Wakeups()
                tearDown(CloseReason.Error(failure), wakes).also { wakes.run() }?.forEach { conn ->
                    try {
                        conn.abort()
                    } catch (_: Throwable) {
                        // One that refuses to go must not keep the others, nor hide the failure.
                    }
                }
            }
            throw failure
        }
    }

    override suspend fun addLink(conn: Connection, redialOf: PeerId?): AddedLink = take(conn, redialOf)

    /**
     * What this end knew as it wrote its `Open` on a link to one peer.
     *
     * @property lost the rank of the link with which it had let that peer go last. It is compared by identity.
     */
    private class AsOpenWasWritten(val standing: LinkStanding, val lost: LinkRank?)

    /** [redialOf] is a peer whose link is in doubt, though it is listed. */
    private fun standingWith(peer: PeerId, redialOf: PeerId?): AsOpenWasWritten = lock.withLock {
        val live = links[peer]?.rank
        val lost = lastLost[peer]
        AsOpenWasWritten(LinkStanding(live?.number ?: lost?.numberOnceLost ?: 0, trustsNoLink = live == null || peer == redialOf), lost)
    }

    /** Greet [conn] and make it this seam's. */
    private suspend fun take(conn: Connection, redialOf: PeerId? = null): AddedLink {
        var unowned: Connection? = conn
        try {
            if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
            // The greeting cuts the link on every way out without one. From then on this guard has it, until a refusal
            // or the seam does.
            unowned = null
            val openAtTheStart = lock.withLock { linksSoFar }
            var written: AsOpenWasWritten? = null
            val link = try {
                openLink(conn, selfId, settings, mayOpen, dispatcher, random, scope) { peer ->
                    standingWith(peer, redialOf).also { written = it }.standing
                }
            } catch (_: HelloSelfConnectionException) {
                return AddedLink.Itself
            } catch (keptOut: KeptOutException) {
                return keptOut.answer
            }
            unowned = link.conn
            val outcome = admitOrReject(link, lostBefore = written?.lost)
            if (outcome is Admission.Refused) return outcome.answer // the guard closes the unadopted wrapper.
            unowned = null // Both a live winner and a registered drain are seam-owned now.
            if (link.farTrustsNoLink) doubtOlderLinks(link.remoteId, openAtTheStart)

            // No caller suspension after adoption: an accept-pump timeout during that wait would
            // close the adopted conn. If the seam closes before this starts, its teardown already owns every registered conn.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                when (outcome) {
                    is Admission.First -> scope.launch { write(link.remoteId, outcome.outbox) }
                    is Admission.Replaced -> outcome.drain.job.start()
                    is Admission.Kept -> outcome.drain.job.start()
                    is Admission.Refused -> error("Refused link cannot be adopted")
                }
                readLoop(link)
            }
            return if (outcome is Admission.Kept) AddedLink.Duplicate(link.remoteId) else AddedLink.Live(link.remoteId)
        } finally {
            unowned?.let { abandoned ->
                withContext(NonCancellable) {
                    try {
                        abandoned.close()
                    } catch (_: Throwable) {
                        // Best-effort cleanup must preserve the admission failure or cancellation.
                    }
                }
            }
        }
    }

    /** What [admitOrReject] decided — see its KDoc. */
    private sealed interface Admission {
        /** First link to this peer; it is installed and live. [outbox] is the peer's, and has no writer yet. */
        class First(val outbox: PeerOutbox) : Admission

        /** The incoming link won. [drain] is that of the link it replaced. */
        class Replaced(val drain: Drain) : Admission

        /** The incoming link lost to the live one. [drain] is its own. */
        class Kept(val drain: Drain) : Admission

        /** The seam is [SeamState.Torn], or the link is from before the peer was last let go. It is not admitted at all. */
        class Refused(val answer: AddedLink) : Admission
    }

    /**
     * Install [link] under the lock if it wins dedup, and register the loser as **draining** rather
     * than dropping it (#2474). The link's place among the peer's [arrivals] is settled in the same step, so no frame of
     * the winner can come before it. The caller has only to start the drain's job, outside the lock.
     *
     * Whichever link wins, the roster names its principal, **whatever principal the other carried**,
     * and the winner may carry none. Nothing here checks that the two links were authenticated as the same
     * principal: the mesh trusts its authenticator's mapping of an id to a link, so a second attested
     * principal that announces a live peer's id can take it over (#3790). The binding is the
     * [LinkAdmission]'s to make, before this lottery; see [Mesh].
     *
     * @param lostBefore as [AsOpenWasWritten.lost].
     */
    private fun admitOrReject(link: Link, lostBefore: LinkRank?): Admission = lock.withLock {
        if (state.value is SeamState.Torn) return@withLock Admission.Refused(AddedLink.SeamOver)
        val existing = links[link.remoteId]
        if (existing == null) refusalOf(link, lostBefore)?.let { return@withLock Admission.Refused(it) }
        link.place = ++linksSoFar
        when {
            existing == null -> {
                links[link.remoteId] = link
                arrivalsOf(link.remoteId).joinLast(link)
                val outbox = PeerOutbox(maxQueuedBytes).also { outboxes[link.remoteId] = it }
                publishRosters()
                Admission.First(outbox)
            }
            // Displacement keeps the peer set identical but may change the peer's attestation —
            // including to NONE, and that is deliberate (#2357). The displaced conn is closed, so
            // after this there is exactly one live link for the id; the roster is derived from that
            // link and must describe IT. Having the survivor inherit the loser's principal was tried
            // and reverted: it keeps the entry alive at the price of asserting a verification for a
            // connection the host verified as nothing, while routing follows the survivor — a
            // fail-open for any consumer that gates a send on the roster.
            //
            // Refusing the displacement instead is not available here. The tiebreak is a pure
            // function of what both ends said on the links precisely so both ends derive the same survivor with no
            // coordination; a veto on local attestation would have each end keep a different link
            // and close the one its peer kept, which is the half-open failure the rule exists
            // to prevent, in both directions at once. So an unattested link CAN still take an
            // attested peer's id here, and the defence is deployment policy — unlike `RoomAuthorizer`,
            // `LinkAdmission` receives the principal and runs BEFORE this lottery. `RoomHubSeam`
            // refuses in code instead, because it holds both links live and can.
            link.rank > existing.rank -> {
                links[link.remoteId] = link
                arrivalsOf(link.remoteId).joinLast(link)
                publishRosters()
                Admission.Replaced(drain(existing, MeshDisplacement.Arm.Replace))
            }
            else -> {
                arrivalsOf(link.remoteId).joinBefore(existing, link) { it.rank > link.rank }
                Admission.Kept(drain(link, MeshDisplacement.Arm.Keep))
            }
        }
    }

    /**
     * Why [link] is not taken although it opened and its peer is not listed, or `null`. MUST be called with [lock] held.
     *
     *  - **The peer has stalled while the link opened,** and is kept out.
     *  - **The peer was let go while the link opened, and the lost link outranks it.** The far end may not have noticed, and would
     *    keep the lost one. A link on which this end has already said that it lost the other is never compared with that: it outranks it,
     *    unless the lost one had a number that no honest end names, and that may not keep the peer out.
     */
    private fun refusalOf(link: Link, lostBefore: LinkRank?): AddedLink? = stalledPeers.refusalOf(link.remoteId)
        ?: lastLost[link.remoteId]?.takeIf { it !== lostBefore && link.rank <= it }?.let { AddedLink.Stale(link.remoteId) }

    /** MUST be called with [lock] held. */
    private fun arrivalsOf(peer: PeerId): PeerArrivals<Link> = arrivals.getOrPut(peer) {
        PeerArrivals(
            peer, orderingHoldCapacity, extraEvery = settings.stallBound / EXTRAS_PER_STALL_BOUND, inbox, scope,
            onFull = { held -> onDisplacement(MeshDisplacement.OrderingHoldOverflowed(peer, held, orderingHoldCapacity)) },
            onRefused = { link -> letGo(link, loss = null) },
            onEmpty = {
                lock.withLock { if (arrivals[peer]?.isEmpty == true) arrivals.remove(peer) }
                if (latchTornWhenDrained) endIfOver(CloseReason.RemoteRequested)
            },
        )
    }

    /** Registers [link] as replaced. Its job is not started. MUST be called with [lock] held. */
    private fun drain(link: Link, arm: MeshDisplacement.Arm): Drain =
        Drain(arm, scope.launch(start = CoroutineStart.LAZY) { drainOut(link) }).also { draining[link] = it }

    /**
     * [peer] has said on a new link that it has no link to this end that it trusts. So those that drain here are likely dead, and all they
     * do is hold back the newer one. The far end has [drainBound] to show a report on each, and after that the full stall bound again.
     *
     * That goes for the links that were open here before the new one began to greet, the first [openAtTheStart] of them. One that opened
     * since may not have been open at the far end as it said so: two first links that cross are both healthy.
     */
    private fun doubtOlderLinks(peer: PeerId, openAtTheStart: Long) {
        val doubted = lock.withLock {
            draining.filter { (link, drain) -> link.remoteId == peer && link.place <= openAtTheStart && drain.outcome == null }.keys
        }
        doubted.forEach { it.doubt(drainBound) }
    }

    /**
     * Republish [peers], [capability] and [attestedPrincipals] from the live link map. MUST be called with
     * [lock] held, in the same critical section as the link mutation, so the published rosters
     * can never desync from [links].
     */
    private fun publishRosters() {
        roster.update { links.keys.toSet() }
        publishClaims()
    }

    /** What is said of the live links beside who is there. Under [lock], as [publishRosters]. */
    private fun publishClaims() {
        _capability.value = leastOf(links.values)
        _attestedPrincipals.value = buildRoster()
    }

    // Both sends pre-check the live link's own ceiling (#2069), and the writer checks again when the frame's turn comes, since another
    // link may be live by then. Without that an oversize frame would fail at the link and cost a healthy peer its place.
    //
    // Per link, not against `maxPayloadBytes`: that aggregate is the live minimum and can tighten
    // between a caller's read and this write, and it would refuse a payload the addressed link can
    // carry perfectly well. See `Connection.oversizeOrNull`.

    override suspend fun broadcast(payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
        val bytes = MeshWire.encodeData(payload)
        val wakes = Wakeups()
        // Every queue is offered the frame in one step, before this waits for any of them.
        val offered = lock.withLock {
            links.mapNotNull { (peer, link) ->
                // Best-effort by contract, and per link: a link too tight for this payload is skipped,
                // while the links that can carry it still get it.
                if (link.oversizeOrNull(payload.size) != null) return@mapNotNull null
                outboxes.getValue(peer).let { outbox -> outbox to PeerOutbox.Frame(bytes).also { outbox.offer(it, wakes) } }
            }
        }
        wakes.run()
        try {
            offered.forEach { (_, frame) -> frame.queued.await() }
        } catch (cancelled: CancellationException) {
            val left = Wakeups()
            lock.withLock { offered.forEach { (outbox, frame) -> outbox.withdrawIfWaiting(frame, left) } }
            left.run()
            throw cancelled
        }
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
        // Ahead of the `links` lookup on purpose: `links` holds remotes only, so without this a
        // self-send fell out as PeerNotConnected — false, since `peers` names selfId (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        val frame = PeerOutbox.Frame(MeshWire.encodeData(payload))
        val wakes = Wakeups()
        val outbox = lock.withLock {
            val link = links[peer] ?: throw PeerNotConnected(peer)
            link.oversizeOrNull(payload.size)?.let { throw it }
            outboxes.getValue(peer).also { it.offer(frame, wakes) }
        }
        wakes.run()
        val fate = try {
            frame.fate.await()
        } catch (cancelled: CancellationException) {
            val left = Wakeups()
            val given = lock.withLock { outbox.withdraw(frame, left) }
            left.run()
            given?.withdraw()
            throw cancelled
        }
        when (fate) {
            PeerOutbox.Fate.Sent -> return
            is PeerOutbox.Fate.TooLarge -> throw fate.refusal
            PeerOutbox.Fate.Lost -> {
                // Not `state`: losing the last peer tears a peer mesh, and that is still news about the peer (#2448).
                if (closedHere.value) throw SeamTorn(closedMessage)
                throw PeerNotConnected(peer)
            }
        }
    }

    /**
     * [peer]'s one writer, for as long as [outbox] lasts. It takes a frame, puts it on the link that is live by then, and waits until that link is
     * through with it. So the frames keep their order when a link is replaced.
     *
     * **Choosing the link and putting the frame on it are one step under [lock].** So this end's goodbye, which [drainOut] puts on
     * the link after it was replaced, is always behind the frame.
     */
    private suspend fun write(peer: PeerId, outbox: PeerOutbox) {
        while (true) {
            val wakes = Wakeups()
            var link: Link? = null
            val given = lock.withLock {
                if (outbox.isOver) return
                val frame = outbox.next(wakes) ?: return@withLock null
                val live = links.getValue(peer)
                link = live
                val refusal = live.oversizeOrNull(frame.bytes.size - MeshWire.TYPE_BYTES)
                if (refusal == null) live.give(frame.bytes).also { frame.given = it } else null.also { outbox.finish(PeerOutbox.Fate.TooLarge(refusal), wakes) }
            }
            wakes.run()
            val on = link
            when {
                on == null -> outbox.awaitWork()
                given != null -> {
                    given.start()
                    settle(peer, outbox, on, given.await())
                }
            }
        }
    }

    /** [link] is through with the frame that [outbox] had in hand. */
    private fun settle(peer: PeerId, outbox: PeerOutbox, link: Link, handover: Handover) {
        if (handover is Handover.Failed) losePeerFor(link, handover.why)
        val wakes = Wakeups()
        lock.withLock {
            when {
                handover is Handover.Failed && !handover.mayHaveArrived && links[peer] !== link -> outbox.again(wakes)
                else -> outbox.finish(if (handover is Handover.Failed) PeerOutbox.Fate.Lost else PeerOutbox.Fate.Sent, wakes)
            }
        }
        wakes.run()
    }

    /**
     * [link] did not take a frame because of [why], so its peer goes, if no other link is live by now. Even where the far end left in good
     * order: a peer that stayed listed until the app has read its last frames would lose, unseen, all that is queued for it. What it sent
     * still reaches the app ([PeerArrivals]).
     */
    private fun losePeerFor(link: Link, why: Throwable) = letGo(link, (why as? PacedLinkException)?.loss)

    override suspend fun close(reason: CloseReason) {
        // Snapshot the connections to close under the lock; perform the suspending closes outside it.
        // Per-conn best-effort (see [closeBestEffort]): one wedged or timing-out peer must not strand
        // the rest of the roster half-open, and the roster is unbounded on a hub (#1834).
        val wakes = Wakeups()
        val toClose = tearDown(reason, wakes) ?: return
        // After `Torn`, so a sendTo that says the seam is closed never says it of one that reads as live (#3048),
        // and before any waiting send is told.
        closedHere.value = true
        wakes.run()
        toClose.forEach { conn -> closeBestEffort(conn) }
    }

    /**
     * One link's reader, from when it is taken until the app has the last frame that arrived on it. A link that is lost
     * or cut is read to its end as well. Only then may a newer link's frames follow ([PeerArrivals.leave]).
     */
    private suspend fun readLoop(link: Link) {
        val peer = lock.withLock { arrivals[link.remoteId] } ?: return // The seam has ended.
        // The loop itself would not notice a lost link while the app is not collecting.
        val watching = scope.launch {
            letGo(link, link.awaitLost())
            endDrain(link, MeshDisplacement.Outcome.LinkLoss)
        }
        var loss: LinkLoss? = null
        try {
            // Leave the admitting caller's stack before buffered frames can invoke synchronous callbacks and extend its
            // timeout. Within this guard, so that a cancellation here still disposes of the link.
            yield()
            link.conn.incoming.collect { bytes ->
                if (state.value is SeamState.Torn) return@collect
                // A frame this build cannot read is a fault of this link and nothing else: it ends this loop.
                when (MeshWire.decode(bytes)) {
                    MeshWireFrame.Data -> {
                        lock.withLock { draining[link]?.let { it.frames++ } }
                        peer.take(link, bytes)
                    }
                    MeshWireFrame.Goodbye -> {
                        // It comes behind all that the far end wrote here. Whatever this end still writes is read there.
                        peer.leave(link)
                        link.farGoodbye.complete(Unit)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            // Connection errored, or sent a frame this build refuses — treat as remote disconnect.
            loss = (failure as? PacedLinkException)?.loss
        } finally {
            watching.cancel()
            // Before the peer goes, so that [letGo] sees whether anything is left of what it sent.
            peer.leave(link)
            letGo(link, loss)
            endDrain(link, if (link.farGoodbye.isCompleted) MeshDisplacement.Outcome.Goodbye else MeshDisplacement.Outcome.LinkLoss)
            val drained = lock.withLock { draining.remove(link) }
            drained?.outcome?.let { onDisplacement(MeshDisplacement.Drained(link.remoteId, drained.arm, it, drained.frames)) }
        }
    }

    // ── a link that another has replaced ────────────────────────────────────────

    /**
     * Say goodbye on [link], wait for what is still under way there, and end it.
     *
     *  1. **While a frame of ours is unreported, or the far end is in the middle of one, or has sent what our app has still
     *     to read,** the link stays. Its own clock lets it go if nothing moves for the stall bound, and that ends the drain as
     *     a lost link. Our goodbye does not count: on a dead link it would hold the peer's new one back for all that time.
     *     Where the far end has said since that it trusts no link to this end, that clock has only [drainBound] left ([doubtOlderLinks]).
     *  2. **Then the far end has [drainBound] to say goodbye.** Whole frames that go on coming do not extend that: they say
     *     that the far end has not heard of the other link, and the end of this one is what tells it.
     *  3. **After [DRAIN_LIMIT] in all** it is cut whatever goes on.
     *
     * A link with both goodbyes through waits in step 1 too, since a close may drop what is still on its way.
     */
    private suspend fun drainOut(link: Link) {
        // In its place behind the frame that [write] may have here. The wait has its own coroutine, since a transport that is stuck
        // may never take it.
        val given = lock.withLock { link.give(MeshWire.encodeGoodbye(), last = true) }
        given.start()
        val goodbye = scope.launch {
            if (given.await() is Handover.Failed) endDrain(link, MeshDisplacement.Outcome.LinkLoss)
        }
        withTimeoutOrNull(DRAIN_LIMIT) {
            link.awaitQuiet()
            withTimeoutOrNull(drainBound) {
                link.farGoodbye.await()
                goodbye.join()
            }
            // A frame that has begun meanwhile is let through.
            link.awaitQuiet()
        }
        val outcome = when {
            link.farGoodbye.isCompleted && goodbye.isCompleted -> MeshDisplacement.Outcome.Goodbye
            link.isLost -> MeshDisplacement.Outcome.LinkLoss
            else -> MeshDisplacement.Outcome.Bound
        }
        endDrain(link, outcome)
    }

    /**
     * [link], which another has replaced, is over: close it, or cut it at [MeshDisplacement.Outcome.Bound], where the far end may
     * have stopped reading. The first call counts. Its reader goes on, and tells of the drain once it is through.
     */
    private fun endDrain(link: Link, outcome: MeshDisplacement.Outcome) {
        val drain = lock.withLock { draining[link]?.takeIf { it.outcome == null }?.also { it.outcome = outcome } } ?: return
        closing.launch(start = CoroutineStart.UNDISPATCHED) { end(link, cut = outcome == MeshDisplacement.Outcome.Bound) }
        drain.job.cancel()
    }

    /**
     * End the seam, once. The first caller gets the connections to close, and every later one gets `null`.
     *
     * All of it is under [lock], so an [admitOrReject] or a [letGo] comes before it or finds the seam torn. The
     * closes suspend, so they are the caller's, outside the lock.
     *
     * @param wakes gets every send that waits. Whoever calls runs it.
     * @param onlyIf is asked under [lock]. If it says no, nothing happens.
     */
    private fun tearDown(reason: CloseReason, wakes: Wakeups, onlyIf: () -> Boolean = { true }): List<Connection>? {
        val held = lock.withLock {
            if (state.value is SeamState.Torn || !onlyIf()) return null
            letGoLocked(wakes).also { roster.tear(reason) }
        }
        stopReading()
        return held
    }

    // ── a peer mesh whose last peer has left in good order (#4572) ──────────────

    /** Whether something that a peer sent has still to go to the app. MUST be called with [lock] held. */
    private fun someIsLeftToRead(): Boolean = arrivals.values.any { !it.isEmpty }

    /** End a peer mesh that has nobody left, and nothing left to read. Returns whether it has ended, now or before. */
    private fun endIfOver(reason: CloseReason): Boolean {
        // Nobody is there, so no send waits.
        tearDown(reason, Wakeups()) { !forming && links.isEmpty() && !someIsLeftToRead() }?.let(::closeAll)
        return state.value is SeamState.Torn
    }

    /**
     * The last peer has left, and the app has still to read what it sent. [endIfOver] ends the seam behind the last frame. An app that
     * has stopped would never get there, so the seam ends as well once frames wait and it has taken none for the stall bound. That is
     * [LinkSeam]'s rule for a link of two. Counted in slices, so that a device that slept does not wake up to a seam that ends at once.
     */
    private suspend fun endIfTheAppHasStopped() {
        var still = 0
        while (still < APP_SLICES) {
            val mark = inbox.deliveredSoFar
            delay(settings.stallBound / APP_SLICES)
            if (lock.withLock { links.isNotEmpty() }) return
            still = if (inbox.appGoesOnSince(mark)) 0 else still + 1
        }
        val reason = "every peer has left, and the app took none of their last frames for ${settings.stallBound}"
        tearDown(CloseReason.Error(IllegalStateException(reason)), Wakeups()) { links.isEmpty() }?.let(::closeAll)
    }

    /** Nobody waits for it. */
    private fun closeAll(connections: List<Connection>) = connections.forEach { closing.launch { closeBestEffort(it) } }

    /** Every connection this seam still has, with its books cleared. MUST be called with [lock] held. */
    private fun letGoLocked(wakes: Wakeups): List<Connection> {
        // The draining links too (#2474). They are not in [links], and their read loops are about to be cancelled, so
        // nothing else would close them.
        val held = links.values.map { it.conn } + draining.filterValues { it.outcome == null }.keys.map { it.conn }
        links.clear()
        outboxes.values.forEach { it.end(wakes) }
        outboxes.clear()
        draining.clear()
        arrivals.clear()
        publishClaims()
        return held
    }

    /** Cancels every [readLoop]. Its `finally` calls [letGo], which finds no link. The seam has ended by now. */
    private fun stopReading() {
        inbox.close()
        scope.cancel()
        // After `Torn`, so that whoever sees a peer leave [refused] can tell an end from a peer that may come back.
        stalledPeers.clear()
    }

    /**
     * [link] is over: take its peer off the live links and close it. Nothing happens if another link has replaced it by
     * now, since a read loop that ends late must not cost the peer its new link.
     *
     * In a peer mesh that can end the seam. [roster] decides it as the last peer goes, under [lock], so no link can be
     * admitted in between. If the app has still to read what a peer sent, the seam ends after that ([endIfOver]). Only what the last
     * peer sent on the visit on which it was lost does not count. The reason that the seam gives is the same with and without the wait.
     *
     * Nobody waits for the close. The far end may be the one that does not answer it.
     *
     * @param loss what the link itself found wrong. After all but a send that failed it is cut and not closed.
     */
    private fun letGo(link: Link, loss: LinkLoss?) {
        var ended = false
        var endsLater = false
        val wakes = Wakeups()
        val held = lock.withLock {
            if (links[link.remoteId] !== link) return
            links.remove(link.remoteId)
            outboxes.remove(link.remoteId)?.end(wakes)
            lastLost[link.remoteId] = link.rank
            // Before the roster too, so that a redial which that sets off is already turned away.
            if (loss == LinkLoss.Stalled) stalledPeers.add(link.remoteId, link.wasGoodFor, wakes)
            // Before the roster, so that whoever is told of `Torn` finds nobody's principal.
            publishClaims()
            if (loss == null) arrivals[link.remoteId]?.oweWhatIsInLine()
            // What this peer had sent before it was lost is waited for only if it had left in good order in between.
            val goesOn = forming || arrivals.any { (peer, its) -> if (peer == link.remoteId) its.owes else !its.isEmpty }
            endsLater = goesOn && latchTornWhenDrained && !forming && links.isEmpty()
            val whenEmpty = if (goesOn) EmptyRoster.SaysNothing else roster.whenEmpty
            ended = roster.update(whenEmpty) { it - link.remoteId } == RosterUpdate.ENDED
            if (ended) letGoLocked(wakes) else emptyList()
        }
        if (ended) stopReading()
        if (endsLater) scope.launch { endIfTheAppHasStopped() }
        closing.launch { end(link, cut = loss?.needsCut == true) }
        closeAll(held)
        wakes.run()
    }

    /** The last of [link], for a coroutine on [closing]. [cut] is for a far end that a close could wait for. */
    private suspend fun end(link: Link, cut: Boolean) {
        try {
            if (cut) link.conn.abort() else link.conn.close()
        } catch (_: Throwable) {
            // The link is over either way, and nothing follows.
        }
    }

    /** Attested principals of the live links. MUST be called with [lock] held (reads [links]). */
    private fun buildRoster(): Map<PeerId, Principal> =
        buildMap {
            links.values.forEach { link -> link.principal?.let { put(link.remoteId, it) } }
        }

    /**
     * Wait until every queue has passed the frames that it holds now, and then until each link's transport says that a close
     * cannot throw them away. A peer that goes meanwhile does not count against the answer: it took its frames with it, and a close does not.
     * So with nobody there it is [FlushOutcome.Drained]. Once the seam is torn it is [FlushOutcome.Failed].
     */
    override suspend fun flush(timeout: Duration): FlushOutcome = flushBelow(timeout) {
        val wakes = Wakeups()
        val barriers = lock.withLock { outboxes.values.map { it.barrier(wakes) } }
        wakes.run()
        barriers.awaitAll()
        val held = lock.withLock { links.values + draining.filterValues { it.outcome == null }.keys }
        leastCertain(held.map { link -> { flushed(link) } }) ?: FlushOutcome.Drained
    }

    /** What [link]'s transport says. One that ended meanwhile is no longer this seam's to close. */
    private suspend fun flushed(link: Link): FlushOutcome {
        val answer = link.conn.flush(Duration.INFINITE)
        val isOver = lock.withLock { links[link.remoteId] !== link && draining[link]?.takeIf { it.outcome == null } == null }
        return if (isOver) FlushOutcome.Drained else answer
    }
}
