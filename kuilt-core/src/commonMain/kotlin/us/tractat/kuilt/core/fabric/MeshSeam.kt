@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import kotlinx.coroutines.sync.withLock as withMutex
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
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
import us.tractat.kuilt.core.internal.least
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
 * **A broadcast goes to every link at once**, and returns once each has taken the frame or been dropped. On
 * one link, frames leave in the order of the calls. A link whose far end shows no sign of reading is dropped, as one
 * whose send fails is: see [DEFAULT_MESH_STALL_BOUND].
 *
 * **[sendTo] throws [PeerNotConnected] when its link fails or is dropped under the frame.** The peer may have had
 * the frame all the same: a link can fail after the last byte has gone. When a duplicate link had already replaced
 * the one that failed, the peer is still in [peers], and sending again will use the new link.
 *
 * **Cancelling a broadcast drops nobody**, and the caller leaves at once. The links that had taken the frame keep
 * it. Where it was still waiting for its turn it is withdrawn, so that peer never gets it. Where its first bytes had
 * gone to the transport, the link finishes it.
 */
public interface Mesh : Seam, PrincipalRoster {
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
     * **It can also return normally without taking the link.** Three links are cut or closed so, and none is a fault:
     * one that leads back to this very peer, one that was still opening when the seam ended, and one from before this
     * mesh let its peer go. The last had said its count too early to outrank the dead link at the far end, and the
     * peer's next dial says the new one. [peers] says who is there.
     *
     * @throws LinkRejectedException if the mesh's [LinkAdmission] policy rejects the link — a
     *   non-fatal per-link signal; the seam and all other links stay intact.
     * @throws LinkNotOpenedException if the far end says a good Hello and the link does not open all the same: the far
     *   end does not let this one in, for example.
     * @throws HelloFormatException if the far end says no Hello within 10 s, or a bad one.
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
     */
    public suspend fun addLink(conn: Connection)
}

/** One link of a mesh. Only a [FormedLink] that agreed on [Replaceable] can be one, since a mesh has to rank its links. */
private class Link(formed: FormedLink, replaceable: BothEnds) {
    val remoteId: PeerId = formed.remoteId
    val conn: Connection = formed.connection
    val principal: Principal? = formed.principal
    val lost: Deferred<LinkLoss> = formed.lost
    val rank: LinkRank

    /** This end's drop count when the link opened. */
    val ownDrops: Long

    init {
        val mine = Replaceable.settings.read(replaceable.mine)
        ownDrops = mine.drops
        rank = LinkRank.of(mine, Replaceable.settings.read(replaceable.theirs))
    }
}

/**
 * Build a fully-connected N-peer mesh [Seam] from a set of raw point-to-point connections.
 *
 * Each [Connection] in [connections] is greeted ([FormedLink.greet]) to learn the remote [PeerId]. Both ends of a
 * link greet at once, all links are greeted at once, and this function waits until every greeting is done. A far end
 * must be able to agree on [Paced] and [Replaceable], and an older kuilt that cannot is turned away.
 *
 * **Links that do not open:** once a far end has said a good Hello, whatever goes wrong costs that link alone. The mesh
 * is built from the others, and [LinkNotOpenedException] is thrown only if none is left. A far end that says no Hello
 * within 10 s, or a bad one, may be no kuilt at all. That fails the whole call with a [HelloFormatException] and cuts
 * every link.
 *
 * **Dedup (cross-node agreement):** if two connections resolve the same remote id (duplicate links from
 * a simultaneous dial, or a peer that dials again while its old link looks alive), both ends keep the
 * same one, by what the two ends said on each link. The link on which they had let more peers go is the
 * later one and wins. At a tie the smaller nonce does. `docs/architecture/nw-rejoin.md` has the rule.
 *
 * The loser is **drained, not closed** (#2485): it keeps a read loop, is sent one in-band goodbye, and
 * is disposed of only once the remote's goodbye comes back — so the frames a remote that deduped first
 * had already written are still delivered, ahead of the surviving link's, rather than dying at a close.
 * This is the same treatment [Mesh.addLink] gives a later duplicate; passing duplicate connections here
 * is supported, not merely tolerated.
 *
 * **Per-link failure:** if a link's remote peer disconnects or errors, that peer is removed from
 * [Seam.peers] and the mesh continues operating. The seam remains [SeamState.Woven] until
 * [Seam.close] is called.
 *
 * **Dynamic join:** admit a link that arrives later via [Mesh.addLink].
 *
 * @param memory This peer's id, and what it remembers from one session to the next. **Keep one for as long as you
 *   dial**, and pass the same one each time. With a new one for each dial, a hub that has not noticed the old link's
 *   death can keep the dead one and turn you away. See [LinkMemory].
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
 * @param drainBound how long a deduplicated loser is drained before the seam gives up on the
 *   remote's goodbye and disposes of the link anyway (#2474). A **zombie-link backstop**, never the
 *   mechanism: the healthy path terminates in-band on the goodbye, milliseconds after the swap, with
 *   no timer involved. Production default [DEFAULT_MESH_DRAIN_BOUND]; tests inject a small value and
 *   drive it with `advanceTimeBy`. Runs on [dispatcher], so it advances under virtual time.
 * @param orderingHoldCapacity how many live-link frames a peer's receiver ordering hold buffers
 *   before it releases early and accepts the reorder (#2474). Bounded, never unbounded;
 *   backpressuring instead would stall staging on a release only the drained link can perform.
 *   Production default [DEFAULT_MESH_ORDERING_HOLD_CAPACITY].
 * @param onDisplacement raised when a displaced link finishes draining, and when a peer's ordering
 *   hold overflows. `kuilt-core` is logger-free, so this is how those surface to a consumer's own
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
    replaceWith = ReplaceWith("hubMesh(memory, connections, dispatcher, random, policy, admission)"),
    level = DeprecationLevel.WARNING,
)
public suspend fun meshSeam(
    memory: LinkMemory,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    onDisplacement: (MeshDisplacement) -> Unit = {},
): Mesh = buildMesh(
    memory, connections, dispatcher, random, policy, admission,
    latchTornWhenDrained = false, drainBound, orderingHoldCapacity, onDisplacement, DEFAULT_MESH_STALL_BOUND,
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
 * @param stallBound how long a peer may show no sign of reading before the mesh lets it go. See [DEFAULT_MESH_STALL_BOUND].
 */
