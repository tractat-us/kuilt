package us.tractat.kuilt.heddle

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.LogNeedsUpdateException
import us.tractat.kuilt.raft.RaftNode
import kotlin.random.Random
import kotlin.time.Duration

// ═════════════════════════════════════════════════════════════════════════════
// The three non-monotone questions of design §9 — "the embroidery" — serialized on
// the Raft log: root mint, topology reconfiguration, and the (specified-only) fencing
// seam. Everything else in :kuilt-heddle is coordination-free cloth; the control plane
// is the only place :kuilt-raft appears (normative invariant §10.13).
// ═════════════════════════════════════════════════════════════════════════════

/**
 * One control-plane act, proposed to the Raft log and applied — in log order — on every peer
 * (design §9). `internal` wire type — consumers drive it through the [GovernedHeddleNode] verbs.
 *
 * A mint carries **no** [MintId]: identity is derived from the act's [ControlEnvelope.requestKey]
 * ([HeddleControlPlane]), which is unique per logical act and stable across a retry — so a distinct
 * act never collides (no silent mint loss) and a retry never double-mints.
 */
@Serializable
internal sealed interface ControlCommand {
    /**
     * Introduce root supply at [root]: credit [holder] with [amount] units (§9 #1).
     *
     * [root] rides the **committed bytes** rather than being read from the applying peer's local
     * configuration, for the same reason [ControlEnvelope.proposer] does: every input to a gate must
     * be a function of the log prefix, or two peers decide one index differently. A peer configured
     * with a divergent root therefore proposes a `Mint` that *every* peer — itself included —
     * refuses identically, instead of quietly seeding a second tree in its own projection (#1751).
     *
     * Refused when the projection already carries supply at a **different** root: one ledger
     * describes one tree, and admitting the second mint is what would produce the
     * [LedgerConflict.MultipleRoots] state.
     */
    @Serializable
    data class Mint(val root: GroupId, val holder: ReplicaId, val amount: Long) : ControlCommand

    /** Introduce a new attachment generation ([EntitlementLedger.prepare]); idempotent per id. */
    @Serializable
    data class Prepare(val record: AttachmentRecord) : ControlCommand

    /** Open delegation across [edge] ([EntitlementLedger.activate]) — the reshape serialization point (§9 #2). */
    @Serializable
    data class Activate(val edge: AttachmentId) : ControlCommand

    /** Stop new delegation across [edge] ([EntitlementLedger.close]); idempotent from closing. */
    @Serializable
    data class Close(val edge: AttachmentId) : ControlCommand

    /**
     * Retire a drained [edge] ([EntitlementLedger.retire]); gated on the log-order lifecycle being
     * CLOSING. [witness] is the proposer's observed drain witness for [edge] (its counter slots),
     * carried so the committed RETIRED patch ships the drained counters — a governed projection has
     * empty counters, so without it a laggard would transiently false-fire [LedgerConflict.ClosureViolation].
     * A witness carrying forgotten edges does not decode ([ReplicatedLedgerSerializer]), so the entry
     * reads as unreadable rather than reaching the projection's `piece`.
     */
    @Serializable
    data class Retire(
        val edge: AttachmentId,
        @Serializable(with = ReplicatedLedgerSerializer::class) val witness: EntitlementLedger? = null,
    ) : ControlCommand

    /**
     * Reconcile the budget stranded on RETIRED inbound edges of [child] onto its single live inbound
     * edge — the conserving recovery for the advisory-retire race (design §9 #3, §5.4; issue #1665).
     *
     * **It carries a child and nothing else.** The proposer sends **no magnitudes at all**: the patch
     * is *derived at apply time* from the per-peer finals the §6.2 fence recorded in the log
     * ([QuiesceAck]) and from the control plane's own accumulated relocation state
     * ([FenceState.relocations]). Both inputs are functions of the committed log prefix, so every peer
     * derives the identical patch and the magnitude is itself a consensus fact — which is exactly what
     * retires #1669's "not a safety fence — magnitudes are read from this possibly stale view" caveat
     * (`docs/heddle-ledger-relocation-design.md` §6.2 step 4). Consensus here confers *correctness*,
     * not merely agreement.
     *
     * Refused, deterministically, when: [child] has no unique live inbound edge; a RETIRED inbound edge
     * does not share the live edge's **parent** (§5.2's telescoping precondition — see [reconcile]);
     * any of its RETIRED inbound edges is not under a committed [Quiesce]; any quiesced edge is missing
     * an ack from the set enrolled at that barrier's commit index; nothing is left to move (already
     * reconciled); or a replica's acked finals leave it net-negative on a stranded edge (the
     * transfer-tangle carve-out).
     */
    @Serializable
    data class Reconcile(val child: GroupId) : ControlCommand

    /**
     * Open the §6.2 barrier over [edge]: from the moment a peer applies this, [edge] is locally
     * unwritable there, and the peer answers with its own [QuiesceAck]
     * (`docs/heddle-ledger-relocation-design.md` §6.2 step 1–2).
     *
     * Gated — like [Retire] — on the **log-order** lifecycle: [edge] must be RETIRED. Idempotent, and
     * a re-applied `Quiesce` deliberately re-fires the barrier, because that is what a restarted peer
     * replaying the log needs in order to re-ack (§6.5 residual 2).
     *
     * ## Why a barrier and not a causal-stability wait
     *
     * `Quilter`'s stable cut proves every write *that existed when the frontier was taken* has been
     * delivered. It says nothing about a write that does not exist yet — and log apply is per-peer
     * asynchronous, so at the instant such a wait passes, a peer that has not yet applied the barrier
     * can still create a *new* charge against the dead edge from an uncompleted local reservation
     * (reservations are local, unreplicated state). "This edge is final" is a promise about the
     * **future**, and only the promiser can make it. So the fence collects a per-peer acknowledgment,
     * not a frontier (§6.1).
     */
    @Serializable
    data class Quiesce(val edge: AttachmentId) : ControlCommand

    /**
     * [replica]'s promise that it will never author another slot on [edge], carrying the [finals] it
     * authored there (§6.2 step 2–3). Recorded in log-pure fence state; re-acks join by per-slot max,
     * so a late anti-entropy recovery can only ever *raise* a final.
     *
     * **Self-service only**, applied iff the act's [ControlEnvelope.proposer] *is* [replica] — the same
     * asymmetry [Depart] carries, and for the same reason (§6.1): an ack shrinks what the barrier is
     * still waiting for, which asserts a fact about the acking replica's own future writes. Letting a
     * third party assert it would let the survivors declare a peer done while it still holds an
     * unreplicated reservation crossing [edge] — completing a fence without a promise it needed, which
     * is finding 2 through a side door.
     *
     * Refused when [edge] is not under a committed [Quiesce]: an ack for an unbarriered edge promises
     * nothing, because the acking peer never marked the edge unwritable.
     */
    @Serializable
    data class QuiesceAck(
        val edge: AttachmentId,
        val replica: ReplicaId,
        val finals: SlotFinals,
    ) : ControlCommand

    /**
     * Add [replica] to the **log-known roster** — the set a fence quantifies its acks over
     * (`docs/heddle-ledger-relocation-design.md` §6.2; [EnrolledRoster]). Idempotent per replica.
     *
     * Any peer may enroll any replica: enrolling only ever **enlarges** the quantifier, so the
     * error direction is a barrier that refuses (or waits) — never one that completes without a
     * promise it needed. The reverse act, [Depart], is restricted for exactly that reason.
     */
    @Serializable
    data class Enroll(val replica: ReplicaId) : ControlCommand

    /**
     * Remove [replica] from the log-known roster — **self-service only**: applied iff the act's
     * [ControlEnvelope.proposer] *is* [replica]. Departing **shrinks** the quantifier, so it is a
     * promise about the future ("I will never author another slot") and, per §6.1, only the
     * promiser can make it. Third-party removal of a peer's authority is the unshipped
     * [RevocationSeam]'s problem (§6.5 residual 1), not this command's. Idempotent per replica.
     *
     * Departing reclaims **nothing**: the replica's holdings and earmarks stay exactly where they
     * are (`heddle-design.md` §8.1 — v1 ships no automatic reclamation).
     */
    @Serializable
    data class Depart(val replica: ReplicaId) : ControlCommand
}

