package us.tractat.kuilt.core.composite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.internal.NO_PLY
import us.tractat.kuilt.core.internal.best
import us.tractat.kuilt.core.internal.least
import us.tractat.kuilt.core.renameChosenId
import kotlin.coroutines.CoroutineContext

/**
 * A [Loom] that weaves one logical session from several constituent [Loom]s
 * ("plies"). The union of plies covers the session's peer set. Every frame goes on every
 * ply that reaches its peer, so the list order gives no ply preference for sending.
 *
 * The ply set may change while the session is live: construct with a
 * [StateFlow] of the **desired** set and push a new list to attach or detach
 * plies. Each emission is reconciled against the current live set — new entries
 * are woven in, removed entries are detached. The list constructor is the
 * degenerate case of a never-changing flow.
 *
 * **Already carries the universal knobs it can honour (#1430), and deliberately omits the two it
 * cannot.** [dispatcher] and [policy] below are the canonical parameters, under the canonical
 * names and defaults. The other two are absent on purpose:
 *
 * - **`selfId`** — a composite has no identity of its own to give. Unless the rendezvous chooses
 *   one, the bonded seam's [Seam.selfId] is *derived* from the plies that came up
 *   (`CompositeSeam.mintCompositeId` joins their ids), so a loom-level identity would have to either
 *   overwrite that derivation — losing the record of which transports this session is actually
 *   made of — or be accepted and dropped. A [Rendezvous.selfId] is the other way round: the
 *   composite presents it, and each ply is woven as an id derived from it ([plyPeerId]), so the
 *   plies' ids still say which transport they are and none of them is the composite's.
 * - **`weaveTimeout`** — [weave] is a loop over `loom.weave(rendezvous)`, so its duration is
 *   already the sum of each ply's own rendezvous. A clock here would either duplicate a bound the
 *   ply enforces or silently pre-empt one, and because the weave is all-or-nothing the caller
 *   could not tell *which* ply the deadline cut short. A consumer that needs a deadline puts it
 *   on the ply that owns the slow rendezvous, where the failure is attributable.
 *
 * @param plies The desired ply set; emit a new value to reconcile (attach/detach).
 * @param dispatcher Forwarded to each [CompositeSeam] as the scope for its internal
 *   coroutines (scheduling only — the woven seam's thread-safety is via a lock + atomics,
 *   so it is correct under a multi-threaded dispatcher). Production default
 *   ([Dispatchers.Default]); tests inject a dispatcher derived from the test scheduler.
 * @param policy Governs the inbound [us.tractat.kuilt.core.Spool]'s capacity and overflow
 *   behaviour for each woven [CompositeSeam]. Defaults to [DeliveryPolicy.Reliable]
 *   (bounded, backpressured, lossless).
 * @param onPlyFailure Raised whenever one ply fails inside a live session — a constituent [Loom]'s
 *   `capability()`/`weave()` or a ply [Seam]'s `close()` threw while reconciling, a peer sent an
 *   inbound frame the ply could not process, or a ply refused a frame for a peer it still lists
 *   (reported once until it takes one again). The composite absorbs the failure and keeps going: the other
 *   plies still reconcile, a failed attach is retried on the next [plies] emission, and a ply whose
 *   inbound frame failed drops that frame and keeps delivering. `kuilt-core` is logger-free, so this is
 *   how that surfaces to a consumer's own logger. Best-effort and non-suspending; defaults to a silent
 *   absorb. An [Error] from the guarded operation or callback escapes unchanged, without being
 *   reported. See [PlyReconcileException].
 */