public suspend fun peerMesh(
    memory: LinkMemory,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    onDisplacement: (MeshDisplacement) -> Unit = {},
    @IntroducedAt("0.7.10") stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
): Mesh = buildMesh(
    memory, connections, dispatcher, random, policy, admission,
    latchTornWhenDrained = true, drainBound, orderingHoldCapacity, onDisplacement, stallBound,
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
 */
public suspend fun hubMesh(
    memory: LinkMemory,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    onDisplacement: (MeshDisplacement) -> Unit = {},
    @IntroducedAt("0.7.10") stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
): Mesh = buildMesh(
    memory, connections, dispatcher, random, policy, admission,
    latchTornWhenDrained = false, drainBound, orderingHoldCapacity, onDisplacement, stallBound,
)

/**
 * How long a deduplicated loser is drained before the seam gives up on the remote's goodbye (#2474).
 *
 * A **zombie-link backstop**, not the mechanism: a healthy drain terminates in-band on the goodbye,
 * milliseconds after the swap, with no timer involved. Two seconds because the drain holds two things
 * open while it runs — a connection, and the peer's receiver ordering hold — and frame-scale transport
 * hiccups are milliseconds, so this never truncates a real drain.
 */
public val DEFAULT_MESH_DRAIN_BOUND: Duration = 2.seconds

/**
 * Default depth of a peer's receiver ordering hold (#2474): how far the live link may run ahead of a
 * drained link's tail before the seam gives up on ordering the two and releases early.
 *
 * The same shape as [DeliveryPolicy.DEFAULT_CAPACITY] because it absorbs the same kind of transient.
 * Bounded, never unbounded — see [MeshDisplacement.OrderingHoldOverflowed] for why backpressuring at
 * the bound is the one option not available.
 */
public const val DEFAULT_MESH_ORDERING_HOLD_CAPACITY: Int = DeliveryPolicy.DEFAULT_CAPACITY

/**
 * How long a mesh waits for a peer that shows no sign of reading: 10 seconds, as in `:kuilt-nw`. A starting value to
 * tune, not a derived one (#4402).
 *
 * Each end tells the other how much it has read. So a peer that reads slowly is kept, however slow it is, and one that
 * has stopped is let go: its link is cut and it leaves [Seam.peers] (#4546). It may dial in again.
 * `docs/architecture/link-stall.md` has the rule.
 *
 * A broadcast goes to every link at once, so a slow peer does not hold up the frame to the others. The broadcast itself
 * waits until each link has taken the frame, and so does whoever called it.
 */
public val DEFAULT_MESH_STALL_BOUND: Duration = 10.seconds

/**
 * Shared construction for the mesh factories: greet every [connections] entry, apply
 * [admission], dedup duplicate links, and build the [MeshSeam]. [latchTornWhenDrained] carries the
 * role (peer-mesh `true`, hub `false`) into the seam — the ONLY behavioural difference between the
 * public factories.
 */
private suspend fun buildMesh(
    memory: LinkMemory,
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
    val settings = LinkSettings(offers = MESH_FEATURES, needs = MESH_FEATURES, stallBound = stallBound)
    val links = openLinks(connections, memory, settings, admission, dispatcher, random)

    // Dedup duplicate links to the same peer, keeping the canonical survivor on every node.
    val winners = mutableMapOf<PeerId, Link>()
    val losers = mutableListOf<Link>()
    for (link in links) {
        val existing = winners[link.remoteId]
        when {
            existing == null -> winners[link.remoteId] = link
            link.rank > existing.rank -> { losers += existing; winners[link.remoteId] = link }
            else -> losers += link
        }
    }
    // The losers are DRAINED, not closed (#2485) — handed to the seam, which starts their drains from
    // `init`. They are not closed here, and `buildMesh` must not close them: disposal is owed at drain
    // end, by `MeshSeam.endDrain`, exactly as it is for a loser displaced by `Mesh.addLink`.
    //
    // The window it recovers is narrower than `addLink`'s, and worth stating precisely: no peer has been
    // published locally yet, so there is no LOCAL publish-then-swap window at all. What was lost is the
    // REMOTE's — it deduped first and wrote into the link before this seam existed — and on a
    // simultaneous dial caught at construction it is the symmetric case, where BOTH ends drain and
    // "terminate on the remote's abrupt close" is therefore no termination condition at all. That is
    // precisely why the in-band goodbye, not the close, is what ends the drain.

    // A2 (born-dead): a peer-mesh that REQUESTED connections but had them ALL rejected/deduped away
    // asked for peers and got none — it has nothing that could ever drain, so it must latch Torn at
    // birth rather than sit Woven forever with an empty roster. A start-empty peer-mesh
    // (`connections` empty) requested nothing, so it is NOT born-dead: it stays Woven and grows via
    // addLink. Hubs never latch, so bornDead is always false for them (latchTornWhenDrained = false).
    //
    // `winners.isEmpty()` also implies `losers.isEmpty()`, so a born-dead seam never carries a drain and
    // the two paths never interact. It holds because `winners` above is ASSIGN-ONLY — nothing is ever
    // removed from it — and both loser-producing branches of that `when` require `existing != null`,
    // i.e. a winner already recorded for that peer, which they then leave recorded (one overwrites it
    // with the new winner, the other keeps it). So a loser existing implies a winner existing.
    val bornDead = latchTornWhenDrained && connections.isNotEmpty() && winners.isEmpty()
    return MeshSeam(
        memory, winners, losers, dispatcher, random, policy, admission, latchTornWhenDrained, bornDead,
        drainBound, orderingHoldCapacity, onDisplacement, settings,
    )
}

/** What a mesh offers on each of its links, and turns a far end away for lacking. */
private val MESH_FEATURES: Set<LinkFeature> = setOf(Paced, Replaceable)

/**
 * Open every one of [connections]. One that the admission turns away, or that leads back to this peer, is dropped and
 * the others go on. So is one that does not open though its far end said a good Hello, but if none is left, the first
 * such failure is thrown: a dial that was turned away has to hear it. Any other failure is the whole mesh's, and then
 * none of the links stays open.
 */
private suspend fun openLinks(
    connections: List<Connection>,
    memory: LinkMemory,
    settings: LinkSettings,
    admission: LinkAdmission,
    dispatcher: CoroutineContext,
    random: Random,
): List<Link> {
    val opened = Channel<Link>(Channel.UNLIMITED)
    try {
        val outcomes = coroutineScope {
            // Undispatched, so that each greeting has its link in hand before a cancellation can skip it (#2711).
            connections.map { conn ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        Result.success(openLink(conn, memory, settings, admission, dispatcher, random)?.also { opened.trySend(it) })
                    } catch (_: LinkRejectedException) {
                        Result.success(null)
                    } catch (failure: LinkNotOpenedException) {
                        Result.failure(failure)
                    }
                }
            }.awaitAll()
        }
        return outcomes.mapNotNull { it.getOrNull() }.ifEmpty {
            outcomes.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
            emptyList()
        }
    } catch (failure: Throwable) {
        withContext(NonCancellable) {
            generateSequence { opened.tryReceive().getOrNull() }.forEach { link ->
                try {
                    link.conn.abort()
                } catch (_: Throwable) {
                    // One that refuses to go must not keep the others, nor hide the failure.
                }
            }
        }
        throw failure
    }
}