/**
 * The wire framing for one act: the [command], a [requestKey] that is **unique per logical act and
 * stable across a retry** (design §9 exactly-once), and the [proposer] that submitted it. The apply
 * loop dedups on the key, and a mint derives its [MintId] from it — so a retried act is applied at
 * most once and distinct acts never collide, restart-safe.
 *
 * [proposer] is carried on the wire rather than inferred locally so that a proposer-sensitive gate
 * — [ControlCommand.Depart]'s self-service rule — stays a **deterministic function of the log
 * prefix**: every peer reads the same proposer out of the same committed bytes. It is self-asserted,
 * which matches the module's crash-fault (not Byzantine) trust model, the same model the Raft log
 * itself assumes.
 */
@Serializable
internal data class ControlEnvelope(
    val requestKey: String,
    val command: ControlCommand,
    val proposer: ReplicaId,
)

/**
 * The outcome of a committed control act, keyed to the log [index] it committed at. Because every
 * peer applies the committed log against a **log-pure projection** (see [HeddleControlPlane]), every
 * peer derives the **same** outcome for a given index — the proposer reads back its own act's outcome.
 */
public sealed interface ControlOutcome {
    /**
     * The Raft log index this act committed at, [NOT_COMMITTED] for an act refused before it reached
     * the log, or [COMMIT_UNKNOWN] when this peer cannot say ([Indeterminate]). A mint refused because
     * an earlier run under a reused incarnation holds its key answers [NOT_COMMITTED] if it was refused
     * before proposing, and otherwise its own entry's index: it was written there, and deduped against
     * the key the earlier entry holds.
     */
    public val index: Long

    /** The act was admitted and applied to the log-order control state (and published to the data plane). */
    public data class Applied(override val index: Long) : ControlOutcome

    /**
     * The act was **refused** — it lost an overlapping-reshape race, its precondition no longer held
     * once ordered, or it was refused locally before proposing (a non-drained retire, or a peer whose
     * control log has already stopped, see [GateClosed.Reason.LogStopped]). The entitlement state is untouched; the loser is
     * surfaced as a structured [conflict], never silently dropped and never resolved by a clock
     * (design §4.6, §9). Retrying is safe, because this act will never take effect.
     */
    public data class Conflict(override val index: Long, public val conflict: ControlConflict) : ControlOutcome

    /**
     * **This peer cannot say what became of the act.** It was proposed, and before this peer saw it
     * apply, its control log stopped, for the reason [halt] names. It applies nothing past that point, so
     * it cannot see the act's own entry, which sits later in the log.
     *
     * That entry can still commit, or already has, and a peer that can read the log will apply it. So
     * this is not a refusal, and it is a separate type so that code retrying on [Conflict] does not
     * retry on it. A fresh call is a new logical act: a mint retried elsewhere after this answer can
     * mint twice. Resubmit only once a read on a peer that can still apply the log shows the act did
     * not land.
     *
     * @property halt what stopped this peer's log, the same reason its write gate reports from then on. After a
     *   [GateClosed.Reason.NeedsUpdate] the gate can open again. The answer stays, and the act may still apply here then.
     */
    public data class Indeterminate(public val halt: GateClosed.Reason.LogStopped) : ControlOutcome {
        override val index: Long get() = COMMIT_UNKNOWN
    }

    public companion object {
        /** [index] sentinel for an act refused locally, so it never reached the log and never will. */
        public const val NOT_COMMITTED: Long = -1L

        /** [index] sentinel for an [Indeterminate] act, which may or may not have a log index by now. */
        public const val COMMIT_UNKNOWN: Long = -2L
    }
}

/** Why a serialized (or locally pre-checked) control act was refused (see [ControlOutcome.Conflict]). */
public sealed interface ControlConflict {
    /**
     * An [ControlCommand.Activate] that would give [child] a **second live inbound generation**:
     * [incumbent] is already live (ACTIVE/CLOSING) in the log-order state when the log reached
     * [rejected]. This is the overlapping-reshape loser — the log picked [incumbent], so [rejected]
     * is refused (design §5.2, §10.11). Because the decision reads log-order state, every peer
     * derives it identically, so the rejected generation never enters any peer's replicated ledger.
     */
    public data class DualInbound(
        public val child: GroupId,
        public val incumbent: AttachmentId,
        public val rejected: AttachmentId,
    ) : ControlConflict

    /**
     * A serialized act whose precondition no longer held once ordered — an activate/close of an
     * unknown/divergent or retired edge, a retire of a non-CLOSING edge, or a retire refused
     * **locally** because the edge is not drained (retiring a non-drained edge would strand its
     * outstanding entitlement, since a RETIRED edge is no longer on the live lineage the data plane
     * drains through). Also any act a peer refuses because its control log has already stopped
     * ([GateClosed.Reason.LogStopped]), and a mint whose key an earlier run under a reused incarnation already used
     * (`heddleGoverned`'s `incarnation`). The [reason] is a diagnostic string.
     */
    public data class Refused(public val reason: String) : ControlConflict

    /**
     * A [ControlCommand.Prepare] or [ControlCommand.Activate] that would leave [parent]'s children
     * with a weight set a pick cannot do arithmetic on: a product of their weights would leave
     * `Long`, and every pick at [parent] would then throw, or the set is so fine that one full lease
     * can carry a child past its ceiling before a rebase is due, where the ledger's virtual-time
     * reads saturate (#3353).
     * Any denominator above 30,719 is, at any lease size, since the rule is sized for the largest
     * lease, [LocalHeddle.MAX_RESERVATION]; staying below it is necessary, not sufficient. A
     * `Prepare` is refused when [edge]'s own weight fails alone; an `Activate` when it fails beside the children already
     * active at [parent]. Every peer decides it on the same log-pure state, so every peer refuses.
     */
    public data class WeightBudget(public val parent: GroupId, public val edge: AttachmentId) : ControlConflict
}

/**
 * The seam the control plane uses to **publish an approved act into the data-plane replicated
 * ledger** (the [Quilter][us.tractat.kuilt.quilter.Quilter]) so data-plane consumers converge. The
 * governed node backs this with its Quilter; tests back it with a plain in-memory holder.
 *
 * Publication is one-directional: the accept/refuse **decision** is made upstream against the
 * control plane's own log-pure projection, never against whatever the Quilter has gossip-merged. A
 * rejected act is never published, so it never enters any Quilter and never gossips out.
 *
 * Two halves, because the control plane writes holding its lock and nothing a consumer wrote may run
 * under it (#4165): [write] changes the ledger and resumes nobody, and [publish] shows the ledger's
 * collectors what changed, with no lock held, after every apply.
 */
internal interface ControlLedgerSink {
    /**
     * Write an approved control patch into the data-plane replicated ledger. Called under the control
     * lock, so it publishes nothing: a collector it resumed would run under that lock.
     */
    fun write(patch: Patch<EntitlementLedger>)

    /**
     * Publish what this apply wrote: [write]'s patches, and the charges [ControlBarrierSink.quiesce]
     * re-homed, which reach the same ledger. Called after every apply, with no lock held, before the
     * apply's other effects, so a caller its completion resumes reads what its act wrote.
     */
    fun publish()
}

/**
 * The seam the control plane uses to tell the **node** that the log-known roster admitted a
 * participant, so the node can take its local, non-replicated effects — re-attaching the liveness
 * detector of a peer that had been declared lost (#1652). The governed node backs this with
 * [HeddleNode.remonitorOnEnrollment]; tests back it with a recorder.
 *
 * Deliberately one act, not two. A *departure* fires nothing: a departed peer's entitlement stays
 * stranded exactly as a crashed peer's does (`heddle-design.md` §8.1), so it must keep counting
 * toward the §8.2 bound — dropping it from the node's roster on `Depart` would understate the
 * bound at the moment its divergence risk is highest.
 *
 * The effect is strictly downstream: nothing the node does here feeds back into a control-plane
 * gate, so the roster stays a pure function of the log.
 */
internal fun interface ControlMembershipSink {
    /** A committed `Enroll` for [replica] — fired on **every** applied act, idempotent ones included. */
    fun enrolled(replica: ReplicaId)
}