public class CompositeLoom(
    private val plies: StateFlow<List<Pair<PlyId, Loom>>>,
    private val dispatcher: CoroutineContext = Dispatchers.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val onPlyFailure: (PlyReconcileException) -> Unit = {},
) : Loom {

    /** Static convenience: a fixed ply set that never changes after `weave()`. */
    public constructor(
        plies: List<Pair<PlyId, Loom>>,
        dispatcher: CoroutineContext = Dispatchers.Default,
        policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        onPlyFailure: (PlyReconcileException) -> Unit = {},
    ) : this(MutableStateFlow(plies), dispatcher, policy, onPlyFailure)

    /**
     * Weave every ply in the current desired set and bond them into one [Seam].
     *
     * **All-or-nothing, and it leaks nothing (#1784).** Unlike a live reconciliation — where one ply
     * failing is absorbed and retried — a ply that cannot be woven *here* fails the whole `weave`: the
     * caller gets no [Seam] at all, so `onPlyFailure` never sees it and, with the fixed-list constructor,
     * there is no later list to retry from. Which is why the plies that *did* come up must not simply be
     * dropped: this method is their only holder, and `weave` throwing leaves the caller no handle to close
     * them with. So a failure closes them on the way out before rethrowing. The composite is precisely the
     * type that must not leak a transport across a failed attach.
     *
     * @throws IllegalArgumentException if the ply set is empty or names one ply twice, if the rendezvous names an id
     *   longer than 256 bytes of UTF-8, or if a ply
     *   [relays broadcasts][Reach.FLOODED]. A relaying ply added later is reported through `onPlyFailure`
     *   instead, as [PlyReconcileException.Phase.ATTACH].
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val current = plies.value
        require(current.isNotEmpty()) { "CompositeLoom desired set must be non-empty at weave()" }
        require(current.map { it.first }.toSet().size == current.size) { "duplicate PlyId" }
        // Each initial ply carries its own Loom's roles, captured from THIS snapshot alongside the seam
        // woven from it. Deliberately not looked up from `plies` later: `loom.weave` suspends and `plies`
        // is caller-mutable, so by the time the seam exists the desired set may no longer contain this
        // ply. Pairing them here makes the initial plies' roles total by construction (#1712).
        val woven = mutableListOf<InitialPly>()
        try {
            for ((id, loom) in current) {
                // Roles BEFORE the weave, as in `CompositeSeam.attachDesiredPly` and for the same reason:
                // a throwing `capability()` then has no already-woven transport to orphan.
                val roles = loom.capability().roles
                woven += InitialPly(id = id, seam = loom.weave(rendezvous.forPly(id)), roles = roles)
                if (woven.last().seam.capability.value.reach == Reach.FLOODED) throw CompositeSeam.relayingPlyRefused(id)
            }
            // Inside the try as well: the constructor starts this composite's pumps, and anything it throws
            // (a consumer seam's `selfId`/flow accessor) would otherwise orphan every transport above.
            return CompositeSeam(woven, rendezvous, plies, dispatcher, policy, onPlyFailure)
        } catch (failure: Throwable) {
            // NonCancellable and per-ply best-effort: the failure may itself BE this coroutine's
            // cancellation, and `Seam.close` suspends on any real transport — so an unshielded close would
            // throw at its first suspension point and leak the very transports being reclaimed. One ply
            // refusing to close must not stop its siblings being closed either.
            withContext(NonCancellable) {
                // Which is why the per-ply guard is `try`/`catch (Throwable)` and NOT
                // `runCatchingCancellable`: inside the shield this block's Job is parented to
                // [NonCancellable], so a `CancellationException` arriving here can only be one the
                // consumer's `close` minted itself (a close-handshake `withTimeout`), never our own.
                // `runCatchingCancellable` rethrows exactly that case — defeating the "one ply must not
                // stop its siblings" half of the paragraph above (#1803). The choice of `catch (Throwable)`
                // over `runCatchingCancellable`, and the cancellation reason, are shared with
                // `CompositeSeam.discardOrphanedPly`. Unlike that guard, this cleanup does not yet rethrow
                // an Error from a ply's close; it is swallowed here. Tracked by #2956.
                woven.forEach {
                    try {
                        it.seam.close(CloseReason.Normal)
                    } catch (_: Throwable) {
                        // Best-effort reclamation: this ply's transport is lost either way.
                    }
                }
            }
            throw failure
        }
    }

    override fun capability(): TransportCapability {
        val caps = plies.value.map { it.second.capability() }
        val roles = caps.flatMap { it.roles }.toSet()
        val availability = caps.map { it.availability }.best(
            unknown = "no ply available; some unknown",
            none = "no ply available",
        )
        // Keyed when any ply is: a ply weaves as `<composite id>.<ply id>` (plyPeerId), which stays
        // keyed under the composite's key, and a ply that does not key ids takes a keyed id as any other.
        // Always per room, whatever the plies say. The ply set changes while a room is live, and a ply
        // attached later (CompositeSeam.attachDesiredPly) weaves with the room's chosen id, so a LAN ply
        // joining a composite that read per hub would show players in two rooms one id. No fold over
        // the plies of this instant can promise what the plies of a later one will be.
        return TransportCapability(
            roles,
            availability,
            encrypted = caps.map { it.encrypted }.least(NO_PLY),
            confirmsFlush = caps.map { it.confirmsFlush }.least(NO_PLY),
            watchesPath = caps.map { it.watchesPath }.least(NO_PLY),
            reach = Reach.DIRECT,
            features = caps.map { it.features }.least(NO_PLY),
            keyedPeerIds = caps.any { it.keyedPeerIds },
            derivedIdScope = DerivedIdScope.PerRoom,
        )
    }
}

/**
 * The id the ply [ply] of a composite presenting [composite] weaves as: the composite's id, a dot,
 * and the ply's. Distinct per ply, never the composite's own, and as unlinkable as [composite] is.
 */
internal fun plyPeerId(composite: PeerId, ply: PlyId): PeerId = PeerId("${composite.value}.${ply.value}")

/**
 * The rendezvous ply [id] weaves: this one, with a chosen id carried down as [plyPeerId]. A host's
 * word to old clients goes down with it, since a ply may be a hub that has some.
 */
internal fun Rendezvous.forPly(id: PlyId): Rendezvous = renameChosenId { chosen -> plyPeerId(chosen, id) }