/**
 * Greet the far end of [conn] ([FormedLink.greet]). The link is cut on every way out without one.
 *
 * A far end that is this very peer gives `null`: a dial can lead back to where it came from, and that is no fault.
 */
private suspend fun openLink(
    conn: Connection,
    memory: LinkMemory,
    settings: LinkSettings,
    admission: LinkAdmission,
    dispatcher: CoroutineContext,
    random: Random,
): Link? {
    val formed = try {
        FormedLink.greet(conn, memory, settings, admission, dispatcher, random)
    } catch (_: HelloSelfConnectionException) {
        return null
    }
    formed.agreed[Replaceable]?.let { return Link(formed, it) }
    // [Replaceable] is a rule about two links, so no transport can have it by itself.
    withContext(NonCancellable) { formed.connection.abort() }
    throw LinkFeatureException(Replaceable, "the transport of the link to ${formed.remoteId} says it has this by itself, and only a mesh can")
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
 *
 * `MeshSeam.deliver` guards its `conn.send(…)` the same way itself, because a failed send also costs the
 * peer its place.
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
 * ## The graceful displacement drain (#2474) — a port of `:kuilt-nw`'s D+ (#2425)
 *
 * A displaced dedup loser used to be dropped from [links] and closed in the same breath. That loses
 * whatever the remote wrote into the publish-then-swap window, and it loses it *silently*: every mesh
 * link is wrapped in [singleCollection], whose `close` cancels its republishing pump **before**
 * closing the delegate, so bytes the delegate had already handed over are discarded no matter how
 * orderly the underlying transport's close is. On the keep arm it was worse — that loser never had a
 * read loop at all, so its whole tail went on the floor.
 *
 * Since #2474 a displaced link is instead marked **draining** ([draining]):
 *
 *  - it **keeps (or is given) a read loop**, so its inbound data is still attributed to its peer;
 *  - it is **never selected for a send** — it is not in [links], which is the one map [broadcast] and
 *    [sendTo] route through, so this is structural rather than a rule to remember;
 *  - it is sent exactly **one [MeshFrameType.Goodbye]**, outside [lock], as the last thing written to it;
 *  - it terminates on the remote's goodbye | the link dying under it | the injected [drainBound], and
 *    only THEN is it closed and forgotten.
 *
 * **Both dedup arms drain, and so does construction's (#2485).** The keep arm looks like the harmless
 * half — the peer was never published on that link locally — but both ends dedup onto the same physical
 * link, so *our* keep-arm loser is the *remote's* replace-arm loser, with its window frames in flight
 * toward us. [buildMesh]'s losers are the same case one step earlier: nothing is published locally at
 * construction, so they are all reported as [MeshDisplacement.Arm.Keep], and the remote's window is
 * still in flight. Their drains start from `init`, which arms every hold before launching any read loop.
 *
 * The goodbye is what makes the drain sound rather than an optimisation of it. Terminating on "the
 * link died" is self-defeating once both ends drain: that signal exists only while the remote still
 * closes abruptly, and when neither does, every formation's drain runs to the full bound with the
 * ordering hold below stalling the healthy path for its whole duration. [drainBound] is a
 * **zombie-link backstop**, not the mechanism.
 *
 * ## The receiver ordering hold (#2474)
 * [Seam.incoming] promises frames in send order. A remote writes to exactly one link per peer at a
 * time (its own [links] lookup is a single locked read), so its stream across a swap is strictly
 * loser-then-winner — but the two links are read by two independent loops here, so *delivery* order
 * is not. Draining without a hold would trade silent loss for silent reordering. So a per-peer hold
 * ([orderingHolds]) is armed when a drain starts and released when that peer's last drain ends;
 * while it is armed, frames arriving on the peer's live link are buffered and frames arriving on a
 * DRAINING link are delivered immediately.
 *
 * **The hold buffers and continues; it never suspends the caller.** See [stageInbound] for the
 * no-circular-wait argument, which is the reason this shape is mandatory rather than tidy.
 *
 * **Sequence is stamped at release time**, inside [stageMutex], so stamped order is delivery order.
 * The buffer is bounded ([orderingHoldCapacity]); on overflow it releases early, reports
 * [MeshDisplacement.OrderingHoldOverflowed] and accepts the reorder rather than backpressuring.
 */
private class MeshSeam(
    private val memory: LinkMemory,
    initialLinks: Map<PeerId, Link>,
    // Links [buildMesh]'s dedup displaced before this seam existed (#2485). Drained from `init`, never
    // published, never closed by the caller — see `init`.
    displacedAtConstruction: List<Link>,
    private val dispatcher: CoroutineContext,
    private val random: Random,
    policy: DeliveryPolicy,
    private val admission: LinkAdmission,
    // Role signal (peerMesh true, hubMesh false). When true, draining to an empty link set latches
    // Torn; when false, the seam sits at an empty link set (the hub pattern) until close().
    private val latchTornWhenDrained: Boolean,
    // A2: this peer-mesh REQUESTED construction connections but had them all rejected/deduped away —
    // dead on arrival, latch Torn at birth (see init). A start-empty peer-mesh is NOT bornDead.
    bornDead: Boolean,
    private val drainBound: Duration,
    private val orderingHoldCapacity: Int,
    private val onDisplacement: (MeshDisplacement) -> Unit,
    private val settings: LinkSettings,
) : Mesh {
    override val selfId: PeerId = memory.selfId
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Where links that are over are closed. Not [scope], which ends with the seam. */
    private val closing = CoroutineScope(SupervisorJob() + dispatcher)

    // `links` is shared between `broadcast`/`sendTo` (caller threads) and each `readLoop`'s
    // teardown / per-link send-failure removal (dispatcher threads), and `addLink`. It is guarded
    // by `lock`: every read and mutation happens under the lock. Suspending `conn.send`/`conn.close`
    // are NEVER invoked while the lock is held — callers snapshot the target conn(s) under the lock,
    // release, then send/close outside it.
    private val lock = reentrantLock()
    private val links = mutableMapOf<PeerId, Link>()

    /**
     * This end's drop count just after it last let each peer go. A link that opened before then is refused: this end
     * told the far end the older count on it, so it could lose there to the dead one. A peer that has fallen out of
     * here can come back on such a link, which costs it one more dial. Guarded by [lock].
     */
    private val letGoAt = Recent<PeerId, Long>(cap = 1_024)

    /**
     * Links currently DRAINING (#2474) → their bookkeeping. Keyed by [Link], which is a plain class
     * with **identity** equality on purpose: two links to one peer are distinguished by nothing else
     * (they differ only in a nonce this map does not read), and redial churn can leave two drains to
     * one peer in flight at once, which a peer-keyed map would silently collapse.
     *
     * A link in here is NOT in [links] — that is what makes "never selected for a send" structural.
     * Guarded by [lock].
     */
    private val draining = mutableMapOf<Link, Drain>()

    /**
     * A displaced loser being drained rather than closed (#2474).
     *
     * [bound] — the [drainBound] zombie backstop — is a **non-null `val` created in the same critical
     * section that registers the drain**, deliberately. Arming it in a second phase made it nullable
     * and needed an "did my drain survive long enough to arm?" branch, which is one more window in
     * which a terminator can win a race. `launch(LAZY)` neither suspends nor dispatches, so creating
     * it under [lock] is legal; nothing runs until [startDrain] calls `start()`.
     */
    private class Drain(val peer: PeerId, val arm: MeshDisplacement.Arm, val bound: Job) {
        /** Our own goodbye has gone to the transport, and so has every frame before it. Or none of it ever will. */
        val goodbyeGone = CompletableDeferred<Unit>()

        /** Data frames the remote delivered on this link AFTER the drain began — what the drain saved. */
        var drainedFrames: Int = 0
    }

    /**
     * Serialises **every** delivery into [spool] with the ordering-hold decision that precedes it
     * (#2474), so a hold's flush and a fresh arrival can never interleave out of order.
     *
     * A coroutine [Mutex], not the seam-wide [lock]: the guarded region contains [Spool.deliver],
     * which suspends for backpressure. That is the exact opposite of [lock]'s no-suspend rule, and
     * the reason the two are separate primitives. **[lock] is never held while this is acquired, and
     * this is never held while [lock] is acquired** — the two are strictly disjoint, so there is no
     * ordering to invert.
     */
    private val stageMutex = Mutex()

    /**
     * One peer's ordering hold: the drained links it is still waiting on, and the live-link frames it
     * has buffered meanwhile, in arrival order. **Guarded by [stageMutex] only.**
     *
     * [waitingOn] is what makes arming and releasing **symmetric and per-drain**, and that is a
     * correctness property rather than tidiness. The first shape of this asked `lock` whether any
     * other drain to the peer was still running, then acted on that answer *after* a suspension —
     * so a redial that registered a second drain and adopted the hold in between had its hold torn
     * down and its frames flushed ahead of its own tail, silently, with no overflow report. A
     * release keyed on the drain that owns it cannot do that: it removes its own entry and flushes
     * only when it was the last.
     */
    private class OrderingHold {
        val waitingOn = mutableSetOf<Link>()
        val frames = mutableListOf<ByteArray>()
    }

    /**
     * Peers whose live-link frames are being held pending a drain-end (#2474). **Guarded by
     * [stageMutex] only** — never by [lock] — so the hold decision and the delivery it guards are one
     * atomic step. The single exception is `init`, which writes this map inline — there exclusivity is
     * structural and there is nothing yet to be guarded against. It is written inline, and not extracted
     * into a helper, precisely so that exception cannot be invoked from anywhere the argument fails.
     *
     * A peer's presence as a key IS the armed flag. Bounded by [orderingHoldCapacity], after which
     * the hold releases early and is removed outright (see [stageInbound]).
     */
    private val orderingHolds = mutableMapOf<PeerId, OrderingHold>()

    /** Its others are the keys of [links]. Both change in one critical section, so neither can lag the other. */
    private val roster = RosterGate(
        selfId,
        whenEmpty = if (latchTornWhenDrained) EmptyRoster.Ends(CloseReason.RemoteRequested) else EmptyRoster.SaysNothing,
        others = initialLinks.keys,
    )
    override val peers: StateFlow<Set<PeerId>> = roster.peers
    override val state: StateFlow<SeamState> = roster.state

    // Written with [roster], under [lock]: a link that comes or goes can change the least that the links claim.
    private val _capability = MutableStateFlow(leastOf(emptyList()))
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    private fun leastOf(live: Collection<Link>): TransportCapability = TransportCapability(
        roles = emptySet(),
        availability = FabricAvailability.Unknown("no live path observer on this fabric"),
        encrypted = live.map { it.conn.traits.encrypted }.least(none = "there is no link"),
        confirmsFlush = Claim.No("a mesh does not wait for what its links still hold"),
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

    // Host-verified principals of currently-linked peers (PrincipalRoster). Updated ONLY under
    // `lock`, in the same critical sections that mutate `links`, so it can never desync from the
    // live link set.
    private val _attestedPrincipals = MutableStateFlow<Map<PeerId, Principal>>(emptyMap())
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>> = _attestedPrincipals.asStateFlow()

    private val spool = Spool<Swatch>(policy)
    override val incoming: Flow<Swatch> = spool.incoming

    // Incremented from MULTIPLE per-link readLoops concurrently — must be atomic.
    private val seq = atomic(0L)

    init {
        // Populate the link map before any readLoop can observe it. No coroutine has started yet.
        links.putAll(initialLinks)
        publishClaims()

        // Register construction's dedup losers as draining and arm their peers' ordering holds — ALL of
        // it before a single read loop is launched below, so no live-link frame can outrun a hold (#2485).
        // This is the arm `addLink`'s keep arm cannot have: there the winner has been reading all along.
        //
        // The `orderingHolds` write is the ONE place that map is touched without [stageMutex], and it is
        // written INLINE here rather than behind a helper on purpose. Its safety is a property of *this
        // position* — no read loop exists, `scope` has launched nothing, the seam is unpublished, so
        // exclusivity is structural rather than acquired (the same argument `links.putAll` above rests
        // on, and `launch` publishes these writes to the coroutines that follow). A private
        // `armOrderingHoldAtConstruction()` would have been callable from `addLink`, where every word of
        // that argument is false: it would compile, pass under a test dispatcher that serialises the race
        // away, and reintroduce an unguarded write. There is no method to call, so there is nothing to
        // misuse — the constraint is structural instead of a caller obligation nothing checks.
        //
        // It is also why this needs no `startDrain` undo: that undo exists for a terminator ending the
        // drain across `armOrderingHold`'s suspension, and nothing here suspends.
        displacedAtConstruction.forEach { loser ->
            draining[loser] = Drain(loser.remoteId, MeshDisplacement.Arm.Keep, boundFor(loser))
            orderingHolds.getOrPut(loser.remoteId) { OrderingHold() }.waitingOn += loser
        }

        // Launch a supervised reader for each initial link.
        initialLinks.values.forEach { link -> scope.launch { readLoop(link) } }

        // …and for each drained loser: the zombie backstop, the read loop that IS the drain, and the
        // goodbye. [startDrain]'s remaining steps, minus its arm (done above) and minus its undo —
        // nothing can have terminated a drain registered a few instructions ago with no coroutine yet
        // running, which is why `getValue` is a fail-fast assertion here rather than a hazard.
        displacedAtConstruction.forEach { loser ->
            draining.getValue(loser).bound.start()
            scope.launch { readLoop(loser) }
            scope.launch { runCatchingCancellable { sayGoodbye(loser) } }
        }

        // A2 born-dead: a peer-mesh that REQUESTED construction connections but had them all rejected
        // by admission (or deduped away) is born with zero links. The drain latch only fires from
        // `letGo`, and there is nothing to remove — so without this the seam would sit `Woven`
        // forever with `peers == {selfId}`, the exact contract violation the peer-mesh role exists to
        // prevent. Latch `Torn` at birth. Consistent with "rejection never fails construction": a
        // quiet born-`Torn`, not a thrown constructor. Keyed on "connections were requested but all
        // rejected" (`bornDead`), NOT on `links.isEmpty()` — a peer-mesh that requested NOTHING
        // (`peerMesh(emptyList())`) is the deliberate start-empty case and stays `Woven`, growing via
        // `addLink`; its later drain-to-empty latches `Torn` through `letGo` as usual. (Hubs
        // never latch, so an empty hub stays `Woven` awaiting joiners.)
        if (bornDead) tearDown(CloseReason.Unreachable)
    }

    private val closedMessage get() = "MeshSeam for $selfId is closed"

    override suspend fun addLink(conn: Connection) {
        var unowned: Connection? = conn
        try {
            check(state.value !is SeamState.Torn) { closedMessage }
            // The greeting cuts the link on every way out without one. From then on this guard has it, until a refusal
            // or the seam does.
            unowned = null
            val link = openLink(conn, memory, settings, admission, dispatcher, random) ?: return
            unowned = link.conn
            val outcome = admitOrReject(link)
            if (outcome == Admission.Refused) return // the guard closes the unadopted wrapper.
            unowned = null // Both a live winner and a registered drain are seam-owned now.

            // No caller suspension after adoption: an accept-pump timeout during that wait would
            // close the adopted conn. Enter startup inline to preserve hold-before-reader ordering, then let
            // the seam's scope finish a backpressured hold independently of the admitting caller.
            // If the seam closes before this starts, its teardown already owns every registered conn.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                when (outcome) {
                    Admission.First -> Unit
                    is Admission.Replaced -> startDrain(outcome.loser)
                    Admission.Kept -> startDrain(link)
                    Admission.Refused -> error("Refused link cannot be adopted")
                }
                readLoop(link)
            }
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
        /** First link to this peer; it is installed and live. */
        data object First : Admission

        /** The incoming link won and displaced [loser], which is now draining. */
        data class Replaced(val loser: Link) : Admission

        /** The incoming link lost to the live one and is itself now draining. */
        data object Kept : Admission

        /** The seam is [SeamState.Torn], or the link is from before the peer was last let go. It is not admitted at all. */
        data object Refused : Admission
    }

    /**
     * Install [link] under the lock if it wins dedup, and register the loser as **draining** rather
     * than dropping it (#2474). Returns what the caller must do outside the lock: every arm that
     * produces a drain has already put the loser in [draining], so from the instant this returns the
     * loser's frames are attributed and bypass the ordering hold, while [links] — the one map the
     * send path reads — names only the winner.
     *
     * Whichever link wins, the roster names its principal, **whatever principal the other carried**,
     * and the winner may carry none. Nothing here checks that the two links were authenticated as the same
     * principal: the mesh trusts its authenticator's mapping of an id to a link, so a second attested
     * principal that announces a live peer's id can take it over (#3790). The binding is the
     * [LinkAdmission]'s to make, before this lottery; see [Mesh].
     */
    private fun admitOrReject(link: Link): Admission = lock.withLock {
        if (state.value is SeamState.Torn) return@withLock Admission.Refused
        if (link.ownDrops < (letGoAt[link.remoteId] ?: 0)) return@withLock Admission.Refused
        val existing = links[link.remoteId]
        when {
            existing == null -> { links[link.remoteId] = link; publishRosters(); Admission.First }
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
                publishRosters()
                draining[existing] = Drain(existing.remoteId, MeshDisplacement.Arm.Replace, boundFor(existing))
                Admission.Replaced(existing)
            }
            else -> {
                draining[link] = Drain(link.remoteId, MeshDisplacement.Arm.Keep, boundFor(link))
                Admission.Kept
            }
        }
    }

    /**
     * The [drainBound] zombie backstop for [loser], created **lazily and unstarted**, in the same
     * critical section that registers its [Drain]. Legal under [lock]: `launch(LAZY)` neither
     * suspends nor dispatches. [startDrain] starts it; every terminator cancels it.
     */
    private fun boundFor(loser: Link): Job = scope.launch(start = CoroutineStart.LAZY) {
        delay(drainBound)
        // Best-effort: nothing follows this, and a delivery-policy overflow while flushing the hold
        // must not surface as an unhandled exception on the seam's supervisor scope.
        runCatchingCancellable { endDrain(loser, MeshDisplacement.Outcome.Bound) }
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

    // Both sends pre-check the chosen link's own ceiling before writing (#2069). Without it an
    // oversize frame reached `conn.send`, failed there, and was handled as a DEAD LINK, which
    // EVICTS the peer. A healthy recipient was dropped from the roster because the caller
    // mis-sized one payload, and the throwable was swallowed, so nothing anywhere recorded that the frame had been oversize.
    //
    // Per link, not against `maxPayloadBytes`: that aggregate is the live minimum and can tighten
    // between a caller's read and this write, and it would refuse a payload the addressed link can
    // carry perfectly well. See `Connection.oversizeOrNull`.

    override suspend fun broadcast(payload: ByteArray) {
        check(state.value !is SeamState.Torn) { closedMessage }
        // Snapshot the live links under the lock, then send OUTSIDE it. `links` never names a
        // draining link (#2474), so "a drained loser is never written to" is structural here.
        val targets = lock.withLock { links.values.toList() }
        val frame = MeshWire.encodeData(payload)
        coroutineScope {
            for (link in targets) {
                // Best-effort by contract, and per link: a link too tight for this payload is skipped,
                // while the links that can carry it still get it. Skipping is not a link failure.
                if (link.conn.oversizeOrNull(payload, reservedBytes = MeshWire.TYPE_BYTES) != null) continue
                // Undispatched, so each link's place in its queue is taken here, in the order of the calls.
                launch(start = CoroutineStart.UNDISPATCHED) { deliver(link, frame) }
            }
        }
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        check(state.value !is SeamState.Torn) { closedMessage }
        // Ahead of the `links` lookup on purpose: `links` holds remotes only, so without this a
        // self-send fell out as PeerNotConnected — false, since `peers` names selfId (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        val link = lock.withLock { links[peer] } ?: throw PeerNotConnected(peer)
        link.conn.oversizeOrNull(payload, reservedBytes = MeshWire.TYPE_BYTES)?.let { throw it }
        if (deliver(link, MeshWire.encodeData(payload))) return
        // Losing the peer can take a while, and a caller cancelled meanwhile is owed its own cancellation.
        currentCoroutineContext().ensureActive()
        // Not `state`: losing the last peer tears a peer mesh, and that is still news about the peer (#2448).
        check(!closedHere.value) { closedMessage }
        throw PeerNotConnected(peer)
    }

    /**
     * Give [frame] to [link], after every frame given to it before. Returns whether the link took it. One that is lost
     * loses its peer.
     *
     * What cancelling the caller does is on [Mesh].
     */
    private suspend fun deliver(link: Link, frame: ByteArray): Boolean = try {
        link.conn.send(frame)
        true
    } catch (failure: Throwable) {
        // Our caller's own cancellation says nothing about the link.
        currentCoroutineContext().ensureActive()
        val paced = failure as? PacedLinkException
        // With no loss, the far end has left in good order, and frames it sent may still be unread. [readLoop] lets it
        // go once they are.
        if (paced == null || paced.loss != null) letGo(link, paced?.loss)
        false
    }

    override suspend fun close(reason: CloseReason) {
        // Snapshot the connections to close under the lock; perform the suspending closes outside it.
        // Per-conn best-effort (see [closeBestEffort]): one wedged or timing-out peer must not strand
        // the rest of the roster half-open, and the roster is unbounded on a hub (#1834).
        val toClose = tearDown(reason) ?: return
        // After `Torn`, so a sendTo that says the seam is closed never says it of one that reads as live (#3048),
        // and before any link is closed under a send.
        closedHere.value = true
        toClose.forEach { conn -> closeBestEffort(conn) }
    }

    /**
     * One link's reader. Classifies each frame by its leading [MeshFrameType] (#2474) rather than by
     * position, so a duplicate hello can no longer reach the consumer as data and a goodbye is a
     * message rather than a payload.
     *
     * The loop runs on a DRAINING link too — that is the whole drain: its data still belongs to its
     * peer and is delivered ahead of the live link's held frames, and its goodbye is what ends the
     * drain and disposes of it.
     */
    private suspend fun readLoop(link: Link) {
        // The loop itself would not notice a lost link while the app is not collecting.
        val watching = scope.launch {
            letGo(link, link.lost.await())
            scope.launch { endDrain(link, MeshDisplacement.Outcome.LinkLoss) }
        }
        var loss: LinkLoss? = null
        try {
            // Startup has armed any drain hold. Leave the admitting caller's stack before buffered
            // frames can invoke synchronous callbacks and extend its timeout. Enter this
            // teardown guard first so cancellation at the dispatch boundary still disposes the link.
            yield()
            link.conn.incoming.collect { bytes ->
                if (state.value is SeamState.Torn) return@collect
                // A frame this build cannot classify is a fault of THIS link and nothing else: the
                // collect below rethrows out of the lambda, the catch treats it as a remote
                // disconnect, and `finally` disposes of exactly this link.
                when (MeshWire.decode(bytes)) {
                    MeshWireFrame.Data -> stageInbound(link, bytes)
                    // The drain terminator (#2474). On a link we are NOT draining it is the remote
                    // telling us it has deduped and stopped writing here; our own dedup has not run
                    // yet (or ran the other way). Nothing to end, and nothing to do — the remote
                    // keeps reading this link for its whole drain, so writes we make meanwhile still
                    // land, and our dedup will follow.
                    MeshWireFrame.Goodbye -> {
                        // Frames of our own may still wait for room at the far end, with our goodbye behind them. A
                        // close now would lose them. [drainBound] limits the wait, since it cuts the link.
                        lock.withLock { draining[link] }?.goodbyeGone?.await()
                        endDrain(link, MeshDisplacement.Outcome.Goodbye)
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
            letGo(link, loss)
            // A drained link also has to settle: its ordering hold must be released whether the drain ended in a
            // goodbye or in the link dying under it, or the peer's live frames buffer to the cap for nothing.
            endDrain(link, MeshDisplacement.Outcome.LinkLoss)
        }
    }

    // ── the graceful displacement drain (#2474) ─────────────────────────────────

    /**
     * Begin draining [loser], a link this seam's dedup has just displaced. Runs OUTSIDE [lock], with
     * the [Drain] already registered by [admitOrReject]'s critical section.
     *
     * Three things happen, in this order, and the order is load-bearing:
     *  1. **arm the peer's ordering hold on this drain**, so the very next frame staged from its live
     *     link is buffered rather than delivered ahead of the drained link's tail;
     *  2. **start [drainBound]**, the zombie-link backstop already created by [boundFor];
     *  3. **write exactly one [MeshFrameType.Goodbye]**, the last thing this seam ever puts on this
     *     link. It is FIFO behind every window frame, which is what makes it a sound end-of-tail
     *     marker one layer above a `Connection.close` that guarantees no flush at all.
     *
     * A goodbye the transport refuses outright means the link is already gone, so the drain ends
     * immediately rather than waiting out a bound on a link that can never deliver anything.
     *
     * **The one race, and why the undo is now a no-op rather than a decision.** A terminator can end
     * this drain between [admitOrReject] releasing [lock] and step 1 — the replace arm's loser is
     * already being read, so its link can die in that window. The [endDrain] that won then released a
     * hold entry that did not yet exist, and step 1 would leave one behind that nothing ever releases.
     * So step 1 is followed by a re-check, and the undo simply calls [releaseOrderingHold] for **this
     * drain's link**. Because a release is keyed on the link that armed it, an undo can never disturb
     * a sibling drain to the same peer — which the previous "is any other drain still running?" form
     * could, by asking [lock] and then acting on the answer across a suspension.
     *
     * **The residual on the keep arm, stated rather than hidden.** On the replace arm the winner's
     * read loop has not started when this returns, so no live-link frame can outrun the hold. On the
     * keep arm the winner has been reading all along, and the hold is armed a few instructions after
     * the dedup decision — but the wider and unavoidable window is earlier still: the loser's frames
     * sit unread in its [singleCollection] inbox for the whole greeting, so anything the remote had
     * already moved to the winner is past us before this seam knows a second link exists. What bounds
     * both is that a remote writes to exactly ONE link per peer at a time, so it has nothing on the
     * winner until it has finished with the loser.
     */
    private suspend fun startDrain(loser: Link) {
        // Step 1 runs in the seam-owned startup coroutine, before that coroutine reads the new
        // link. Cancelling the admitting caller cannot skip the hold or its subsequent reader.
        armOrderingHold(loser)
        val drain = lock.withLock { draining[loser] }
        if (drain == null) {
            // A terminator won the race described above. Undo our own arm; keyed on this link, so a
            // sibling drain to the same peer keeps its hold and its contents.
            releaseOrderingHold(loser)
            return
        }
        drain.bound.start()
        // Step 3 does NOT run in the caller: it touches the drained link, and a loser whose `send`
        // wedges must not be able to keep the winner from being read, nor to hold `addLink`'s caller
        // (an accept pump) open. Best-effort because nothing follows it.
        scope.launch { runCatchingCancellable { sayGoodbye(loser) } }
    }

    /** Step 3 of [startDrain] — the last frame this seam ever writes to [loser]. */
    private suspend fun sayGoodbye(loser: Link) {
        val drain = lock.withLock { draining[loser] } ?: return
        val gone = try {
            deliver(loser, MeshWire.encodeGoodbye())
        } finally {
            drain.goodbyeGone.complete(Unit)
        }
        if (!gone) endDrain(loser, MeshDisplacement.Outcome.LinkLoss)
    }

    /**
     * End the drain of [loser]: end the link, release its ordering-hold claim, and report.
     *
     * Idempotent and safe from every terminator — the remote's goodbye, [drainBound], a refused
     * goodbye, and the link dying under the drain all funnel here, and only the first one to take the
     * [Drain] out of [draining] does any work.
     *
     * The hold release is **unconditional and keyed on [loser]**, never on a "was I the last drain to
     * this peer?" question answered under [lock] and acted on after a suspension. That
     * earlier shape had a redial adopt the hold in the gap and then lose it — its buffered frames
     * flushed ahead of its own tail, silently, with no overflow report. See [OrderingHold].
     *
     * The link is closed once both goodbyes are through, and **cut** at [drainBound], where the far end may have stopped
     * reading. What a close can still lose is what the transport has taken and not yet put on the wire.
     *
     * The release does not wait for either. A close can wait behind all that the transport has queued, and the peer is
     * on its other link by now, with its frames in the hold. The cut is started first, so that the loser's reader has
     * nothing more to add.
     */
    private suspend fun endDrain(loser: Link, outcome: MeshDisplacement.Outcome) {
        val drain = lock.withLock { draining.remove(loser) } ?: return

        // Cancel the backstop unless it is the job currently running — cancelling ourselves here
        // would abort the rest of this function, which is precisely the hold release and the report
        // the [MeshDisplacement.Outcome.Bound] path exists to perform.
        val thisJob = currentCoroutineContext()[Job]
        drain.bound.takeIf { it !== thisJob }?.cancel()

        closing.launch(start = CoroutineStart.UNDISPATCHED) { end(loser, cut = outcome == MeshDisplacement.Outcome.Bound) }
        releaseOrderingHold(loser)
        onDisplacement(MeshDisplacement.Drained(drain.peer, drain.arm, outcome, drain.drainedFrames))
    }

    // ── the receiver ordering hold (#2474) ──────────────────────────────────────

    /**
     * Register [loser]'s claim on its peer's ordering hold: from now until every drain to that peer
     * has released, frames arriving on the peer's LIVE link are buffered instead of delivered.
     *
     * A second concurrent drain to one peer joins the existing hold and its contents rather than
     * starting a fresh, empty one — and, unlike a bare "the key is present" flag, it is *recorded* as
     * a second claim, so releasing the first cannot release the second's.
     */
    private suspend fun armOrderingHold(loser: Link) {
        stageMutex.withMutex { orderingHolds.getOrPut(loser.remoteId) { OrderingHold() }.waitingOn += loser }
    }

    /**
     * Drop [loser]'s claim on its peer's hold, and — only when it was the last claim — deliver
     * everything the hold buffered, in arrival order.
     *
     * Idempotent and total: a link with no claim (already released, or a hold the overflow path
     * discarded outright) is a structural no-op rather than a decision, which is what makes it safe
     * to call from [startDrain]'s undo and from every [endDrain] terminator alike.
     *
     * The flush happens under [stageMutex], so a frame arriving on another loop mid-flush queues
     * behind the buffer rather than overtaking it. That is the entire reason the mutex exists.
     */
    private suspend fun releaseOrderingHold(loser: Link) {
        stageMutex.withMutex {
            val hold = orderingHolds[loser.remoteId] ?: return@withMutex
            if (!hold.waitingOn.remove(loser)) return@withMutex
            if (hold.waitingOn.isNotEmpty()) return@withMutex
            orderingHolds.remove(loser.remoteId)
            for (frame in hold.frames) deliverStagedLocked(loser.remoteId, frame)
        }
    }

    /**
     * The ONE path from a [readLoop] to [spool], and the place the ordering hold is applied.
     *
     * ## Buffer-and-continue, never suspend — the deadlock this shape exists to make impossible
     * The hold's release is performed by [endDrain], reached from the DRAINED link's own read loop
     * when the remote's goodbye arrives. That loop reaches [spool] through this same [stageMutex].
     * So if a live-link frame *suspended* here while holding the mutex, waiting for the drain to end:
     * the drained loop could not deliver its tail (it needs the mutex), [releaseOrderingHold] could
     * not run (it needs the mutex), and the goodbye that would release the hold could never be
     * processed — a permanent wedge, on a per-link-loop fabric just as surely as on `:kuilt-nw`'s
     * single demux loop.
     *
     * The claim that rules it out is **no circular wait**, not "this returns quickly":
     *  - when the hold is armed and has room, this appends and returns without touching [spool] at all;
     *  - every other holder of [stageMutex] — the pass-through below, the overflow flush, and
     *    [releaseOrderingHold] — waits on nothing but [Spool.deliver], i.e. on the CONSUMER of
     *    [Seam.incoming], which is external to this seam and produced by no read loop;
     *  - [lock] is never held while [stageMutex] is acquired, and [stageMutex] is never held while
     *    [lock] is acquired, so the two cannot be taken in opposite orders.
     *
     * A frame from a DRAINING link is never held — it is the tail the hold is waiting for.
     *
     * ## Overflow releases EARLY rather than backpressuring
     * A bounded buffer must do something at the bound, and backpressure is the one option that is not
     * available: suspending here would reintroduce the deadlock by another route. So the hold is
     * released early, the reorder is accepted, and it is reported as
     * [MeshDisplacement.OrderingHoldOverflowed] — a loud, bounded admission that [Seam.incoming]'s
     * send-order promise was traded for liveness on this peer, in preference to a silent wedge.
     *
     * ## Sequence is stamped HERE, at release time
     * [Swatch.sequence] is assigned inside [stageMutex] immediately before delivery, so stamped order
     * is delivery order for held and unheld frames alike. Stamping at arrival time would have
     * numbered a held frame ahead of the live-link frames delivered while it waited.
     */
    private suspend fun stageInbound(link: Link, frame: ByteArray) {
        val fromDrainingLink = lock.withLock { draining[link]?.also { it.drainedFrames += 1 } != null }
        // Nullable rather than a count, because the count is the wrong discriminator: at a capacity of
        // zero the hold gives up on its FIRST frame with nothing buffered, and keying the report on
        // `> 0` would trade the send-order promise away in exactly the silence this event exists to
        // prevent. `buildMesh` also refuses a non-positive capacity outright, so that is belt and
        // braces — but the belt is the one that survives a future caller.
        var overflowedAt: Int? = null
        stageMutex.withMutex {
            val hold = if (fromDrainingLink) null else orderingHolds[link.remoteId]
            if (hold != null) {
                if (hold.frames.size < orderingHoldCapacity) {
                    hold.frames += frame
                    return@withMutex
                }
                overflowedAt = hold.frames.size
                // Removed OUTRIGHT, claims and all: the hold has given up on ordering for this peer,
                // so a later `releaseOrderingHold` from either drain must find nothing and do nothing.
                orderingHolds.remove(link.remoteId)
                for (buffered in hold.frames) deliverStagedLocked(link.remoteId, buffered)
            }
            deliverStagedLocked(link.remoteId, frame)
        }
        overflowedAt?.let {
            onDisplacement(MeshDisplacement.OrderingHoldOverflowed(link.remoteId, it, orderingHoldCapacity))
        }
    }

    /**
     * Stamp [frame] and deliver it. **Called only under [stageMutex]**, which is what makes the stamp
     * order and the delivery order the same order.
     *
     * `dropFirst` strips the type byte as a ZERO-COPY view — the pattern [Swatch] documents for
     * framing layers — rather than copying every received payload a second time.
     */
    private suspend fun deliverStagedLocked(sender: PeerId, frame: ByteArray) {
        spool.deliver(
            Swatch(payload = frame, sender = sender, sequence = seq.incrementAndGet())
                .dropFirst(MeshWire.TYPE_BYTES),
        )
    }

    /**
     * End the seam, once. The first caller gets the connections to close, and every later one gets `null`.
     *
     * All of it is under [lock], so an [admitOrReject] or a [letGo] comes before it or finds the seam torn. The
     * closes suspend, so they are the caller's, outside the lock.
     */
    private fun tearDown(reason: CloseReason): List<Connection>? {
        val held = lock.withLock {
            if (state.value is SeamState.Torn) return null
            // Whoever is still here is let go with the seam. Before `Torn`, so the next seam's first link says so.
            if (links.isNotEmpty()) memory.dropped()
            letGoLocked().also { roster.tear(reason) }
        }
        stopReading()
        return held
    }

    /** Every connection this seam still has, with its books cleared. MUST be called with [lock] held. */
    private fun letGoLocked(): List<Connection> {
        // The draining links too (#2474). They are not in [links], and their read loops are about to be cancelled, so
        // nothing else would close them.
        val held = links.values.map { it.conn } + draining.keys.map { it.conn }
        links.clear()
        draining.values.forEach { it.bound.cancel() }
        draining.clear()
        publishClaims()
        return held
    }

    /** Cancels every [readLoop]. Its `finally` calls [letGo], which finds no link. */
    private fun stopReading() {
        spool.close()
        scope.cancel()
    }

    /**
     * [link] is over: take its peer off the live links and close it. Nothing happens if another link has replaced it by
     * now, since a read loop that ends late must not cost the peer its new link.
     *
     * In a peer mesh that can end the seam. [roster] decides it as the last peer goes, under [lock], so no link can be
     * admitted in between.
     *
     * Nobody waits for the close. The far end may be the one that does not answer it.
     *
     * @param loss what the link itself found wrong. After a stall or a broken rule it is cut and not closed.
     */
    private fun letGo(link: Link, loss: LinkLoss?) {
        var ended = false
        val held = lock.withLock {
            if (links[link.remoteId] !== link) return
            links.remove(link.remoteId)
            letGoAt[link.remoteId] = memory.dropped()
            // Before the roster, so that whoever is told of `Torn` finds nobody's principal.
            publishClaims()
            ended = roster.update { it - link.remoteId } == RosterUpdate.ENDED
            if (ended) letGoLocked() else emptyList()
        }
        if (ended) stopReading()
        closing.launch { end(link, cut = loss == LinkLoss.Stalled || loss is LinkLoss.BrokenRules) }
        held.forEach { closing.launch { closeBestEffort(it) } }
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

    // A send returns once each link has taken the frame, and nothing asks the links yet.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