/**
 * The seam the control plane uses to run the **§6.2 step-2 peer-local barrier** — the load-bearing
 * half of the relocation fence (`docs/heddle-ledger-relocation-design.md` §6.2).
 *
 * On applying a committed [ControlCommand.Quiesce], the peer must, **atomically with respect to its
 * own mutator execution** (one lock — this is a stated implementation obligation, not an
 * optimisation):
 *
 *  1. mark the edge locally unwritable, so a later captured-path completion re-homes its charge to
 *     the child's live inbound generation instead of charging the dead edge; and
 *  2. read its own authored base slots there and return them as [SlotFinals].
 *
 * The atomicity is what defeats the barrier-vs-completion race the adversarial review found (§11
 * finding 2). If the two steps could interleave with a completion, a charge could land *after* the
 * read and *before* the mark — authored on a slot the peer has just declared final, and therefore
 * invisible to the relocation that drains the edge to zero headroom. The result is a permanently
 * unclearable [LedgerConflict.PerEdgeSafety]. The node backs this with `HeddleNode.quiesceLocally`,
 * which does both under its single mutator lock; tests back it with a recorder.
 */
internal fun interface ControlBarrierSink {
    /** Mark [edge] locally unwritable and return this peer's own final base slots on it. */
    fun quiesce(edge: AttachmentId): SlotFinals
}

private val logger = KotlinLogging.logger("us.tractat.kuilt.heddle.HeddleControlPlane")

/**
 * The Raft-backed control plane of design §9. It proposes each act to the [raft] log and, on the
 * committed-log apply loop that runs on **every** peer, applies the act — in log order — against a
 * **private log-pure control-state projection** it owns, then publishes the approved patch into the
 * data-plane [sink].
 *
 * ## Why a private projection, and why it is the crux of consensus safety
 *
 * The projection ([projection]) is a [EntitlementLedger] mutated **only** by [applyEntry], applying
 * committed commands in index order. Every accept/refuse gate — the dual-inbound check, the lifecycle
 * checks — reads **only** the projection. It is therefore a deterministic function of the log prefix,
 * so every peer derives the same outcome for a given index (Raft §5.4.3 State Machine Safety).
 *
 * This is deliberate and load-bearing. The data-plane Quilter is a CRDT whose `lifecycle`
 * max-register merges anti-entropy traffic from peers on an independent transport at an independent
 * rate — so its state at the moment a command is applied is **not** a function of the log prefix (it
 * can already carry max-merged effects of *later* log entries applied elsewhere). Gating on that
 * merged state would make apply non-deterministic: a peer replaying [RaftNode.committedFrom] after
 * its Quilter had merged the converged state could approve an activate that an in-order peer refused,
 * creating the exact [LedgerConflict.DualActiveInbound] quarantine H5 exists to prevent. Refusing to
 * merge ahead is impossible; refusing to **gate** on merge-ahead is the fix. Because the loser is
 * decided on the log-order projection, its patch is never published — a rogue activation never enters
 * **any** Quilter.
 *
 * ## Exactly-once
 *
 * Each act carries a [ControlEnvelope.requestKey] unique per logical act and stable across a retry:
 * `self#incarnation#seq` for a mint, and the same plus a per-run [runNonce] for every other act
 * (#3057). The apply loop dedups on it ([applied]), and a mint derives its [MintId] from it — so a
 * distinct act never collides (no silent mint loss) and a retry never double-mints.
 * [submit] retries on [LeadershipLostException] reusing the same key + Raft `requestId`, and can be
 * bounded by a timeout.
 *
 * **[incarnation] must be fresh per process incarnation, for the sake of mints.** A mint's key is
 * `self#incarnation#seq` with no nonce, so that its [MintId] — and with it the ledger — is the same
 * in two identical runs. Two runs that reuse the same [incarnation] therefore draw the same mint
 * keys. The node cannot self-generate this without durable storage or true entropy, so the caller
 * injects it ([heddleGoverned]) — a boot id, a persisted monotonic epoch, or a UUID. Never derive it
 * from a test-seedable `Random`. Every other act carries [runNonce], so reuse cannot touch it.
 *
 * Reuse is caught where it can be seen, and refused with a [ControlConflict.Refused] naming the key,
 * logged as an error: a mint whose freshly drawn key is already in [applied], and a waiting mint
 * whose key is first applied by an entry carrying a different command, or by one [raft] proves this
 * run did not propose ([RaftNode.mayHaveProposed], #3731). The second catches an *identical* mint
 * issued at the same sequence number before replay reaches the earlier entry, since a new process
 * draws a new `ClientIdentity.Auto` client id. Under a durable client id, or a [RaftNode] that keeps
 * the default, Raft cannot tell the runs apart, and that identical mint is resolved by the earlier
 * entry and mints once. That errs toward too little supply, never too much.
 *
 * ## The write gate moves here, not in the caller
 *
 * [writeGateClosedBecause] moves when the apply loop applies this instance's own `Enroll(self)` or
 * `Depart(self)`, in the same locked step as the entry itself. A caller that is cancelled or times
 * out after its entry applied never resumes, and [submit] tells it not to resubmit once a read shows
 * the act landed, so a gate moved by the caller's continuation would stay wrong for good (#2921). It
 * also makes the gate follow log order with no index bookkeeping, because that is the order this loop
 * runs in.
 *
 * Which entries count is decided by membership of [ownGateActs], never by reading the key's text.
 * The gate must open only on *this run's* enroll, and a run's own acts cannot be recognised by the
 * `self#incarnation#` prefix: that rests on [incarnation] being fresh, which nothing enforces, and a
 * reused one would let replay open the gate of a node that never enrolled. For the same reason these
 * two acts carry [runNonce] in their key, as every act but a mint now does, so an older run's act
 * cannot share a key with this run's even under a reused [incarnation]. Without it, the normal boot
 * (enroll first, sequence number 0, replay still behind) would be resolved by the old entry, opening
 * the gate with later barriers unreplayed.
 *
 * ## The log is dedicated to this control plane, and an entry it cannot read stops it
 *
 * The control log is a consensus log, so a peer that cannot read one of its entries cannot know the
 * true control state. Scheduling from what happened to decode is how a conservation break arrives by
 * a second route, so [applyEntry] halts there: no later entry applies, and [submit] refuses from then
 * on. The reason latches in [writeGateClosedBecause] and outranks enrollment (#1738). Recovery is a
 * build that can read the entry, or starting the group on a fresh log; there is no migrator. A restart
 * alone replays to the same entry and halts again.
 *
 * ## Raft can stop the log too, and go on again
 *
 * Raft gives this plane nothing from the first entry on that this build's Raft is too old to read ([RaftNode.needsUpdate]). [noteNeedsUpdate]
 * treats that as a halt: it shuts the gate and releases every caller that waits, since an act can commit behind such an entry and never arrive
 * here. This is the one move of the gate outside the apply loop, and it lies over [closedBecause] rather than in it. So what Raft still delivers
 * from before the entry applies as usual, and moves the gate underneath.
 *
 * **It ends when Raft says so, and the gate is then what the log says.** Raft takes `needsUpdate` back only when another leader has replaced the
 * entry, so it was never committed. Nothing was skipped: the log goes on at the next index after the last one applied here, and this peer was
 * only behind, as any follower can be with its gate open. A quiesce mark or a departure that it has yet to see arrives in log order, as it always does.
 *
 * Nothing is stepped over, including bytes heddle never wrote: this plane cannot tell those from an
 * act it has lost the means to read, so it does not try. Raft's own no-ops and membership entries
 * never reach it, because raft withholds them as [Committed.Internal].
 *
 * @param membership the seam the node's local enrollment effects ride ([ControlMembershipSink]).
 * @param barrier the seam the §6.2 step-2 peer-local quiesce barrier runs on ([ControlBarrierSink]).
 *   Required, never defaulted: it gates a functional code path (the fence's whole safety argument),
 *   and a silent no-op default would have a peer answer a barrier it never actually applied.
 * @param gateMoved called each time [writeGateClosedBecause] changes, after the apply that moved it
 *   and with no lock held: the data plane's retry signal for a wait that watches the gate (#3807).
 *   Required, never defaulted, for the reason [barrier] is: a no-op would leave a waiter queued past
 *   a `depart` it must be refused at.
 * @param initial the projection's initial state — the same ledger the data-plane node bootstraps from.
 * @param nextIndex the first log index to replay from — `1` for a fresh node ([RaftNode.committedFrom]
 *   replays from the start with no gap; replay-0 `committed` would miss an act committed before subscription).
 */
internal class HeddleControlPlane(
    private val raft: RaftNode,
    private val self: ReplicaId,
    private val scope: CoroutineScope,
    private val sink: ControlLedgerSink,
    private val membership: ControlMembershipSink,
    private val barrier: ControlBarrierSink,
    private val gateMoved: () -> Unit,
    initial: EntitlementLedger,
    private val incarnation: String,
    nextIndex: Long = 1L,
) {
    private val lock = ControlLock()

    /** The log-pure control-state projection — mutated ONLY by [applyEntry], in index order. */
    private var projection: EntitlementLedger = initial

    /**
     * The log-known roster (§6.2 prerequisite), held **beside** the projection rather than inside
     * its ledger — the projection's counters must stay empty for the lifecycle gates to keep
     * working. Mutated ONLY by [applyEntry], in index order, so it is log-pure by the same argument.
     */
    private var roster: EnrolledRoster = EnrolledRoster.before(nextIndex)

    /**
     * The relocation fence (§6.2 step 3) — held beside the projection for the same reason the
     * [roster] is, and log-pure by the same argument: mutated ONLY by [applyEntry], in index order.
     */
    private var fence: FenceState = FenceState.EMPTY

    /**
     * Why this peer may not author entitlement, or `null` when it may. Written ONLY by [applyEntry],
     * under [lock], in index order; read without the lock so the data plane's `reserve` and `schedule`
     * never wait on an apply in progress. Once it holds a [GateClosed.Reason.UnreadableControlEntry]
     * it never moves again, because [applyEntry] applies nothing further. [writeGateClosedBecause] is what a caller sees.
     */
    private val closedBecause = atomic<GateClosed.Reason?>(GateClosed.Reason.AwaitingEnrollment)

    /** [RaftNode.needsUpdate] as this plane has acted on it. Written only by [noteNeedsUpdate], under [lock]. */
    private val needsUpdate = atomic(false)

    /**
     * The keys of `Enroll(self)` and `Depart(self)` acts this instance issued and has not yet seen
     * apply. In memory only, so replay cannot match it by construction. An entry deliberately outlives
     * the caller that issued it: a cancelled or timed-out call's proposal may still commit, and the
     * gate has to move when it does. One that never commits costs one string per abandoned call.
     */
    private val ownGateActs = HashSet<String>()

    /**
     * Fresh per instance and never derived from a seedable generator: the same requirement as
     * [incarnation], met here without trusting a caller. It only has to tell one run of this replica
     * from another, so it goes on every key except a mint's (#3057). None of those acts lands a key
     * in the ledger, so nothing stops being reproducible. A mint's [MintId] is derived from its key,
     * so a mint keeps `self#incarnation#seq` and a ledger's contents stay reproducible between runs.
     */
    private val runNonce: String = Random.nextLong().toULong().toString(radix = 16).padStart(16, '0')

    /** In-flight local submits awaiting their committed outcome, keyed by requestKey. */
    private val pending = HashMap<String, PendingAct>()

    /**
     * Dedup table: requestKey → the outcome it applied at (exactly-once under retry / re-commit).
     * Grows with the number of *distinct committed control acts* — never with data-plane traffic —
     * so it is bounded in practice for a low-frequency control plane. (Windowed pruning by a
     * client-session watermark, à la Raft's ClientSessionTable, is a future refinement.)
     */
    private val applied = HashMap<String, ControlOutcome>()

    private var seq: Long = 0L

    /**
     * The specified-but-unshipped `readIndex()`-fenced revocation seam (design §9 #3). Defined so a
     * later reclamation feature has its extension point; v1 reclaims nothing (part of #1602).
     */
    val revocation: RevocationSeam = FencedRevocationSeam(raft)

    init {
        scope.launch { raft.needsUpdate.collect(::noteNeedsUpdate) }
        scope.launch {
            raft.committedFrom(nextIndex).collect { committed ->
                when (committed) {
                    is Committed.Entry -> applyEntry(committed.entry)
                    // Raft's own bookkeeping (§5.4.2 no-op, §6 config) — no control payload to project.
                    // The marker exists so a folding consumer's applied prefix can cross the index
                    // (#1718); this projection tracks control state, not an index, so it ignores it.
                    is Committed.Internal -> Unit
                    // v1 does not publish snapshots to raft (compaction disabled — see heddleGoverned),
                    // so no Install ever arrives. If one does, a RaftNode compacted below an
                    // unreplayed control entry — the projection would silently continue from a wrong
                    // state, so fail loud rather than diverge (repo fail-fast discipline).
                    is Committed.Install -> error(
                        "HeddleControlPlane received a Committed.Install (log compacted below an " +
                            "unreplayed control entry) — give the control plane a dedicated, " +
                            "non-compacting Raft node (design §9).",
                    )
                }
            }
        }
    }

    /** Why this peer's write gate is closed, or `null` when it is open (see the class KDoc). */
    val writeGateClosedBecause: GateClosed.Reason?
        get() {
            val byTheLog = closedBecause.value
            val tooOld = needsUpdate.value && byTheLog !is GateClosed.Reason.UnreadableControlEntry
            return if (tooOld) GateClosed.Reason.NeedsUpdate else byTheLog
        }

    /** Whether this thread is inside the control lock: a test's witness. */
    fun isLockHeldByThisThreadForTest(): Boolean = lock.isHeldByThisThread()

    /** The log-order control state as applied so far — test/inspection support (never the Quilter). */
    fun projectionSnapshot(): EntitlementLedger = lock.withLock { projection }

    /**
     * The design §9 #3 **leader-authority fence** for a recovery decision: confirm this node still holds
     * a voter quorum at its term via [RaftNode.readIndex] before it computes and proposes a
     * reconciliation from its data-plane view, so a partitioned ex-leader can never drive recovery from
     * stale authority (the same deposed-leader-cannot-pass-the-fence mechanism the coordinated path
     * uses). Throws [us.tractat.kuilt.raft.NotLeaderException] on a non-leader/deposed proposer.
     *
     * **Scope — authority, not magnitude, and no longer load-bearing for relocation.** This fences the
     * *log-order authority* of a decision; it cannot fence the freshness of the gossip-replicated
     * data-plane counters, which ride an independent transport and are not in the log. Relocation used
     * to depend on that freshness (the Wall-A residual) and no longer does: its magnitude is derived at
     * apply time from log-recorded per-peer acks (§6.2 step 4), so a stale or deposed proposer's
     * `Reconcile` is refused or correctly derived regardless. Keep this as a **cheap pre-propose
     * courtesy** — it still keeps recovery driven from a node holding quorum — not as the fence.
     */
    suspend fun fenceReadIndex(): Long = raft.readIndex()

    /**
     * The log-known roster as applied so far — an immutable value, so the caller holds a consistent
     * snapshot including its [EnrolledRoster.appliedIndex] and can ask [EnrolledRoster.enrolledAt]
     * for the set as of any index in that prefix.
     */
    fun rosterSnapshot(): EnrolledRoster = lock.withLock { roster }

    /**
     * The replicas a `Reconcile` is still waiting on before it can drain [edge] — the enrolled set at
     * the barrier's commit index, minus those that have acked. `null` when [edge] is not under a
     * committed [ControlCommand.Quiesce] at all; empty when the fence over [edge] is complete.
     *
     * **Deliberately hostage to every enrolled peer.** A down peer is exactly the peer that may hold
     * an unreplicated reservation crossing [edge], so it is the one whose promise the barrier cannot
     * do without (§6.5 residual 1). Answering "close enough" for a slow peer reintroduces finding 2
     * directly — this read exists so an operator can *see* whom the fence is waiting on, never so a
     * caller can decide to proceed without them.
     */
    fun pendingAcks(edge: AttachmentId): Set<ReplicaId>? = lock.withLock {
        val at = fence.quiesceIndex(edge) ?: return@withLock null
        fence.pendingAcks(edge, roster.enrolledAt(at))
    }

    /**
     * Propose [command], suspend until it commits (or is deduped), and return the outcome the apply
     * loop recorded. Retries on [LeadershipLostException] with the **same** requestKey + Raft
     * `requestId`, so a leader step-down mid-flight never double-applies. If [timeout] is non-null the
     * await is bounded, so a leader *crash* surfaces as a timeout instead of hanging.
     *
     * **Outcome-unknown on timeout.** A [timeout] cancels the *await*, not the proposal: the act may
     * still commit afterwards. A fresh [submit] call draws a *new* requestKey, so a caller retry after a
     * timeout is a **new logical act** (a retried mint can double-mint). Exactly-once across a timeout is
     * a caller concern — resubmit only if a subsequent read shows the first act did not land.
     *
     * Applied effects do not depend on the caller resuming. That includes the write gate: a caller that
     * gave up on an `Enroll(self)` or `Depart(self)` needs no repair, whether the entry applied before
     * the timeout or commits after it (see the class KDoc).
     *
     * **Halted.** Once this peer's log has stopped, at an entry it cannot read or because Raft needs an update, this answers a
     * [ControlOutcome.Conflict] at [ControlOutcome.NOT_COMMITTED] without proposing, so that answer
     * means the act was never written. A call registered before the halt gets
     * [ControlOutcome.Indeterminate] instead, once its proposal returns: its act may still commit, and
     * nothing past the unreadable entry applies here, so this peer cannot say.
     */
    suspend fun submit(command: ControlCommand, timeout: Duration? = null): ControlOutcome {
        val movesGate = movesOwnGate(command)
        val deferred = CompletableDeferred<Resolution>()
        // One step against [releaseWaiting], which holds the same lock: a call either sees the halt here and
        // writes nothing, or is registered in time to be released. Split in two, a call
        // could pass the check and then register after the halt, with nothing left to complete it.
        val (key, requestId) = lock.withLock {
            stopped()?.let { return refusedAsHalted(it) }
            val base = "${self.value}#$incarnation#$seq"
            val k = if (command is ControlCommand.Mint) base else "$base#$runNonce"
            if (movesGate) ownGateActs += k
            val r = seq
            seq++
            // This instance has never issued [k], so an applied entry under it is an earlier run's,
            // under a reused incarnation. Only a mint's key can meet one, since the rest carry the nonce.
            applied[k]?.let { prior -> return refusedAsReused(k, prior.index, ControlOutcome.NOT_COMMITTED) }
            pending[k] = PendingAct(command, deferred)
            k to r
        }
        try {
            val bytes = ControlLogCodec.encode(ControlEnvelope(key, command, self))
            // The timeout spans BOTH the propose and the apply-await, so a leader *crash* (a forwarded
            // proposal that never commits and never rejects) surfaces instead of hanging forever.
            suspend fun proposeAndAwait(): ControlOutcome {
                val own = when (val proposed = proposeWithRetry(bytes, requestId)) {
                    is Proposed.At -> proposed.index
                    // Nothing was written, unless a try before this one was.
                    is Proposed.NeedsUpdate ->
                        return if (proposed.mayBeWritten) ControlOutcome.Indeterminate(GateClosed.Reason.NeedsUpdate) else refusedAsHalted(GateClosed.Reason.NeedsUpdate)
                }
                return when (val resolution = deferred.await()) {
                    is Resolution.Decided -> resolution.outcome
                    // Written at its own index, and deduped there against the key the older entry holds.
                    is Resolution.KeyHeldBy -> refusedAsReused(key, resolution.heldAt, own)
                }
            }
            return if (timeout == null) proposeAndAwait() else withTimeout(timeout) { proposeAndAwait() }
        } finally {
            lock.withLock { pending.remove(key) }
        }
    }

    /** Only this replica's own enroll and depart move its gate; a third party's enroll of it proves nothing. */
    private fun movesOwnGate(command: ControlCommand): Boolean = when (command) {
        is ControlCommand.Enroll -> command.replica == self
        is ControlCommand.Depart -> command.replica == self
        else -> false
    }

    /** Propose [bytes] and say where it committed, or that Raft is too old for its log to propose at all. */
    private suspend fun proposeWithRetry(bytes: ByteArray, requestId: Long): Proposed {
        var attempts = 0
        while (true) {
            try {
                return Proposed.At(raft.propose(bytes, requestId).index)
            } catch (e: LeadershipLostException) {
                // A forwarded proposal was rejected by a stepping-down leader; retry on the next leader
                // with the SAME requestId (Raft §8 dedup) and requestKey (apply-side dedup) — exactly-once.
                if (++attempts >= MAX_PROPOSE_RETRIES) throw e
            } catch (_: LogNeedsUpdateException) {
                // This try sent nothing. One before it was with a leader that stepped down, and may yet commit.
                return Proposed.NeedsUpdate(mayBeWritten = attempts > 0)
            }
        }
    }

    /** Whether the apply loop has halted for good, at an entry it cannot read. */
    private fun halted(): Boolean = closedBecause.value is GateClosed.Reason.UnreadableControlEntry

    /** Why nothing new reaches this peer from the log, or `null` when it does. */
    private fun stopped(): GateClosed.Reason.LogStopped? = writeGateClosedBecause as? GateClosed.Reason.LogStopped

    private fun refusedAsHalted(halt: GateClosed.Reason.LogStopped): ControlOutcome =
        ControlOutcome.Conflict(
            ControlOutcome.NOT_COMMITTED,
            ControlConflict.Refused(
                when (halt) {
                    is GateClosed.Reason.UnreadableControlEntry ->
                        "control log halted at the unreadable entry at index ${halt.index} " +
                            "(format version ${halt.version}): this peer applies nothing past it"
                    GateClosed.Reason.NeedsUpdate ->
                        "the control log holds an entry from a newer kuilt that this one's Raft cannot read: update this app"
                },
            ),
        )

    /**
     * Refuse an act whose [key] an earlier run of this replica already used, which only a reused
     * [incarnation] can cause (#3057), and log it as the caller bug it is. [heldAt] is the index of
     * the entry holding the key, and [index] what the answer reports: [ControlOutcome.NOT_COMMITTED]
     * when the act was never proposed, or the index of the act's own entry when it was, since that
     * entry is deduped against the key held at [heldAt]. Either way the act never takes effect. No
     * throwable exists to attach: nothing failed.
     */
    private fun refusedAsReused(key: String, heldAt: Long, index: Long): ControlOutcome {
        val reason = "request key $key is already held by the entry at index $heldAt, written by an earlier " +
            "run under the reused incarnation \"$incarnation\": this act never takes effect. " +
            "Each process incarnation needs a fresh incarnation value"
        logger.error { "[heddle:${self.value}] REFUSED a control act: $reason" }
        return ControlOutcome.Conflict(index, ControlConflict.Refused(reason))
    }

    /**
     * Complete the call waiting on [envelope]'s key, if this instance has one, with [outcome]. The
     * waiting call is resolved by the first entry under its key. When that entry carries a different
     * command, or [fromThisRun] is `false` because Raft can prove it was proposed under a client id
     * this instance never held, it is an earlier run's, under a reused incarnation. The call is then
     * told the key is held rather than handed someone else's outcome, and [submit] refuses it at its
     * own entry's index. Only a mint can get here that way, since every other key carries the nonce.
     *
     * [fromThisRun] is [RaftNode.mayHaveProposed], so it tells an identical mint apart only when a
     * new run means a new client id: [ClientIdentity.Auto][us.tractat.kuilt.raft.ClientIdentity.Auto]
     * on the engine. Under a durable id, or a [RaftNode] that keeps the default, it is always `true`,
     * and an identical mint is resolved by the earlier run's entry and mints once (#3731). Called
     * under [lock].
     */
    private fun completePending(envelope: ControlEnvelope, outcome: ControlOutcome, fromThisRun: Boolean) {
        val waiting = pending[envelope.requestKey] ?: return
        val ours = fromThisRun && waiting.command == envelope.command
        val resolution = if (ours) Resolution.Decided(outcome) else Resolution.KeyHeldBy(outcome.index)
        // After release: the call resumes inline on a dispatcher that does not dispatch.
        lock.afterRelease { waiting.deferred.complete(resolution) }
    }

    /**
     * Apply one delivered committed entry, in log order, or stop at it (see the class KDoc).
     *
     * [ControlLogCodec] sorts the entry two ways:
     *
     *  - **Readable** — applied, whichever format it was written in.
     *  - **Unreadable** — the end of the line for this peer, whoever wrote it. The roster's applied index
     *    stays below it, so the prefix never reads as covering an entry whose effect is missing, and every
     *    later entry returns at the top of this function. The latch therefore cannot be overwritten by a
     *    later enroll, in flight or otherwise: nothing past this point reaches the code that moves
     *    the gate.
     *
     * The log interpolates the failure rather than attaching it. A trace here would be
     * kotlinx-serialization's own frames, while the type and message are the whole diagnosis (#1596).
     */
    private fun applyEntry(entry: LogEntry) {
        if (halted()) return
        val decoded = ControlLogCodec.decode(entry.command)
        if (decoded is ControlEntry.Unreadable) {
            logger.error {
                "[heddle:${self.value}] HALTED at an unreadable control entry at index ${entry.index} " +
                    "(term ${entry.term}, ${entry.command.size} bytes, format version ${decoded.version}). " +
                    "Writes are refused until a build can read it or the group starts a fresh log: ${decoded.failure}"
            }
        }
        movingTheGate {
            // First, so it runs first once the lock is let go: whatever the effects queued after it
            // resume reads the ledger this apply wrote.
            lock.afterRelease(sink::publish)
            when (decoded) {
                is ControlEntry.Unreadable -> latch(entry.index, decoded.version)
                is ControlEntry.Act -> applyAct(decoded.envelope, entry.index, raft.mayHaveProposed(entry))
            }
        }
    }

    /** Act on Raft's word that it is too old for its log, or no longer is (see the class KDoc). */
    private fun noteNeedsUpdate(needed: Boolean) {
        if (needed == needsUpdate.value) return
        if (needed) {
            logger.warn {
                "[heddle:${self.value}] the control log holds an entry from a newer kuilt that this one's Raft cannot read. " +
                    "Writes are refused until this app is updated, or another leader replaces the entry"
            }
        } else {
            logger.info { "[heddle:${self.value}] another leader replaced the entry that this one's Raft could not read: the control log goes on" }
        }
        movingTheGate {
            needsUpdate.value = needed
            if (needed) releaseWaiting(GateClosed.Reason.NeedsUpdate)
        }
    }

    /** Run [step] under [lock], and tell the data plane if it moved the gate: outside the lock, so a waiter's retry never runs inside an apply. */
    private inline fun movingTheGate(step: () -> Unit) {
        val moved = lock.withLock {
            val before = writeGateClosedBecause
            step()
            writeGateClosedBecause != before
        }
        if (moved) gateMoved()
    }

    /** Close the gate for good, at an entry this peer cannot read. Called under [lock]. */
    private fun latch(index: Long, version: Int?) {
        val reason = GateClosed.Reason.UnreadableControlEntry(index, version)
        closedBecause.value = reason
        releaseWaiting(reason)
    }

    /**
     * Release every caller still waiting, none of whom can be told whether their act commits (see
     * [ControlOutcome.Indeterminate]). Called under [lock].
     */
    private fun releaseWaiting(stopped: GateClosed.Reason.LogStopped) {
        val outcome = ControlOutcome.Indeterminate(stopped)
        val waiting = pending.values.map { it.deferred }
        lock.afterRelease { waiting.forEach { it.complete(Resolution.Decided(outcome)) } }
    }

    /** Apply one readable act. Called under [lock]. */
    private fun applyAct(envelope: ControlEnvelope, index: Long, fromThisRun: Boolean) {
        // Advance the roster's applied index for every act — it is the prefix marker `enrolledAt`
        // answers against, so it must track the delivered log, not just the roster acts.
        //
        // It therefore tracks the *application-visible* prefix, NOT Raft's commit index: the §5.4.2
        // election no-op and configuration entries advance commitIndex but are deliberately withheld
        // from `committedFrom`, so they never arrive here and this index can sit legitimately below
        // `readIndex()`. Any caller comparing the two must expect that gap: "behind" does not
        // imply "stale", so treating the difference as evidence costs a false refusal on a
        // perfectly fresh view. Nothing compares them today — the one gate that did was
        // `GovernedHeddleNode.prepareNeutral`'s, retired with the frozen seat (#1752).
        roster = roster.advancedTo(index)
        val prior = applied[envelope.requestKey]
        if (prior != null) {
            // A retry that still committed a second entry — never apply twice; hand back the first outcome.
            completePending(envelope, prior, fromThisRun)
            return
        }
        val outcome = decideAndApply(envelope, index)
        applied[envelope.requestKey] = outcome
        // Before the completion below, so a caller that does resume reads the gate it just moved.
        if (ownGateActs.remove(envelope.requestKey) && outcome is ControlOutcome.Applied) {
            closedBecause.value = if (envelope.command is ControlCommand.Depart) GateClosed.Reason.Departed else null
        }
        completePending(envelope, outcome, fromThisRun)
    }

    /**
     * Decide [envelope]'s command against the **log-pure [projection]** (and, for the roster acts,
     * the log-pure [roster]) and, if approved, apply its patch to the projection AND publish it to
     * the data-plane [sink]. Called under [lock] so the read and the mutation are atomic in log
     * order. The dual-inbound gate reading `projection.liveInboundEdges` is why the control plane
     * exists (see the class KDoc).
     *
     * Every input is a function of the log prefix — including [ControlEnvelope.proposer] and
     * [ControlCommand.Mint.root], both read out of the committed bytes rather than from local
     * knowledge, so the `Depart` and one-root gates below decide identically on every peer. A gate
     * reading a *constructor argument* instead would quietly break that: two peers configured
     * differently would apply one index to different effect, with nothing in the log to show it
     * (#1751).
     */
    private fun decideAndApply(envelope: ControlEnvelope, index: Long): ControlOutcome =
        when (val command = envelope.command) {
            is ControlCommand.Mint -> {
                // One ledger, one tree (#1751). The incumbent roots are read off the PROJECTION — a
                // function of the log prefix — and the challenger off the COMMITTED command, so this
                // gate decides identically on every peer, exactly as the `Depart` gate below does.
                // A peer misconfigured with a second root is refused rather than seeding a second
                // tree in its own projection, and the refusal names every root involved so the
                // misconfiguration is diagnosable instead of silent.
                //
                // **The comparison is over the whole set, never over a unique incumbent.** Keying it
                // on `mintedRoots().singleOrNull()` fails OPEN in exactly the state
                // [LedgerConflict.MultipleRoots] exists to report: `singleOrNull` is `null` for
                // two-or-more as well as for zero, so once the invariant is already violated the gate
                // reads "no incumbent, carry on" and admits any root at all. That state is reachable —
                // [EntitlementLedger.piece] of two independently bootstrapped ledgers is the headline
                // defect of #1751 — and it is the one state where the two guards must not disagree.
                val roots = projection.mintedRoots()
                if (roots.isNotEmpty() && roots != listOf(command.root)) {
                    ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused(
                            "mint: supply is already committed at " +
                                roots.joinToString(", ") { it.value } +
                                "; this act names ${command.root.value} — one ledger describes one tree",
                        ),
                    )
                } else {
                    // Mint identity is derived from the (unique, retry-stable, restart-safe) requestKey,
                    // so distinct acts never max-collide into one lost mint and a retry never double-mints.
                    apply(
                        projection.mint(
                            MintId("mint#${envelope.requestKey}"),
                            command.root,
                            command.holder,
                            command.amount,
                        ),
                    )
                    ControlOutcome.Applied(index)
                }
            }

            is ControlCommand.Prepare -> {
                val patch = projection.prepare(command.record)
                when {
                    // Id already known with the SAME record — an idempotent no-op, applied.
                    patch == null && projection.record(command.record.id) == command.record ->
                        ControlOutcome.Applied(index)
                    // Id already bound to a DIFFERENT record (or a divergent set) — refuse, don't lie Applied.
                    // First-wins answers before the budget: this act could not apply at any weight.
                    patch == null -> ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused(
                            "prepare: id ${command.record.id.value} already bound to a different record",
                        ),
                    )
                    // A weight that fails alone fails beside any siblings, so the edge never enters
                    // the projection to be activated (#3353).
                    !weightFitsTheBudget(command.record.weight) -> ControlOutcome.Conflict(
                        index,
                        ControlConflict.WeightBudget(command.record.parent, command.record.id),
                    )
                    else -> {
                        apply(patch)
                        ControlOutcome.Applied(index)
                    }
                }
            }

            is ControlCommand.Activate -> {
                val record = projection.record(command.edge)
                when {
                    record == null ->
                        ControlOutcome.Conflict(
                            index,
                            ControlConflict.Refused("activate: unknown or divergent edge ${command.edge.value}"),
                        )
                    else -> {
                        val incumbent = projection.liveInboundEdges(record.child).firstOrNull { it != command.edge }
                        if (incumbent != null) {
                            ControlOutcome.Conflict(
                                index,
                                ControlConflict.DualInbound(record.child, incumbent, command.edge),
                            )
                        } else {
                            val patch = projection.activate(command.edge)
                            when {
                                patch == null -> ControlOutcome.Conflict(
                                    index,
                                    ControlConflict.Refused("activate refused (retired/divergent) ${command.edge.value}"),
                                )
                                // After the lifecycle gate, so a closed edge is refused for being closed.
                                // On the projection, never the gossip-merged ledger, so every peer agrees.
                                !projection.activationFitsTheBudget(command.edge) ->
                                    ControlOutcome.Conflict(index, ControlConflict.WeightBudget(record.parent, command.edge))
                                else -> {
                                    apply(patch)
                                    ControlOutcome.Applied(index)
                                }
                            }
                        }
                    }
                }
            }

            is ControlCommand.Close -> {
                val patch = projection.close(command.edge)
                if (patch == null) {
                    ControlOutcome.Conflict(index, ControlConflict.Refused("close refused ${command.edge.value}"))
                } else {
                    apply(patch)
                    ControlOutcome.Applied(index)
                }
            }

            is ControlCommand.Retire -> {
                // Gated on the log-order lifecycle being CLOSING (the projection has no data-plane
                // counters, so its `outstanding` is 0 — the drain condition is enforced pre-propose by
                // GovernedHeddleNode.retire against the data-plane view, since drain is a data-plane fact).
                // CLOSING is checked here, not left to the ledger: its `retire` also takes an unused
                // PREPARED edge (#3198), and a logged Retire over one must stay refused, or a build
                // before that change and one after it would decide this index differently.
                val patch = if (projection.lifecycle(command.edge) == Lifecycle.CLOSING) projection.retire(command.edge) else null
                if (patch == null) {
                    ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused("retire refused (edge not CLOSING in log order) ${command.edge.value}"),
                    )
                } else {
                    projection = projection.piece(patch.delta)
                    // Publish the lifecycle→RETIRED bump enriched with the proposer's carried drain witness,
                    // so a laggard that gets RETIRED before the draining deltas doesn't false-fire ClosureViolation.
                    val published = command.witness?.let { patch.delta.piece(it) } ?: patch.delta
                    sink.write(Patch(published))
                    ControlOutcome.Applied(index)
                }
            }

            is ControlCommand.Reconcile -> reconcile(command.child, index)

            // ── the relocation fence (§6.2) ─────────────────────────────────────────────
            // Neither barrier act touches the entitlement projection: the fence lives beside it,
            // and quiescing or acking moves no entitlement. Only `Reconcile` publishes counters.

            is ControlCommand.Quiesce -> {
                // Gated on the LOG-ORDER lifecycle, exactly as Retire is: only a RETIRED edge may be
                // fenced. A live edge still has legitimate data-plane writers, so a promise never to
                // write it again would be a promise the peer cannot keep.
                if (projection.lifecycle(command.edge) != Lifecycle.RETIRED) {
                    ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused(
                            "quiesce refused: ${command.edge.value} is not RETIRED in log order " +
                                "(${projection.lifecycle(command.edge)})",
                        ),
                    )
                } else {
                    fence = fence.quiesced(command.edge, index)
                    // Step 2, on EVERY applied Quiesce — idempotent ones included. A restarted peer
                    // replays the log, re-runs the barrier, and re-acks; that re-ack is what raises a
                    // final recovered by anti-entropy after the crash (§6.5 residual 2). Under the
                    // control lock, then the node's, never the reverse; what it re-homes is published
                    // by `sink.publish` once the apply lets go.
                    val finals = barrier.quiesce(command.edge)
                    // Proposing suspends, so it cannot happen inside the apply loop. The ack rides its
                    // own act; a peer that fails to get it committed simply leaves the fence open,
                    // which refuses the Reconcile — the safe direction. Launched once the apply lets go
                    // of the lock, so on a dispatcher that does not dispatch it starts holding none.
                    val edge = command.edge
                    lock.afterRelease {
                        scope.launch {
                            val acking = runCatchingCancellable {
                                submit(ControlCommand.QuiesceAck(edge, self, finals))
                            }
                            acking.onSuccess { outcome ->
                                if (outcome !is ControlOutcome.Applied) {
                                    logger.warn {
                                        "[heddle:${self.value}] no QuiesceAck for ${edge.value}: $outcome. The fence stays open " +
                                            "until it lands, and a new quiesce of that edge sends it again"
                                    }
                                }
                            }
                            acking.onFailure { e ->
                                logger.warn(e) {
                                    "[heddle:${self.value}] failed to submit QuiesceAck for ${edge.value} — " +
                                        "the fence stays open and any Reconcile for that edge is refused until it lands"
                                }
                            }
                        }
                    }
                    ControlOutcome.Applied(index)
                }
            }

            is ControlCommand.QuiesceAck -> {
                // Self-service, on the Depart argument (§6.1): an ack shrinks what the barrier waits
                // for, so only the acking replica may assert it will never author another slot there.
                when {
                    envelope.proposer != command.replica -> ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused(
                            "quiesce-ack refused: only ${command.replica.value} may ack for itself " +
                                "(proposed by ${envelope.proposer.value})",
                        ),
                    )
                    !fence.isQuiesced(command.edge) -> ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused(
                            "quiesce-ack refused: ${command.edge.value} is not under a committed barrier",
                        ),
                    )
                    else -> {
                        fence = fence.acked(command.edge, command.replica, command.finals)
                        ControlOutcome.Applied(index)
                    }
                }
            }
            // ── the log-known roster (§6.2 prerequisite) ────────────────────────────────
            // Neither act publishes to the data-plane sink or touches the projection: the roster
            // lives beside the entitlement state, and enrolling or departing moves no entitlement.

            is ControlCommand.Enroll -> {
                // Anyone may enroll anyone — it can only ENLARGE a later barrier's ack set, so a
                // mistaken enroll costs the fence's liveness, never its safety. A no-op (already
                // enrolled) is Applied, not Refused: the post-state is exactly what was asked for.
                roster.enroll(command.replica)?.let { roster = it }
                // Fired even when the fold did not change: a peer that restarts is ALREADY enrolled,
                // and its re-enroll is precisely the act that must re-attach its detector (#1652).
                // After release, so the node attaches the detector, and moves `unreachable`, with no
                // lock held; before the completion, so the enroll's caller resumes to it done.
                val enrolled = command.replica
                lock.afterRelease { membership.enrolled(enrolled) }
                ControlOutcome.Applied(index)
            }

            is ControlCommand.Depart -> {
                // Self-service only. Departing SHRINKS a later barrier's ack set — it asserts "this
                // replica will never author another slot", which per §6.1 only that replica can
                // promise. Letting a third party assert it would let the survivors declare a peer
                // done while it still holds unreplicated reservations, completing a fence without a
                // promise it needed. Removing an absent peer's authority is the unshipped
                // RevocationSeam's job (§6.5 residual 1), and this refusal is where that boundary is.
                if (envelope.proposer != command.replica) {
                    ControlOutcome.Conflict(
                        index,
                        ControlConflict.Refused(
                            "depart refused: only ${command.replica.value} may depart itself " +
                                "(proposed by ${envelope.proposer.value})",
                        ),
                    )
                } else {
                    roster.depart(command.replica)?.let { roster = it }
                    ControlOutcome.Applied(index)
                }
            }
        }

    /**
     * The §6.2 step-4 **apply-derived** reconciliation: check the fence over [child]'s retired inbound
     * edges, then *derive* the generation-move patch from the log-recorded acked finals and publish it.
     *
     * Every input is a function of the committed log prefix — the projection's topology, the roster's
     * enrolled-at-commit-index quantifier, the recorded acks, and the control plane's own accumulated
     * relocation state — so every peer runs this to the identical outcome and the identical bytes
     * (Raft §5.4.3 State Machine Safety). Nothing is read from the gossip-merged data plane, which is
     * precisely what makes the *magnitude* a consensus fact rather than one proposer's guess.
     *
     * Called under [lock] from [decideAndApply].
     */
    private fun reconcile(child: GroupId, index: Long): ControlOutcome {
        fun refuse(reason: String) = ControlOutcome.Conflict(index, ControlConflict.Refused(reason))

        val live = projection.liveInboundEdges(child)
        if (live.size != 1) {
            return refuse("reconcile refused: ${child.value} has ${live.size} live inbound edges, needs exactly 1")
        }
        val liveEdge = live.single()
        val retired = projection.retiredInboundEdges(child)
        if (retired.isEmpty()) return refuse("reconcile refused: ${child.value} has no RETIRED inbound edge")

        // Every fenced edge must hang off the SAME PARENT as the live edge (§5.2, issue #1916).
        //
        // The telescoping that makes a move conserving is an argument about ONE group: the parent's
        // subtraction of `netInflow(s)` drops by `n` exactly as the child's `creditIn` rises by `n`,
        // and the `issuedRelocIn(t)` the child gains is the same `n` that parent now delegates. Across
        // a reparent those two halves land on different groups — the old parent recovers `n` of
        // genuinely spendable authority while the new parent is left `−n`. Holdings may legally go
        // negative, so nothing downstream objects; worse, `Σ holdings + Σ effLeafSpent == minted` stays
        // TRUE, because the new parent's unenforceable negative pocket arithmetically offsets the old
        // parent's phantom credit. The identity is not a safety invariant — enforceable supply
        // (`Σ max(0, holdings) + Σ effLeafSpent`) is, and it doubles. So this must be refused here, at
        // the only point that can still see the topology; there is no later check that fires.
        //
        // Reparenting under a different parent stays a legal reshape — only *re-homing a strand across
        // one* is refused. The strand stays standing, exactly as it does for an incomplete fence: safe,
        // diagnosed, and recoverable by reparenting back under the original parent.
        val liveParent = projection.record(liveEdge)?.parent
            ?: return refuse("reconcile refused: live inbound edge ${liveEdge.value} has no single record")
        for (s in retired) {
            val strandedParent = projection.record(s)?.parent
            if (strandedParent != liveParent) {
                return refuse(
                    "reconcile refused: ${s.value} hangs off ${strandedParent?.value} but the live edge " +
                        "${liveEdge.value} hangs off ${liveParent.value} — a strand may only be re-homed " +
                        "within one parent (§5.2 telescoping), never across a reparent",
                )
            }
        }

        // The fence, quantified over the enrolled set AT EACH BARRIER'S COMMIT INDEX. A peer that
        // enrolled after the barrier committed is excluded (it cannot have written the edge before
        // the barrier it was not yet a member for, and the boot gate stops it writing afterwards);
        // a peer that has not acked BLOCKS — it is exactly the peer that may hold an unreplicated
        // reservation crossing the edge (§6.5 residual 1).
        val finals = HashMap<AttachmentId, Map<ReplicaId, SlotFinals>>()
        for (s in retired) {
            val at = fence.quiesceIndex(s)
                ?: return refuse("reconcile refused: ${s.value} is not quiesced — open the barrier first")
            val pending = fence.pendingAcks(s, roster.enrolledAt(at))
            if (pending.isNotEmpty()) {
                return refuse(
                    "reconcile refused: the fence over ${s.value} is incomplete — waiting on " +
                        pending.map { it.value }.sorted(),
                )
            }
            finals[s] = fence.acksOn(s)
        }

        return when (val move = fence.relocations.relocationPatch(liveEdge, finals)) {
            is Relocation.Refused -> refuse(move.reason)
            // Deterministic idempotence (§5.4 iii): every fenced edge already reads drained, so a
            // second Reconcile for one child moves nothing — on every peer, from the same log prefix.
            is Relocation.Nothing -> refuse("reconcile refused: nothing stranded on ${child.value}'s retired inbound edges")
            is Relocation.Moved -> {
                // The projection stays topology/lifecycle-only (its counters are empty by design, so
                // future retire gates keep working); the derived counters go to the data-plane sink,
                // and to the fence's own relocation accumulator so the NEXT move sees them.
                fence = fence.relocated(move.patch)
                sink.write(Patch(move.patch))
                ControlOutcome.Applied(index)
            }
        }
    }

    /** Apply an approved patch to the log-pure projection and publish it for data-plane replication. */
    private fun apply(patch: Patch<EntitlementLedger>) {
        projection = projection.piece(patch.delta)
        sink.write(patch)
    }

    /** A local call awaiting its act's outcome, with the [command] it proposed so a different entry under its key is caught. */
    private class PendingAct(val command: ControlCommand, val deferred: CompletableDeferred<Resolution>)

    /** What became of a proposal. */
    private sealed interface Proposed {
        /** It committed at [index]. */
        class At(val index: Long) : Proposed

        /** Raft refused it, being too old for its log. [mayBeWritten] when an earlier try was sent. */
        class NeedsUpdate(val mayBeWritten: Boolean) : Proposed
    }

    /** What the apply loop tells a waiting call. */
    private sealed interface Resolution {
        /** The entry under its key was its own act, and decided [outcome]. */
        class Decided(val outcome: ControlOutcome) : Resolution

        /**
         * The entry at [heldAt] took its key and is not this run's: a different act, or the same act
         * proposed by an earlier run under a reused incarnation (the Raft node ruled the entry out as
         * its own).
         */
        class KeyHeldBy(val heldAt: Long) : Resolution
    }

    private companion object {
        /** Bounded retries on a leader step-down before surfacing [LeadershipLostException]. */
        const val MAX_PROPOSE_RETRIES: Int = 5
    }
}

/**
 * The `readIndex()`-fenced revocation seam of design §9 #3 — **specified, not shipped in v1**.
 *
 * When a peer crashes, its holdings and earmarks stay safely *stranded* (a wrong reclaim is an
 * overspend — the one unforgivable failure, §8.1). Reclaiming them is a control-plane act that must
 * be **fenced**: the leader confirms it still holds a voter quorum at its term via [RaftNode.readIndex]
 * (the same deposed-leader-cannot-pass-the-fence mechanism the coordinated path already uses) before
 * proposing the revocation, so a partitioned ex-leader can never revoke against stale authority.
 *
 * v1 defines this interface as the extension point and ships **no reclamation** — [revoke] performs
 * none and returns [RevocationOutcome.NotShipped]. Reclamation is an explicit later feature
 * (part of #1602); this seam is where it will hook. The [raft] handle is retained so a future impl
 * can call `raft.readIndex()` without a signature change.
 */
public interface RevocationSeam {
    /**
     * Revoke [holder]'s stranded holdings at group [at], fenced behind a `readIndex()` quorum.
     * **Not shipped in v1** — returns [RevocationOutcome.NotShipped] and reclaims nothing.
     */
    public suspend fun revoke(holder: ReplicaId, at: GroupId): RevocationOutcome
}

/** The result of a [RevocationSeam.revoke] request. */
public sealed interface RevocationOutcome {
    /**
     * v1 sentinel: the fencing seam is defined but reclamation is not shipped (design §9;
     * part of #1602). No entitlement was reclaimed; the crashed peer's holdings remain stranded.
     */
    public data object NotShipped : RevocationOutcome
}

/** The v1 [RevocationSeam]: retains [raft] for the future `readIndex()` fence but reclaims nothing. */
internal class FencedRevocationSeam(@Suppress("unused") private val raft: RaftNode) : RevocationSeam {
    override suspend fun revoke(holder: ReplicaId, at: GroupId): RevocationOutcome = RevocationOutcome.NotShipped
}
