@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft.internal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.describeForLog
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.core.withStrictTimers
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.raft.AutoSerialRefusedException
import us.tractat.kuilt.raft.ClientId
import us.tractat.kuilt.raft.ClientIdCollisionException
import us.tractat.kuilt.raft.ClientIdentity
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.ConfigPayload
import us.tractat.kuilt.raft.CorruptDurableStateException
import us.tractat.kuilt.raft.DedupKey
import us.tractat.kuilt.raft.DenyReason
import us.tractat.kuilt.raft.ForwardedProposalFailedException
import us.tractat.kuilt.raft.LeaderForTerm
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.LeadershipTransferAbandonReason
import us.tractat.kuilt.raft.LeadershipTransferException
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.LogNeedsUpdateException
import us.tractat.kuilt.raft.MembershipChangeInProgressException
import us.tractat.kuilt.raft.MembershipRefusal
import us.tractat.kuilt.raft.VoterNotCaughtUpException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftEnvelope
import us.tractat.kuilt.raft.RaftMetric
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.RaftTraceEvent
import us.tractat.kuilt.raft.RaftTransport
import us.tractat.kuilt.raft.RefusalGate
import us.tractat.kuilt.raft.RequestIdConflictException
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.raft.SnapshotMeta
import us.tractat.kuilt.raft.StepDownReason
import us.tractat.kuilt.raft.asCommitted
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger("us.tractat.kuilt.raft.RaftEngine")

/**
 * Codec for the [RaftMessage] wire envelope. [Cbor.ignoreUnknownKeys] is `true` so a peer running an
 * OLDER build tolerates a field a NEWER peer added — e.g. [RaftMessage.RequestVote.leadershipTransfer].
 *
 * ## `alwaysUseByteString` — the opaque payloads cost their own length (#2160)
 *
 * `kotlinx-serialization`'s CBOR renders a [ByteArray] as an **array of integers** unless told
 * otherwise: one byte per element inside CBOR's short range (`0..23`, or `-1..-24` — Kotlin's `Byte`
 * is signed) and **two** outside it. Measured: 768 B of `0x7F` encoded to 1538 B, a flat 2.0026×,
 * paid by every opaque payload Raft carries — [LogEntry.command], [RaftMessage.InstallSnapshot.data]
 * and [RaftMessage.Forward.command]. With the flag those are real CBOR byte strings: the payload's
 * own length plus a 1/2/3/5-byte header, so the same 768 B costs 771 B.
 *
 * **This is a breaking wire change, approved as one, and the break is total.** The two framings are
 * different CBOR major types, so a payload-carrying frame is refused rather than mis-read. That alone
 * would have left every payload-free frame — votes, heartbeats, responses, `TimeoutNow` —
 * byte-identical across builds, and a mixed group would have elected leaders and then churned on
 * every entry. So the same epoch gave every [RaftMessage] type a short explicit tag in place of its
 * fully-qualified class name (the table is on [RaftMessage]), and **no frame from one build decodes
 * on the other**, in either direction. `RaftWireGoldenVectorTest.aPre2160FrameIsRefusedInBothDirections`
 * holds the pre-change bytes and asserts it.
 *
 * What a peer does with a frame it cannot decode depends on its build. From 0.7.3 on it is dropped
 * in `RaftEngine.decodeInbound` and reported as [RaftTraceEvent.FrameUndecodable] (#2051). On 0.7.2
 * and earlier the inbound collector caught only `ClosedSendChannelException`, so the first
 * undecodable frame escapes into the node's scope and the node is dead until its process restarts.
 * Either way a group is upgraded by replacing every node together, not by rolling one at a time —
 * `kuilt-raft/module.md` says so to consumers.
 *
 * **Why the codec option and not `@ByteString` on the three fields.** Measured, the two produce
 * *byte-identical* output, so the choice is only about blast radius, and the annotation's is wider
 * in two ways this library cannot afford. (1) A `@SerialInfo` annotation lives on the descriptor, so
 * it changes **every** `Cbor` instance's view of [LogEntry] — including a consumer's own, inside a
 * [RaftStorage] implementation that persists the log. That would break stored logs as well as the
 * wire, which is not what was approved; the flag confines the change to frames this engine encodes.
 * (2) It is per-field opt-in, so a new frame carrying bytes silently reverts to 2×; the flag cannot
 * be forgotten. `:kuilt-otel`, `:kuilt-otel-otlp` and `:kuilt-otel-tap` already take the same route.
 *
 * **What the flag buys is participation across a rolling upgrade, and that is the whole reason it is
 * here.** Adding a defaulted field to any `RaftMessage` is forward- and backward-compatible: an old
 * peer that receives it drops the field and behaves as if it were absent (for the disrupt flag:
 * denies under stickiness — the correct graceful degradation). [Cbor.encodeDefaults] stays at its
 * default `false`, so a new peer with `leadershipTransfer = false` omits the field entirely and the
 * byte stream is unchanged for old peers.
 *
 * **Do not read the flag as a crash guard, and do not drop it now that one exists.** It used to be
 * justified here as the thing standing between an unknown key and node death, because the decode ran
 * inside a `collect` guarding only [ClosedSendChannelException]. [decodeInbound] closed that hole
 * (#2051), so the old rationale is now false and is deliberately not restated. The consequence of
 * removing the flag is *worse* than it was, not better: with the decode no longer fatal, an old peer
 * facing a newer one that added a single defaulted field would drop **every** frame from it — a node
 * that is up, traced, emitting [RaftTraceEvent.FrameUndecodable], and completely unable to
 * participate. Forward-compatibility is load-bearing on its own; the crash was never the argument.
 *
 * `internal` rather than `private` so a test that measures wire sizes, and `RaftWireGoldenVectorTest`,
 * encode with **this** instance. A restated copy agrees with it only until one of them changes: a size
 * premise measured on the copy stays green through the very codec change it exists to catch (#2720),
 * and a golden vector encoded through the copy leaves the config itself unpinned — every vector stays
 * green while every real frame moves.
 */
internal val raftCbor = BoundedCbor(
    Cbor {
        ignoreUnknownKeys = true
        alwaysUseByteString = true
    },
)

/**
 * What an **empty** opaque payload costs on the wire under [raftCbor]: the byte-string header of a
 * zero-length payload, and nothing else.
 *
 * Derived from the codec rather than written as `1`, so a codec change moves it rather than
 * contradicting it. [byteStringHeaderBytes]`(0)` restates the same number from the CBOR spec; the two
 * agreeing is pinned by `SnapshotEnvelopeReserveTest`.
 */
internal val EMPTY_PAYLOAD_WIRE_BYTES: Int = raftCbor.encodeToByteArray(ByteArraySerializer(), ByteArray(0)).size

/**
 * The CBOR byte-string header [raftCbor] writes in front of an opaque payload of [length] bytes: the
 * length's own encoding under major type 2 (RFC 8949 §3.1), which steps 1 → 2 → 3 → 5 bytes at
 * 24, 256 and 65536. No `ByteArray` is long enough to need the 9-byte form.
 *
 * Monotone in [length], which is the property [snapshotSliceBytes] rests on. A non-positive [length]
 * is not a payload anyone can send, and gets the narrowest header so the arithmetic above it stays
 * total. Pinned against the codec at every step by `SnapshotEnvelopeReserveTest`.
 */
internal fun byteStringHeaderBytes(length: Int): Int = when {
    length < 24 -> 1
    length < 256 -> 2
    length < 65_536 -> 3
    else -> 5
}

/**
 * The raw state bytes one `InstallSnapshot` chunk may carry inside a [wireCap]-byte frame budget,
 * given the [reserve] its envelope costs around an **empty** payload. Zero or less means no chunk
 * fits at all.
 *
 * **Header-aware, because the payload's header steps with its length (#2160).** [reserve] was
 * measured around a zero-length payload, so it includes that payload's one-byte header, while a real
 * chunk carries a two-, three- or five-byte one. So: strip the empty payload's header to get the
 * envelope's own `overhead`; spend the budget on the `window` that leaves; and charge the header of
 * the **whole** window. That is safe because [byteStringHeaderBytes] is monotone — a slice no longer
 * than the window never needs a wider header than the window does — so the frame is at most
 * `overhead + window == wireCap`.
 *
 * Dropping the old `CBOR_BYTE_EXPANSION` divisor alone (`wireCap − reserve`) looks equivalent and is
 * not: it charges the one-byte empty header where the chunk carries a wider one, so every full chunk
 * comes out 1–4 B over the budget at the plausibility ceiling. It under-fills instead by at most two
 * bytes, and only at a window sitting on a header step; everywhere else it is exact. Both halves are
 * pinned against real encodings by `SnapshotEnvelopeReserveTest`.
 */
internal fun snapshotSliceBytes(wireCap: Int, reserve: Int): Int {
    val overhead = reserve - EMPTY_PAYLOAD_WIRE_BYTES
    val window = wireCap - overhead
    return window - byteStringHeaderBytes(window)
}

/**
 * How long a run of refused leader→peer frames has to get before [noteRefusedLeaderFrame]
 * calls it a wedge (#1898).
 *
 * It has to clear the longest *benign* run, which is the leader-removal transient: a leader
 * this node has already stopped counting as a voter (membership is adopt-on-append, so an
 * uncommitted config entry already arms the §5.2 gate) keeps heartbeating until it learns it
 * is out, and every one of those frames is refused. That window is bounded by an election
 * timeout and the frames arrive at `heartbeatInterval`, so its length is
 * `electionTimeoutMax / heartbeatInterval` — 6 at [RaftConfig]'s defaults (300 ms / 50 ms),
 * and 5 under the raft suite's `fastRaftConfig` (10 ms / 2 ms).
 *
 * 64 is an order of magnitude clear of both, which is the right shape of margin for a
 * threshold whose false positive is a misleading operator diagnosis. It costs nothing at the
 * other end: a genuine wedge refuses a frame per heartbeat *forever*, so the report is late by
 * `64 × heartbeatInterval` — about 3 s at the defaults — against a condition that never clears.
 *
 * A count rather than a duration, deliberately: it scales with the leader's own retry cadence,
 * which is the cadence "sustained" is measured in. Not on [RaftConfig] because there is no
 * deployment for which a different value is right — the quantity it is calibrated against is
 * itself derived from the config.
 */
internal const val WEDGE_SUSPECTED_RUN: Int = 64

/**
 * The highest [LogEntry.needs] this build reads. A later kuilt that writes what an older one must not give to its app raises it, and writes that number
 * with it. What an older one can read goes on being written with the number it had.
 */
internal const val KNOWN_NEEDS: Int = 0

internal class RaftEngine(
    private val bootstrapConfig: ClusterConfig,
    private val transport: RaftTransport,
    private val storage: RaftStorage,
    private val raftConfig: RaftConfig,
    private val scope: CoroutineScope,
    private val onMetric: ((RaftMetric) -> Unit)?,
    identity: ClientIdentity = ClientIdentity.Auto,
    /** The highest [LogEntry.needs] that this build reads. Only a test gives another, to play a newer build. */
    internal val knows: Int = KNOWN_NEEDS,
) : RaftNode {

    // ── Bootstrap shape (#2676) ───────────────────────────────────────────────
    // First in the class body, so it runs before any field initializer and before the `init` block that
    // launches the actor (#1077): a refused bootstrap builds nothing, and every construction path gets it.
    init {
        // A bootstrap with no voters boots with [onMessage]'s §5.2 gate unarmed until a config seats
        // voters, the carve-out a joiner needs to catch up. Any voterless shape would join that way, so
        // the exposure is the same for all of them; what this admits is only the one that says it is
        // joining (this node among the learners). That keeps the learner seed the one voterless
        // bootstrap, and turns the likelier way to reach the others, a roster computed as empty or a
        // wrong node id, into a loud failure rather than a node that boots unarmed.
        require(bootstrapConfig.voters.isNotEmpty() || transport.selfId in bootstrapConfig.learners) {
            "RaftNode bootstrap $bootstrapConfig has no voters and does not name ${transport.selfId.value} " +
                "among its learners. Refused: no voters and no learners, or no voters with learners that " +
                "do not include this node — the usual cause is a roster computed as empty or the wrong " +
                "node id. Seat at least one voter, or, if this node is joining, pass a learner seed such as " +
                "ClusterConfig(voters = emptySet(), learners = setOf(${transport.selfId.value}))."
        }
    }

    // ── Raft §8 client-serial dedup ───────────────────────────────────────────
    /** Whether the caller supplied a stable durable id (collision ⇒ fail loud) vs an auto id (re-mint). */
    private val isDurableId: Boolean = identity is ClientIdentity.Durable

    /** What the caller says this id has issued. It only ever seeds [collisions]. `0` for an auto id. */
    private val issuedFloor: Long = when (identity) {
        is ClientIdentity.Durable -> identity.issuedThrough
        ClientIdentity.Auto -> 0L
    }

    /** This node's dedup identity. `var` because an auto id re-mints on a detected collision. */
    private var myClientId: ClientId = when (identity) {
        is ClientIdentity.Durable -> identity.clientId
        ClientIdentity.Auto -> ClientId.auto(transport.selfId, raftConfig.random)
    }

    /**
     * Every id this instance has stamped a proposal under: the one it started with, plus each auto
     * re-mint. It only grows, and it gains a re-minted id before anything is stamped under it, so an
     * entry this instance proposed is always found here when it commits, whichever id it was stamped
     * under. A [MutableStateFlow] because [mayHaveProposed] reads it off the actor loop.
     */
    private val heldClientIds = MutableStateFlow(setOf(myClientId))

    /**
     * An immutable stand-in for [myClientId] whose **encoded width** this node can never exceed —
     * what [proposeEnvelopeBytes] measures the envelope around (#2156).
     *
     * [checkProposeFitsTransport] runs on the *caller's* coroutine while [myClientId] is mutated on
     * the actor loop, so reading that `var` there would be a data race. This `val` is not a cache of
     * it and needs no invalidation: a [ClientIdentity.Durable] id never changes at all, and an
     * [ClientIdentity.Auto] id re-mints only its **fixed-width** hex suffix — `"auto:" + selfId +
     * "-" + 16 hex`, over an immutable [RaftTransport.selfId] — so every incarnation encodes to the
     * identical number of bytes. Width, not value, is what the measurement depends on.
     *
     * **Both halves of that are pinned, because both are easy to break by accident.** The durable
     * half is [detectCollision] throwing rather than re-minting (`RaftEngineDedupIntegrationTest`).
     * The auto half is `ClientId.auto`'s `padStart(2, '0')`: drop it and a byte below `0x10` renders
     * as one character, so a re-mint could come out *wider* than what was captured here and this
     * reserve would silently under-measure — `ProposeEnvelopeReserveTest`'s
     * `everyAutoIncarnationEncodesToTheSameEnvelopeWidth` is what reds if it goes.
     */
    private val clientIdProbe: ClientId = myClientId

    /**
     * Monotonic per-client serial for the auto [propose] form, so an auto id's alone: a durable id
     * refuses that form. Confined to the actor loop.
     */
    private var serial: Long = 0L

    /** Best-effort, non-durable leader-side dedup of recently-committed proposals. */
    private val dedupCache = LeaderDedupCache()

    /** Detects another live writer committing under [myClientId]. Replaced on auto-id re-mint. */
    private var collisions = CollisionDetector(myClientId, issuedFloor)

    private val cmd = Channel<EngineCommand>(Channel.UNLIMITED)

    private val outboxes = PeerOutboxes(transport, scope) { cmd.trySend(EngineCommand.SendFailed(it)) }

    private val _role = MutableStateFlow<RaftRole>(RaftRole.Follower)

    override val role: StateFlow<RaftRole> = _role.asStateFlow()

    private val _leader = MutableStateFlow<NodeId?>(null)
    override val leader: StateFlow<NodeId?> = _leader.asStateFlow()

    /**
     * What this node does, and whom it follows. The engine asks only this, and [_role] and [_leader] show it to the app.
     *
     * It belongs to the actor alone, as [state] does. A call that starts on the app's own coroutine has to send a command, or read
     * [role] or [leader].
     */
    private var office: Office = Office.Follower(leader = null)
        set(value) {
            field = value
            _role.value = value.shown
            _leader.value = value.leader
        }

    private val leads: Boolean get() = office.leads
    private val serves: Boolean get() = office.serves

    private val _commitIndex = MutableStateFlow(0L)
    override val commitIndex: StateFlow<Long> = _commitIndex.asStateFlow()

    private val _needsUpdate = MutableStateFlow(false)
    override val needsUpdate: StateFlow<Boolean> = _needsUpdate.asStateFlow()

    private val _groupWaitsForUpdate = MutableStateFlow(false)
    override val groupWaitsForUpdate: StateFlow<Boolean> = _groupWaitsForUpdate.asStateFlow()

    private val _membership = MutableStateFlow(bootstrapConfig)
    override val membership: StateFlow<ClusterConfig> = _membership.asStateFlow()

    /**
     * Emits every committed [Committed] in index order. The overflow policy is [BufferOverflow.SUSPEND]
     * so the actor backpressures rather than silently dropping entries. Callers that fall behind will
     * slow the cluster — this is the correct trade-off for a consensus log where every entry must be
     * delivered.
     */
    private val _committed = MutableSharedFlow<Committed>(
        extraBufferCapacity = Channel.UNLIMITED,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val committed: Flow<Committed> = _committed

    override val snapshots = MutableStateFlow<Snapshot?>(null)

    private val _compactionFloor = MutableStateFlow(0L)
    override val compactionFloor: StateFlow<Long> = _compactionFloor.asStateFlow()

    override fun committedFrom(fromIndex: Long): Flow<Committed> = flow {
        coroutineScope {
            // Subscribe to the live tail BEFORE the actor captures the cut. UNDISPATCHED
            // runs the collector synchronously up to its first suspension (subscriber
            // registration), so by the time we send CommitCut we're guaranteed registered
            // — no entry committed after the cut can slip through the gap.
            val buffer = Channel<Committed>(Channel.UNLIMITED)
            val tail = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    _committed.collect { buffer.send(it) }
                } finally {
                    buffer.close()
                }
            }
            val result = CompletableDeferred<CommitCutResult>()
            // The engine command channel is closed by actor teardown (the node's scope was cancelled, or
            // a Close command was processed). A committedFrom collection that races that teardown must end
            // cleanly rather than leak a raw ClosedSendChannelException to its collector (#1465): the leak
            // was this `cmd.send` inside the coroutineScope block — NOT the tail's `buffer.send`, which
            // can never send-after-close within its own coroutine. trySend never suspends on the UNLIMITED
            // cmd channel; isClosed ⇒ the node is gone, so cancel the live-tail subscriber and finish the
            // (empty) stream.
            if (cmd.trySend(EngineCommand.CommitCut(fromIndex, result)).isClosed) {
                tail.cancel()
                return@coroutineScope
            }
            val cut = result.await()
            cut.install?.let { emit(Committed.Install(it)) }
            cut.replay.forEach { emit(it) }
            // Tail live, deduped against the replayed prefix: anything at or below cutIndex was
            // already replayed. An Install is never index-deduped — it is a reset, not a position.
            for (committed in buffer) {
                when (committed) {
                    is Committed.Entry -> if (committed.entry.index > cut.cutIndex) emit(committed)
                    is Committed.Internal -> if (committed.index > cut.cutIndex) emit(committed)
                    is Committed.Install -> emit(committed)
                }
            }
            tail.cancel()
        }
    }

    private var traceClock = 0L
    private val _trace = MutableSharedFlow<RaftTraceEvent>(
        extraBufferCapacity = 512,
        // trace is losable debug data — drop oldest on overflow rather than backpressuring consensus
        // (contrast with _committed above, which SUSPENDs to guarantee delivery)
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val trace: Flow<RaftTraceEvent> = _trace

    // ── Shared consensus core (see [RaftState], the `state` field) ────────────
    // Its `membershipState` is named to avoid shadowing the `membership: StateFlow<ClusterConfig>` override.

    // ── Peer-set helpers ─────────────────────────────────────────────────────

    /**
     * Voters other than self — the RequestVote recipients.
     * Joint: union of both voter sets minus self.
     */
    private val otherVoters: Set<NodeId>
        get() = state.membershipState.electionTargets(transport.selfId)

    /**
     * All members (voters + learners) other than self — the AppendEntries recipients.
     * Joint: union of all members from both configs minus self.
     */
    private val otherMembers: Set<NodeId>
        get() = state.membershipState.replicationTargets(transport.selfId)

    // ── Actor-only mutable state ──────────────────────────────────────────────

    // Candidate state
    private val votesGranted = mutableSetOf<NodeId>()

    // Pre-vote probe state — set while a pre-vote round is in flight, null otherwise
    private var preVoteTerm: Long? = null
    private var preVoteRound: Long = 0L
    private val preVotesGranted = mutableSetOf<NodeId>()

    // Leader state
    private val pending = mutableListOf<Pair<Long, CompletableDeferred<LogEntry>>>()

    /**
     * At most one membershipState change in flight at a time (one-change-at-a-time rule).
     * Completed when C_new commits; failed on any leadership relinquish or close.
     * Not on [pending] — config entries are internal, withheld from [RaftNode.committed].
     */
    private var pendingConfigChange: CompletableDeferred<ClusterConfig>? = null

    // §7 InstallSnapshot transfer — leader-only chunked send, extracted to SnapshotSender (one chunk in
    // flight per peer; await-ack-then-next). Declared before `init` per the machine-field ordering rule
    // (#1077). chunkBytes stays in the engine (it reads transport/raftConfig); the machine's only
    // side-effect is loading the stored snapshot bytes.
    private val snapshotSender = SnapshotSender(storage, ::chunkBytes)

    // §7 InstallSnapshot reassembly state — follower-only (in-order chunk accumulation), bounded by
    // raftConfig.snapshotTotalCeiling so a peer choosing `done` can't grow the buffer forever (#1881).
    private val snapshotReceiver = SnapshotReceiver(raftConfig.snapshotTotalCeiling)

    // Timer jobs (cancelled/restarted by actor)
    // timer jobs are children of scope and die with it; Close only stops the actor loop
    private var electionJob: Job? = null

    /** This node is too old for its log, and has already let the others stand first since it last heard a leader. See [onElectionTimeout]. */
    private var letOthersStandFirst = false
    private var heartbeatJob: Job? = null

    // Where the leader waits for its next heartbeat: a late one costs it its office (#4978). Only the wait is there. A loop that ran there as a whole would
    // fill [cmd] with ticks while the engine gets no turn, and they would all go out at once.
    private val timed = scope.coroutineContext.keepingTime().withStrictTimers().minusKey(Job)
    private var quorumCheckJob: Job? = null

    // CheckQuorum: voters (other than self) from whom any response arrived in the current window.
    // Reset each tick. Leader-only.
    private val recentVoterContacts = mutableSetOf<NodeId>()

    // §6.4 ReadIndex state — leader-only, extracted to ReadIndexTracker. It owns the pending-read queue,
    // the per-voter last-ACK round, the heartbeat round nonce (the engine stamps sends via
    // readIndexTracker.round and bumps it in onHeartbeat), the current-term no-op gate, and the
    // freshness/quorum arithmetic; the engine keeps all send/trace/deferred.complete side-effects at the
    // call site. Reset on becomeLeader; failed on relinquishToFollower. Declared before `init` per the
    // machine-field ordering rule (#1077) — the actor's teardown calls readIndexTracker.failAll(...).
    private val readIndexTracker = ReadIndexTracker()

    // Leader-lease state: true while this node has heard from a live leader recently enough
    // that triggering an election would be disruptive. Cleared on stepDown and after electionTimeoutMin.
    private var leaderAlive = false
    private var leaderLeaseJob: Job? = null

    /** Whom a voter that this node knows named as leader. See [askWhoLeads]. */
    private val vouchedLeader = VouchedLeader()

    /** Active for as long as [askWhoLeads] must not ask again. */
    private var askedWhoLeadsJob: Job? = null

    /** The highest term for which [heedVouch] has warned of two leaders. It does not warn of a lower one, or a liar that goes back and forth could fill the log. */
    private var warnedOfTwoLeadersIn: Long = -1L

    // §3.10 Leadership transfer state — leader-only, extracted to LeadershipTransferMachine. It owns the
    // tri-state (target/deferred/auto-timeout-job) as one all-or-none InFlight record. Cleared on
    // becomeLeader (reset) and relinquishToFollower (onLeadershipRelinquished). Declared before `init` per
    // the machine-field ordering rule (#1077) — the actor's teardown calls transfer.fail(...). The machine
    // launches only the auto-timeout timer, which re-enters the actor via cmd.trySend(TransferTimeout).
    private val transfer = LeadershipTransferMachine(
        scope = scope,
        raftConfig = raftConfig,
        signalTimeout = { epoch -> cmd.trySend(EngineCommand.TransferTimeout(epoch)) },
    )

    /** Whom this node hands over to while it is a caretaker. It outlives the term, see [SuccessorSearch]. */
    private val successors = SuccessorSearch(scope, shortestWait = raftConfig.electionTimeoutMax)

    // ── Metric instrumentation state (actor-only) ─────────────────────────────

    /** Start mark for each in-flight propose, keyed by log index. */
    private val proposeStartTimes = mutableMapOf<Long, TimeSource.Monotonic.ValueTimeMark>()

    /**
     * Start mark for the current election term, or `null` if this node is not a candidate.
     * Reset to `null` on [becomeLeader] or when a new election fires (the old term timed out).
     */
    private var electionStartTime: TimeSource.Monotonic.ValueTimeMark? = null

    /** Term for which [electionStartTime] was recorded — used to emit [RaftMetric.ElectionTimedOut]. */
    private var electionStartTerm: Long = 0L

    /**
     * `true` once [reportTermPinnedAtCeiling] has logged its `warn`, latching it to **once per node**.
     *
     * The condition it reports is permanent (terms never decrease) and re-checked on every election
     * timeout, so an unlatched `warn` would fire for the life of the process — at the default
     * [RaftConfig] timings roughly 4 lines/second, forever, on a node that by construction never
     * recovers. That buries every other diagnostic, which is the exact opposite of what #1886 buys, and
     * is worse still on a mobile target. Every other `warn` in this engine reports a *transient* event.
     *
     * The **metric** is deliberately NOT latched: [RaftMetric.ElectionSuppressedTermCeiling] is a level a
     * consumer samples, so it must keep being emitted. Log once, measure continuously.
     */
    private var ceilingWarnLogged: Boolean = false

    /**
     * The `(sender, position)` of the most recent snapshot chunk rejected by `snapshotTotalCeiling`,
     * or `null` if none has been. Read by [reportSnapshotRejectedSizeCeiling] to tell a *repeat* from
     * a first occurrence.
     *
     * One pair, not a set: the only thing needed is whether the previous rejection was the same, and a
     * per-peer map would be unbounded state a remote peer controls the keys of.
     */
    private var lastSnapshotSizeRejection: Pair<NodeId, SnapshotMeta>? = null

    /**
     * `true` once [reportSnapshotRejectedSizeCeiling] has logged its `warn`, latching it to **once per
     * node** — the same "log once, measure continuously" split as [ceilingWarnLogged].
     *
     * Both halves are load-bearing here. The `warn` waits for a *repeat* because a single rejection is
     * the resource bound working as designed against a peer feeding an unbounded `done = false` stream
     * (#1881), which is not an operator's problem; it is the *sustained* case — an honest leader whose
     * snapshot genuinely exceeds this ceiling, restarting from `0` forever — that is a
     * misconfiguration and needs a name above `debug`. And it latches because otherwise a hostile peer
     * that alternates snapshot positions in pairs mints a fresh `warn` per streak, one frame each: a
     * log-amplification lever handed to the very sender this bound exists to contain. Once per node
     * costs an operator nothing, since the condition the `warn` reports does not clear on its own —
     * `snapshotTotalCeiling` is read when the node is built, so raising it means a restart anyway.
     */
    private var snapshotSizeRejectionWarnLogged: Boolean = false

    /**
     * `true` once [reportSnapshotChunkEnvelopeOverBudget] has logged its `warn`, latching it to **once
     * per node** — the same "log once, measure continuously" split as [snapshotSizeRejectionWarnLogged].
     *
     * Latched for a plainer reason than that one: the condition is checked on every heartbeat divert
     * for every stranded peer, so an unlatched `warn` would repeat at the heartbeat interval for as
     * long as the misconfiguration stands. Nothing about the second occurrence adds information — the
     * remedy is the same two numbers — and the [RaftMetric.SnapshotChunkEnvelopeOverBudget] emit is
     * deliberately *un*latched for the case where repetition is the signal.
     *
     * Not re-armed when the budget recovers. That is the conservative direction: the alternative is a
     * `warn` per flap for a transport whose published budget oscillates, which is the shape most
     * likely to produce one.
     */
    private var snapshotEnvelopeOverBudgetWarnLogged: Boolean = false

    /** Whether [noteWhetherTooOld] has warned. Once per node, as with [ceilingWarnLogged]. */
    private var needsUpdateWarnLogged: Boolean = false

    // ── Wedge detection (#1898) ───────────────────────────────────────────────
    /**
     * How many leader→peer frames this node has refused in a row, without accepting one and without
     * its own commit index moving. Reset by both of those; read by [noteRefusedLeaderFrame].
     *
     * Deliberately **not** per sender. A per-sender run would let a peer alternating between two
     * identities keep every individual run below the threshold and suppress the report entirely —
     * the mirror image of the amplification the latch prevents.
     */
    private var refusedLeaderFrameRun: Int = 0

    /**
     * The commit index the current [refusedLeaderFrameRun] was accumulated at. A change means this
     * node made progress of its own, so the run restarts.
     */
    private var refusedLeaderFrameRunCommitIndex: Long = 0L

    /**
     * The voter set held when [noteRefusedLeaderFrame] last emitted, or `null` if it never has —
     * the latch key, giving one report per voter-set epoch.
     *
     * The set itself rather than a counter, because it is also what the report *says*: a second
     * report under the same voter set would carry the same diagnosis. A node whose voter set changes
     * has, by definition, accepted a frame carrying a config, which is precisely the thing that ends
     * this wedge and is worth reporting again if it recurs.
     */
    private var wedgeReportedAtVoters: Set<NodeId>? = null

    /**
     * How many same-term leader→peer frames [adoptLeaderForTerm] has refused in a row at
     * [RefusalGate.ForgedLeaderForTerm], reset by any frame it *admits*. Read by
     * [noteLeaderPinRefusal] (#2674).
     *
     * Separate from [refusedLeaderFrameRun] rather than shared with it, and that is forced rather
     * than chosen: [onMessage] zeroes that counter for every leader→peer frame clearing both dispatch
     * gates, which is every frame that reaches this gate at all. See [noteLeaderPinRefusal].
     */
    private var leaderPinRefusalRun: Int = 0

    /**
     * The `(term, established)` pin [noteLeaderPinRefusal] last reported under, or `null` if it never
     * has — the latch key, giving one report per pin epoch. See [noteLeaderPinRefusal].
     */
    private var leaderPinDenialReportedFor: LeaderForTerm? = null

    // ── Per-term leader identity (#1906) ──────────────────────────────────────
    /**
     * The term [leaderForTermId] was recorded for, or `-1` before any leader has been recorded.
     * Read only through [leaderForTerm] / [adoptLeaderForTerm] — a bare read is meaningless without
     * the term comparison.
     *
     * **Why two fields rather than a bare `NodeId?`.** The pin is a *fact about a term*, so it has to
     * carry the term it belongs to; a lone identity would have to be explicitly cleared at every site
     * that moves `currentTerm`, and would silently go wrong the day one of them is missed. Storing the
     * term makes staleness self-evident at the read: a pin whose term is not the current one simply
     * is not a pin. That holds for all **three** `currentTerm` writers — [persistTermAndVote] (from
     * [startRealElection] and [stepDown]) and the init-restore in the `init` block, which the #1906
     * enumeration did not count and which raises the term without touching `_leader` at all. A `Pair`
     * or a small holder would read the same; two plain fields just avoid an allocation per election.
     *
     * The same argument is why the durable record is [LeaderForTerm] and not a bare id, and why it is
     * written as one unit: these two fields ARE that record, held in memory.
     *
     * Plain `var`s are correct here: every read and write is on the engine's actor loop, which is
     * single-threaded by construction ([ceilingWarnLogged] and `serial` are the precedent).
     */
    private var leaderForTermTerm: Long = -1L

    /** The node established as leader for [leaderForTermTerm]. See [leaderForTermTerm]. */
    private var leaderForTermId: NodeId? = null

    /**
     * The node established as leader for the **current** term, or `null` when this term's leader is
     * genuinely still unknown (a fresh node, or a node that just bumped its own term to campaign).
     *
     * Deliberately **not** the same value as `_leader`, and the two answer different questions:
     *
     * | | Question | Lifecycle |
     * |---|---|---|
     * | `_leader` | who do I believe is a live leader I can **talk to** | cleared on step-down |
     * | [leaderForTerm] | who was **established** as leader for this term | sticky for the term, durable |
     *
     * §5.2 Election Safety permits at most one leader per term, so the second answer cannot change
     * once known — which is exactly what makes it usable as an authority, and why [onTimeoutNow]
     * authenticates its sender against this rather than `_leader` (#1900). Proposal forwarding keeps
     * reading `_leader`: it must not route a proposal to a leader that has just stood down.
     *
     * **Durable since #1900.** [pinLeaderForTerm] writes through to [RaftStorage.saveLeaderForTerm] and
     * the `init` restore reads it back, so a node that restarts inside a term comes back holding the
     * identity it established for it. That is what lets [onTimeoutNow] require a match outright
     * instead of admitting the whole no-known-leader window.
     *
     * The restore keeps only a record whose term **equals** the term it restored (#2000), so it can
     * seed no state an in-process [pinLeaderForTerm] could not. That is a bound in its own right, not
     * a restatement of the staleness check below: a record for a term *above* the restored one is not
     * made invisible by that check, it merely lies dormant until this node reaches the term it names.
     * See the `init` block for the whole argument.
     */
    private val leaderForTerm: NodeId?
        get() = leaderForTermId.takeIf { leaderForTermTerm == state.currentTerm }

    /**
     * Record [id] as this term's leader, overwriting any pin left over from an earlier term, and
     * persist it so a restart inside this term recovers it (#1900).
     *
     * **Storage-first**, like [persistTermAndVote]: a crash between the durable write and the
     * in-memory assignment loses nothing (the restore reads the record back), while the reverse order
     * would let this node act on a pin it has no memory of after a restart — which is the state this
     * change exists to remove. Called at most once per term from each of its two sites, so the write
     * cadence matches [RaftStorage.saveTermAndVotedFor]'s rather than the heartbeat's: the
     * [adoptLeaderForTerm] caller reaches it only when the term holds no pin yet, and [becomeLeader]
     * runs once per term by construction.
     */
    private suspend fun pinLeaderForTerm(id: NodeId) {
        storage.saveLeaderForTerm(state.currentTerm, id)
        leaderForTermTerm = state.currentTerm
        leaderForTermId = id
    }

    /**
     * Adopt-if-unset-else-must-match: `null` if [from] may act as this term's leader,
     * [RefusalGate.ForgedLeaderForTerm] if some *other* node was already established as leader for this
     * term — in which case, by §5.2, one of the two frames is forged and the caller must drop the one
     * it is holding and attribute the drop.
     *
     * This is the whole of #1906. `_leader` used to be assigned straight from whichever leader→peer
     * frame arrived last, so an ordinary same-term `AppendEntries` from any voter redirected a
     * victim's belief to its sender — and [onTimeoutNow] authenticated its sender against `_leader`
     * (it reads this pin instead since #1900), so the poisoned belief turned a second frame into a
     * pre-vote-less election on demand. Two frames, from a peer that was never leader.
     *
     * **With honest claimants, the rule rejects no legitimate adoption** (`LeaderForTermPinTest`):
     * a term's pin is set exactly once, on the first armed leader-contact of that term or on winning
     * it, and a term change invalidates it. So every legitimate `null → L`
     * adoption still happens — on first contact, in the next term, and from a Candidate that lost (a
     * Candidate at term `T` got there by bumping to `T`, so it holds no pin for `T`). A mismatch
     * requires two same-term leaders, which Election Safety forbids.
     *
     * Since #1900 a restart *inside* a term is no longer one of those adoptions: the pin is durable, so
     * the restarted node comes back holding `L` and takes the `established == from` path instead. That
     * is the point — it is what lets [onTimeoutNow] require a match outright. A restart across a term
     * boundary is unchanged: the restored record is for the older term, so it reads as no pin at all.
     *
     * **Disposition: drop the frame.** Not a clamp — an identity has no conservative in-range reading,
     * and clamping one launders a forgery into the most favourable valid value (#1817). Not a throw —
     * this runs inside the engine's actor loop, whose `try`/`finally` has no `catch`, so a throw would
     * convert one remote frame into permanent node death (#1818). Not a reply either — but for a weaker
     * reason than [committedTermFloorRefusal]'s: there, no honest sender can emit the frame at all, so
     * there is nobody to answer. Here the dropped frame may well be the honest leader's (see below), and
     * the reason not to answer is simply that no reply helps — the recipient cannot tell the two senders
     * apart, so it has nothing to say that the honest one could act on.
     *
     * **Residual exposure: the pin is first-claim-wins, and that is not authorization.** Which of the
     * two candidates gets established is decided by arrival order, not by evidence. A forger that lands
     * the *first* leader-contact of a term pins itself, and this node then drops the real leader's
     * frames for the rest of that term. [RaftMetric.LeaderPinDenial] reports a sustained refusal run
     * locally; neither claimant receives a refusal reply. It is inherent to
     * deciding between two unauthenticated claims from local state alone: **a local predicate cannot
     * substitute for authorization** when the attack value is also a reachable legitimate value
     * (#1880). Closing it needs the mechanism tracked in #1907, not a better local check.
     *
     * Where the forger must be a **current voter** — i.e. wherever [onMessage]'s §5.2/§8 gate is armed
     * — the pin protects an established leader belief from later replacement and keeps
     * [onTimeoutNow] tied to that identity. This is an **integrity/liveness tradeoff**: under the
     * previous last-write-wins behaviour, an honest frame arriving after a false claim could restore
     * progress; with the pin, that frame is refused for the term. Preventing belief hijacking does
     * not remove this liveness cost.
     * The ruling in #2674 retains this armed first-claim-wins rule and accepts the term-scoped denial:
     * a restart retains the pin,
     * while a term change re-opens adoption. `ArmedLeaderPinTest` covers both arrival orders,
     * durable restore and recovery. This detects a conflict; it does not authenticate either
     * claimant. Replacing the pin would restore belief hijacking and change [onTimeoutNow]
     * authorization; authenticated election evidence needs a separate protocol design.
     *
     * **The unarmed window buys no protective benefit from taking a pin (#2674).** While
     * `state.membershipState.voters` is empty this node holds no witness at all: [onMessage]'s gate
     * carves itself out so a pre-bootstrap learner seed can be caught up by a leader it has no way to
     * recognise, and *every* peer that can put a frame on the fabric is therefore eligible to be
     * first. A pin taken there would be a durable commitment made on no evidence whatsoever, and the
     * damage is the same durable **denial of progress** the armed case accepts: the seed drops the
     * honest leader's every frame for the term, never completes its join, never applies a config,
     * never arms the gate, and (the pin being written through to [RaftStorage.saveLeaderForTerm])
     * comes back holding the same refusal after a restart. Only a *cluster* term advance ends it,
     * which is precisely what a healthy cluster is built never to do. Measured on this repo's own
     * harness: with the early return in [onAppendEntries] removed — the pre-#1906 shape — the same
     * scenario catches up and is promoted.
     *
     * So in that window the frame is **admitted without pinning**. Nothing protective is given up:
     * the pin's two consumers are this rule and [onTimeoutNow], and a node with no voters has no
     * election to be robbed of — `electionTargets` is empty, so it cannot win one — while
     * [onTimeoutNow] now refuses at [RefusalGate.TimeoutNowSenderNotEstablishedLeader] rather than
     * matching an identity a stranger chose, which is *stricter* than what the pin bought there. The
     * instant this node applies a config that seats voters, the gate arms, the next leader-contact
     * pins normally, and everything above resumes. Deliberately **not** a relaxation of the
     * *enforcement* side: a pin that exists while unarmed was established while this node did hold a
     * witness (or was restored from its own storage), and refusing a mismatching sender against it is
     * the same protection the armed case gets.
     *
     * Logged at `debug`, like its sibling drops, deliberately: the caller is an unauthenticated remote
     * peer that can repeat the frame at will, so a `warn` here would be a log-flood lever. Since #2033
     * the drop also names itself on the trace, so isolated refusals remain visible too:
     * [demoteToFollowerOnLeaderContact] runs immediately above and emits
     * `BecomeFollower(AppendEntriesFromLeader)` **only** when this node was still Leader or Candidate,
     * so reached as an ordinary Follower — the common case — the refusal used to produce nothing at all
     * and was indistinguishable from a §5.3 consistency-check drop a screen later.
     *
     * Returns the gate rather than emitting it so this stays one decision with one caller-owned
     * side-effect, matching [batchRefusal] / [snapshotChunkRefusal] / [committedTermFloorRefusal] and
     * the module's `SnapshotSender` / `SnapshotReceiver` convention. It is `suspend` for the durable
     * [pinLeaderForTerm] write on the *adopting* path, not for the refusing one.
     */
    private suspend fun adoptLeaderForTerm(from: NodeId, rpc: String): RefusalGate? {
        val established = leaderForTerm
        if (established == null) {
            // #2674 — the unarmed window: no voter witness, so no durable commitment. See the KDoc.
            if (state.membershipState.voters.isEmpty()) {
                debug {
                    "$rpc($from): admitted WITHOUT pinning — this node knows no voters, so every sender " +
                        "is eligible to be first and a pin here would be a durable denial of join taken " +
                        "on no evidence (#2674). The next leader-contact after a config seats voters pins."
                }
            } else {
                pinLeaderForTerm(from)
            }
            leaderPinRefusalRun = 0
            return null
        }
        if (established != from) {
            debug {
                "$rpc($from): DROP — ${established.value} is already established as leader for term " +
                    "${state.currentTerm}; §5.2 permits one leader per term, so one of the two is " +
                    "forged — which one is not locally decidable, and the pin is first-claim-wins"
            }
            noteLeaderPinRefusal(established, from)
            return RefusalGate.ForgedLeaderForTerm
        }
        leaderPinRefusalRun = 0
        return null
    }

    /**
     * Observe one frame refused at [RefusalGate.ForgedLeaderForTerm], and name the denial once the run
     * has gone on long enough to be a condition rather than an incident (#2674).
     *
     * **Changes no decision**, exactly like [noteRefusedLeaderFrame]: the frame is dropped either way
     * and that stays correct, because which of the two same-term claimants is honest is not locally
     * decidable. Read it as *"I am refusing everything the node I pinned did not send"*, never as
     * *"the pinned node is hostile"*.
     *
     * ### Why this cannot be [RaftMetric.WedgeSuspected]
     *
     * It is the same shape of report and it is deliberately a different one. `WedgeSuspected` is
     * raised only by the two gates at [onMessage]'s **dispatch boundary**, and [onMessage] zeroes
     * `refusedLeaderFrameRun` for every leader→peer frame at or above our term that clears *both* of
     * them — which every frame reaching a handler has done by definition. So the run is reset
     * immediately before this gate ever sees a frame, and a report built on that counter
     * **structurally cannot fire here**: measured at 5001 refusals with an empty metric list.
     * [RefusalGate.wedgeGate] records the same conclusion from the other side. This carries its own
     * counter for that reason, and its own identities: a wedge report says which voter set is doing
     * the refusing, which is meaningless here — what a reader needs is *who is pinned* and *who is
     * being refused*, and those two together are the whole diagnosis.
     *
     * ### The run, and the latch
     *
     * The run is reset by [adoptLeaderForTerm] **admitting** a frame — a fresh adoption, or one from
     * the node already established — which is the exact negation of the condition: a node the term's
     * established leader is reaching is not being denied by its own pin. A commit-index clause would
     * be a second, weaker way of saying the same thing (a node refusing every leader frame commits
     * nothing), so it is not added.
     *
     * Latched per **pin epoch** — the `(term, established)` pair — for [RaftMetric.WedgeSuspected]'s
     * reason: everything reported is a function of that pair, and a finer latch (per refused sender,
     * say) would be a log-amplification lever handed to the peer this refusal exists to contain. The
     * pin is write-once within a term, so one report per epoch is exactly one per denial episode. A
     * peer cannot mint epochs cheaply either: re-arming needs our term to move, and once our term is
     * *above* the honest leader's its frames take the §5.1 stale-term reply instead of this gate, so
     * each extra report costs the attacker a full cluster term advance — which is also the one thing
     * that ends the denial.
     *
     * Never throws: reached from the actor loop on a path a remote frame controls, so a `require`
     * here would convert one hostile frame into permanent node death (#1818).
     */
    private fun noteLeaderPinRefusal(established: NodeId, from: NodeId) {
        leaderPinRefusalRun++
        if (leaderPinRefusalRun < WEDGE_SUSPECTED_RUN) return
        val epoch = LeaderForTerm(state.currentTerm, established)
        if (epoch == leaderPinDenialReportedFor) return
        leaderPinDenialReportedFor = epoch

        emitMetric(
            RaftMetric.LeaderPinDenial(
                pinnedLeader = established,
                refusedSender = from,
                term = state.currentTerm,
                run = leaderPinRefusalRun,
            )
        )
        logger.warn {
            "[raft:${transport.selfId}] LEADER PIN DENIAL — refused $leaderPinRefusalRun same-term " +
                "leader→peer frames in a row (threshold $WEDGE_SUSPECTED_RUN) because term " +
                "${state.currentTerm} is pinned to ${established.value}, and the latest was from " +
                "${from.value}. §5.2 permits one leader per term, so one of the two is forged and which " +
                "one is NOT locally decidable — the pin is first-claim-wins. Nothing local clears this: " +
                "only a cluster term advance re-opens adoption, and the pin is durable, so restarting " +
                "this node brings it back. If ${from.value} is in fact the leader, this node can no " +
                "longer be caught up in place; bring it back as a NEW member — a fresh NodeId over " +
                "EMPTY storage, admitted by an ordinary single-server membership change. Do NOT wipe " +
                "storage under the same NodeId: it returns having forgotten a term it already voted in " +
                "and votes again, which is a §5.2 Election Safety violation (#2674)."
        }
    }

    // ── Client-proposal forwarding state (§8) — actor-teardown-touched ─────────
    // MUST stay declared BEFORE the `init` block below (which launches the actor).
    // The actor's `finally` teardown calls forwarder.failAll(...), which dereferences
    // the machine's maps; when the scope is cancelled during construction that teardown
    // can run before the constructor reaches a declaration placed after `init` → NPE.
    // Keep alongside the other pending-state fields the teardown touches
    // (pending/pendingConfigChange/readIndexTracker/transfer*). See #1077.
    //
    // Extracted to ProposalForwarder (§8): it owns the outstanding forwards awaiting a
    // ForwardResponse, the ones parked while no leader is known, and the monotonic
    // correlation nonce; the engine keeps all send/deferred.complete side-effects at the
    // call site. Drained by flushWaitingForLeader after every non-Close command, released by
    // EngineCommand.ReapCancelledForwards when a caller cancels; failed on actor teardown.
    private val forwarder = ProposalForwarder()

    /** See [ProposalForwarder.heldCount]: a test's view of retained forwards, confined the same way. */
    val forwardsHeld: Int get() = forwarder.heldCount

    /**
     * The shared consensus core — term/vote, log, commit/snapshot boundary, membership, and the
     * leader-side replication indices. Declared BEFORE the `init` block (#1077): the actor's
     * teardown and the init-restore coroutine both dereference these fields, so `state` must be
     * initialized before the launch below.
     *
     * **Ordering foot-gun.** Because `state` is declared this far down the class body, every field or
     * property *above* it that touches `state` must do so **lazily** — the peer-set helpers (`otherVoters`
     * / `otherMembers`) and the log-derived getters are `get()`-computed, so they read `state` only when
     * *invoked* (always after construction), never during field initialization. A new **eager** `val x =
     * state.something` placed above this line would observe an uninitialized `state` and NPE. When adding a
     * field that needs `state` in its initializer, either keep the reference lazy or move `state` up to the
     * top of this pre-`init` block (its only constructor input is the `bootstrapConfig` parameter, so it can
     * be initialized first without depending on any other field).
     */
    private val state = RaftState(
        bootstrapConfig,
        // Half the shortest election timeout, in heartbeats. Rounded down, an answer would often be late by the phase alone.
        patience = ceil(raftConfig.electionTimeoutMin / 2 / raftConfig.heartbeatInterval).toInt(),
        knows = knows,
    )

    init {
        scope.launch {
            // Restore persisted state
            state.currentTerm = checkedRestoredTerm(storage.term())
            state.votedFor = storage.votedFor()
            // Recover the per-term leader identity (#1900) — keeping the record ONLY when it is a fact
            // about the term just restored (#2000). Anything else is dropped, and this node relearns
            // the term's leader from its first AppendEntries.
            //
            // **Why not the raw seed this used to be.** The old argument was that [leaderForTerm]
            // decides relevance at every read, so a record for any term but this one is invisible
            // there. That reasons only about the term the node restores *at*, where its stated worst
            // case does hold — a wrong pin there costs liveness for the remainder of that one term.
            // But the read decides relevance by EQUALITY with `currentTerm`, so a record restored at
            // `(T + 1, L)` while `currentTerm` is `T` is invisible only *at first*: it lies dormant
            // and arms itself the moment this node reaches `T + 1`, which it does on its own — by
            // adopting the term from a peer, or by winning its own election. The exposure is not "the
            // remainder of one term"; it is a term the node had not seen when it restored.
            //
            // The state that reaches is one other guards' safety arguments assume cannot happen: a
            // Candidate holding a live pin for its OWN term. [startRealElection] is the only site
            // assigning [Office.Candidate] and it runs `persistTermAndVote(currentTerm + 1, …)`
            // first, which is exactly why a Candidate normally holds no pin for its own term. Today
            // [onTimeoutNow]'s `|| Candidate` disjunct is what contains that variant, and its comment
            // cites this restore as the one path that makes the arm live (#1999). Do not delete that
            // arm on the strength of an unreachability argument: this bound is what would earn it,
            // and a bound is not a reason to drop a guard that holds regardless.
            //
            // **Discard, never clamp.** A leader identity is an authorization token, not a
            // measurement, so it has no conservative in-range reading: stamping the record with
            // `currentTerm` would INVENT a pin for a term this node never observed — the
            // forgery-laundering of #1817, and the disposition [adoptLeaderForTerm] already takes on
            // the wire equivalent.
            //
            // **Kept on EQUALITY, not merely on `restored.term <= currentTerm`.** A record below
            // `currentTerm` is already inert, so the two rules are behaviourally identical today — but
            // the reason it is inert is an *argument* (the term only ever increases, and the read
            // compares equality), and resting on one of those is what this line just paid for (#1965,
            // #1886). Equality costs the same single comparison and buys a structural postcondition
            // instead: after this, the in-memory pin is either absent or a fact about `currentTerm`,
            // which is exactly what [pinLeaderForTerm] — the only other writer of these two fields —
            // establishes. The restore can then produce no state an in-process write cannot.
            //
            // No refuse-to-start bound, unlike [checkedRestoredTerm]: this is not §5.1/§5.2 safety
            // state, the input is the consumer's own torn storage rather than a hostile frame, and
            // throwing would turn a lost write into a node that cannot boot. Storage that can corrupt
            // this can corrupt `votedFor`, and that is the check worth having. Only the in-memory seed
            // is gated — the durable record is left alone, and the next [pinLeaderForTerm] overwrites
            // it. Logged at debug rather than traced because neither the actor nor its `trace` flow
            // exists yet at this point in `init`.
            storage.leaderForTerm()?.let { restored ->
                if (restored.term == state.currentTerm) {
                    leaderForTermTerm = restored.term
                    leaderForTermId = restored.leaderId
                } else {
                    debug {
                        "init-restore: DISCARD leaderForTerm(term=${restored.term}, " +
                            "leader=${restored.leaderId.value}) — restored currentTerm is " +
                            "${state.currentTerm}, so the record is not a fact about it"
                    }
                }
            }
            // Recover the snapshot baseline FIRST: a persisted snapshot is by definition committed, so
            // seed snapshotIndex/Term, the compaction floor, and commitIndex from it. This must happen
            // BEFORE the log load so `snapshotIndex` is known when we filter the persisted entries.
            storage.loadSnapshot()?.let { stored ->
                // Bound the metadata BEFORE adopting any of it (#1887): `state.snapshotIndex` seeds the
                // positional log math, the compaction floor, `commitIndex`, and the `snapshotIndex + 1`
                // filter on the line below, so an unchecked value poisons all four at once.
                val meta = checkedRestoredSnapshotMeta(stored.meta)
                state.snapshotIndex = meta.lastIncludedIndex
                state.snapshotTerm = meta.lastIncludedTerm
                // Seed the membershipState baseline from the snapshot so a node that crashed after compacting
                // past a config change recovers under that change (the config entry is gone from the log).
                state.snapshotConfig = meta.config
                state.snapshotNeeds = meta.needs
                state.snapshotVotersSince = meta.lastIncludedIndex
                _compactionFloor.value = state.snapshotIndex
                if (state.currentCommitIndex < state.snapshotIndex) {
                    state.currentCommitIndex = state.snapshotIndex
                    if (state.snapshotIndex <= state.lastReadable) _commitIndex.value = state.snapshotIndex
                }
            }
            // Load only entries ABOVE the snapshot floor. `saveSnapshot` is durable-before-discardLogPrefix
            // (#1221): a crash in that window leaves storage holding the snapshot AND the un-discarded prefix
            // (entries with index <= snapshotIndex). Loading `entries()` unfiltered would put the compacted
            // prefix into the in-memory log, and the positional log math (RaftLogMath: log[index - snapshotIndex
            // - 1], which assumes the list begins at snapshotIndex + 1) would then silently return the wrong
            // entry for every lookup. Filtering here restores the invariant regardless of the crash window.
            state.append(checkedRestoredEntries(storage.entries(state.snapshotIndex + 1)))
            // Recompute effective membershipState from the recovered log + snapshot (restart recovery).
            // This is load-bearing: a node that crashed mid-transition comes back under exactly
            // the config its durable log justifies — no special restart path needed.
            recomputeMembership()
            noteWhetherTooOld()
            // Set initial role (consults membershipState.isLearner, so must run after recomputeMembership)
            office = restingOffice()
            // Start actor and message subscription
            startActor()
            resetElectionTimeout()
            launch {
                transport.incoming.collect {
                    try {
                        cmd.send(decodeInbound(it))
                    } catch (_: ClosedSendChannelException) {
                        return@collect // channel closed — node is shutting down
                    }
                }
            }
            launch { snapshots.collect { cmd.trySend(EngineCommand.Compact) } }
        }
    }

    /**
     * Turn one inbound envelope into the command the actor should see — the decoded frame, or the
     * report that it could not be decoded (#2051).
     *
     * **The decode is the one point on the inbound path where the frame is still bytes**, i.e.
     * upstream of every guard [refuseFrame] covers, and before this it was the only point that could
     * still *throw*. A throw here escapes the `collect` lambda, escapes the `launch` around it, and
     * lands in the constructor-injected [scope] — no `SupervisorJob`, no `CoroutineExceptionHandler`
     * on the path — so one undecodable frame killed the node and everything else the consumer had
     * structured under that scope. That is exactly what #1818's "never `throw` on a remote-frame-
     * controlled path" rule exists for, honoured everywhere downstream of dispatch and skipped here.
     *
     * **The ordinary trigger is version skew, not an attacker.** [raftCbor] sets `ignoreUnknownKeys`,
     * which tolerates an unknown *field* from a newer peer but not an unknown sealed-class
     * **discriminator**: a peer one version ahead sending a [RaftMessage] variant this build does not
     * declare lands here, and a rolling upgrade across a voter set is the normal case. A corrupt link
     * or a hostile peer reaches it for the cost of arbitrary bytes.
     *
     * **The guard is `Throwable`-wide on purpose, and that width is a policy choice rather than a
     * measured one — stated plainly so the next reader does not mistake it for either.** Measured:
     * every decode failure reachable from the wire at kotlinx-serialization 1.11 is a
     * `SerializationException`. The unknown discriminator throws the base type from the polymorphic
     * subclass lookup; truncation and a bad major type throw `CborDecodingException`, which is a
     * *subtype* of it (and `internal` to the cbor module, so unnameable here anyway); and the
     * length-bound arms that used to be the obvious route to a `NegativeArraySizeException` now
     * reject with `CborDecodingException` too. A `catch (SerializationException)` would pass
     * `UndecodableFrameTest` today — that was checked, not assumed.
     *
     * Width is still right, for three reasons that do not depend on that taxonomy holding. The format
     * contract is wider than the current behaviour: `BinaryFormat.decodeFromByteArray` documents
     * `IllegalArgumentException` alongside `SerializationException`, so a narrow catch is already
     * outside what the interface promises. #1818's rule is about the *path*, not the library — the
     * width that belongs here is "anything a remote peer's bytes can cause", and pinning it to a
     * third-party exception hierarchy makes a dependency bump able to reintroduce node death silently.
     *
     * And there is one live case outside the whole `Exception` branch: [raftCbor]'s `ignoreUnknownKeys`
     * **skips an unknown value recursively**, so a hostile frame nesting an unknown key deeply enough
     * throws `StackOverflowError`. That is an `Error`, so it clears not only `catch (SerializationException)`
     * but `catch (e: Exception)` too — a narrow catch of either shape leaves it fatal. Only a
     * `Throwable`-wide guard covers it, which is why this one is.
     *
     * [runCatchingCancellable] is what keeps the width from swallowing cancellation: a
     * `CancellationException` still propagates, so scope teardown is unaffected.
     *
     * Non-suspend and side-effect-free apart from the log, so the pump stays a pure decode; the drop
     * is *reported* from the actor loop — see [EngineCommand.UndecodableMessage] for why.
     */
    private fun decodeInbound(envelope: RaftEnvelope): EngineCommand =
        runCatchingCancellable { raftCbor.decodeFromByteArray<RaftMessage>(envelope.bytes) }.fold(
            onSuccess = { EngineCommand.IncomingMessage(envelope.from, it) },
            onFailure = { failure ->
                // The exception is the most informative thing about the frame and the one thing the
                // trace event deliberately does not carry (its wording is a library detail and varies
                // by target, so it cannot be asserted on). Debug is where that belongs.
                debug {
                    "inbound: DROP ${envelope.bytes.size} undecodable bytes from " +
                        "${envelope.from.value} — ${failure.describeForLog()}"
                }
                EngineCommand.UndecodableMessage(envelope.from, envelope.bytes.size)
            },
        )

    /**
     * Report a dropped undecodable frame on [trace] (#2051).
     *
     * The whole handler: there is no state to touch, because there is no frame — only the attribution
     * that survives a failed decode. Not routed through [refuseFrame], which needs a [RaftMessage] to
     * name a [RaftMessageType] and a guard to name a [RefusalGate]; see
     * [RaftTraceEvent.FrameUndecodable] for why widening either to express "unknown" would be the
     * wrong trade.
     */
    private suspend fun onUndecodableMessage(from: NodeId, byteCount: Int) {
        emitTrace(RaftTraceEvent.FrameUndecodable(nextClock(), transport.selfId, from, byteCount))
    }

    /**
     * Tells the app when this build has become too old for the log, or no longer is, and fails the proposals that still wait for a leader. It runs
     * after each command, so nothing that changes the log can forget it, and before [flushWaitingForLeader] sends such a proposal. One that is
     * with a leader waits for the answer.
     */
    private fun noteWhetherTooOld() {
        if (state.tooOld == _needsUpdate.value) return
        _needsUpdate.value = state.tooOld
        if (!state.tooOld) return
        forwarder.failWaiting(LogNeedsUpdateException())
        if (needsUpdateWarnLogged) return
        needsUpdateWarnLogged = true
        logger.warn {
            "[raft:${transport.selfId}] the log holds an entry or a snapshot from a newer kuilt, and this one reads only up to needs=$knows. The app is given " +
                "nothing from there on, and its proposals fail, until this app is updated. Nothing is lost."
        }
    }

    private fun startActor() {
        scope.launch {
            try {
                for (c in cmd) {
                    val closing = c is EngineCommand.Close
                    when (c) {
                        is EngineCommand.IncomingMessage  -> onMessage(c.from, c.message)
                        is EngineCommand.UndecodableMessage -> onUndecodableMessage(c.from, c.byteCount)
                        is EngineCommand.Propose          -> onLocalPropose(c.command, c.requestId, c.needs, c.response)
                        is EngineCommand.ChangeMembership -> onChangeMembership(c.target, c.response)
                        is EngineCommand.ElectionTimeout  -> onElectionTimeout()
                        is EngineCommand.HeartbeatTick    -> onHeartbeat()
                        is EngineCommand.LeaseExpired     -> onLeaseExpired()
                        is EngineCommand.Compact          -> onCompact()
                        is EngineCommand.CommitCut        -> onCommitCut(c)
                        is EngineCommand.QuorumCheck      -> onQuorumCheck()
                        is EngineCommand.RequestReadIndex -> onRequestReadIndex(c.deferred)
                        is EngineCommand.TransferLeadership -> onTransferLeadership(c.target, c.response)
                        is EngineCommand.CancelTransfer   -> onCancelTransfer()
                        is EngineCommand.TransferTimeout  -> onTransferTimeout(c.epoch)
                        is EngineCommand.ReapCancelledForwards -> forwarder.reapCancelled()
                        is EngineCommand.InspectPeerState -> c.response.complete(peerStateKeys())
                        is EngineCommand.SendFailed       -> throw c.cause
                        is EngineCommand.Close            -> { cmd.close(); break }
                    }
                    noteWhetherTooOld()
                    if (!closing) flushWaitingForLeader()
                }
            } finally {
                // #1257 bug 2: cancel the leader's timer loops. becomeLeader launches heartbeatJob /
                // quorumCheckJob as `while (true)` coroutines; Close only stops the actor loop, so without
                // this they leak past close() (their re-arming delay keeps them alive forever). electionJob /
                // leaderLeaseJob are already cancelled on becomeLeader/stepDown, but cancel them here too so
                // close() is a complete leader-timer teardown regardless of the role we exit in.
                electionJob?.cancel()
                heartbeatJob?.cancel()
                quorumCheckJob?.cancel()
                leaderLeaseJob?.cancel()
                successors.stopWaiting()
                // Complete any in-flight (already-registered) proposals, config changes, reads, and
                // transfers so their callers don't hang.
                val cause = LeadershipLostException("node scope cancelled")
                failPending(cause)
                failPendingConfigChange(cause)
                readIndexTracker.failAll(cause)
                transfer.fail(LeadershipTransferException("node scope cancelled"))
                forwarder.failAll(cause)
                // #1257 bug 1: drain commands still BUFFERED in `cmd` — enqueued behind Close, or pending
                // when the scope was cancelled — and fail each command-carrying deferred. Without this a
                // Propose/RequestReadIndex/ChangeMembership/TransferLeadership/CommitCut parked in that
                // window would leave its CompletableDeferred uncompleted, hanging the caller's await()
                // forever (the same deferred-parks class as #1235). Close the channel first so no late send
                // can race in behind the drain; completeExceptionally on an already-resolved deferred (e.g.
                // a caller that cancelled) is a harmless no-op, so this is exactly-once by construction.
                cmd.close()
                val closed = NotLeaderException("node is closed")
                while (true) {
                    val buffered = cmd.tryReceive().getOrNull() ?: break
                    when (buffered) {
                        is EngineCommand.Propose            -> buffered.response.completeExceptionally(closed)
                        is EngineCommand.ChangeMembership   -> buffered.response.completeExceptionally(closed)
                        is EngineCommand.RequestReadIndex   -> buffered.deferred.completeExceptionally(closed)
                        is EngineCommand.CommitCut          -> buffered.response.completeExceptionally(closed)
                        is EngineCommand.TransferLeadership -> buffered.response.completeExceptionally(closed)
                        is EngineCommand.InspectPeerState   -> buffered.response.completeExceptionally(closed)
                        // No caller deferred to fail — enumerated (no `else`) so a future deferred-carrying
                        // EngineCommand variant forces a compile error here rather than silently hanging its
                        // caller on close, exactly like the exhaustive actor-dispatch `when` above.
                        is EngineCommand.IncomingMessage,
                        is EngineCommand.UndecodableMessage,
                        is EngineCommand.ElectionTimeout,
                        is EngineCommand.HeartbeatTick,
                        is EngineCommand.LeaseExpired,
                        is EngineCommand.Compact,
                        is EngineCommand.Close,
                        is EngineCommand.QuorumCheck,
                        is EngineCommand.CancelTransfer,
                        is EngineCommand.TransferTimeout,
                        is EngineCommand.SendFailed,
                        is EngineCommand.ReapCancelledForwards -> Unit
                    }
                }
            }
        }
    }

    // ── Persistence choke-points ──────────────────────────────────────────────

    /**
     * Returns [restored] if it is a term a real node could hold; otherwise refuses to start (#1855).
     *
     * ### The gap this closes
     *
     * #1846 put `MAX_PLAUSIBLE_TERM` at the [onMessage] dispatch boundary, which covers every term that
     * arrives in a *frame*. It does not cover the third way `state.currentTerm` is written: the restore
     * on the line this guards. A node whose durable term is out of range reloads it verbatim, and from
     * then on every frame it emits is dropped by peers as implausible while every frame it receives looks
     * stale — permanent, silent, single-node isolation with no diagnostic anywhere on the node itself.
     *
     * ### Why this is a refusal, not a clamp, and not a shrug
     *
     * **Not a clamp.** Rewriting a persisted term discards the record of which terms this node has
     * already voted in, so it can vote a second time in a term it has forgotten — §5.2 election safety,
     * a strictly worse fault than the lost liveness. Same reasoning that makes a term a *nonce* and not a
     * *quantity* at the wire boundary: an out-of-range term admits no conservative in-range reading.
     *
     * **Not a shrug.** Two facts make "the node is merely isolated" wrong:
     *
     * 1. The overflow #1833 is about is **still reachable through here**. A one-voter cluster — what
     *    an appoint-the-host bootstrap starts as, before it admits anyone — restores `Long.MAX_VALUE`,
     *    wins its own election, and `startRealElection`'s `currentTerm + 1` wraps to `Long.MIN_VALUE`,
     *    which [persistTermAndVote] then writes to disk. The engine drives its own durable term
     *    *backwards*, against [RaftStorage.term]'s "never safe to decrease it" contract, and a node whose
     *    term went backwards has forgotten every vote it cast.
     * 2. It is **not confined to a migration**. kuilt's own durable adapter is `DurableStoreRaftStorage`;
     *    any *other* persistent [RaftStorage] is consumer code, and the storage TCK constrains `term()`
     *    to nothing but "starts at 0" and "round-trips". An out-of-range term is an ordinary
     *    third-party storage bug (a truncated column, a sign-extended `Int`, a torn read), reachable
     *    with no pre-fix binary and no attacker — and shipping an adapter does not narrow that, because
     *    `DurableStoreRaftStorage` deliberately validates no ranges either. It round-trips faithfully
     *    and leaves the refusal here, which is the division of labour this check exists to hold.
     *
     * ### Why throwing here is not the #1818 failure mode
     *
     * The standing rule is that malformed input must be *dropped*, never thrown on, because the actor
     * loop's `try`/`finally` has no `catch` and a `require` would convert one hostile frame into permanent
     * node death. That rule is about *remote* input on the message path. This input is not a frame: it is
     * the consumer's own storage, read once at start-up before [startActor] has run, with no sender.
     *
     * That is a statement about the *shape* of the input, **not** a claim that no remote party can reach
     * this line — one can, a restart later. Measured on this branch *before* #1889: a single
     * [RaftMessage.TimeoutNow] carrying `term == MAX_PLAUSIBLE_TERM` from *any* peer was admitted by
     * [onMessage]'s inclusive ceiling; [onTimeoutNow]'s leader check was scoped to
     * `m.term == state.currentTerm`, so a strictly-higher term bypassed it; the receiver stepped down to
     * `2^60`, and the transfer-driven `startRealElection` it then ran persisted `currentTerm + 1` =
     * `2^60 + 1`, above the ceiling. Its next restart arrived here.
     *
     * The refusal is still the right disposition at *this* site — before it, that same node came back up
     * permanently and *silently* isolated, strictly worse than a loud failure that names the state. What
     * needs fixing is the remote *cause*, and it is not here. #1889 has since closed the TimeoutNow route
     * specifically: a TimeoutNow whose sender is not a voter, or whose term is strictly ahead of ours, is
     * now dropped without adopting its term. The general shape survives it — a node can still come to hold
     * a term whose `+ 1` this engine refuses to perform ([termPinnedAtCeiling]) — so this guard stays the
     * backstop, not the fix.
     *
     * ### Why this bound stays inclusive, and why it no longer agrees with [onMessage] by definition
     *
     * #1886 was expected to make this bound exclusive in lockstep with [onMessage]'s. It does not:
     * measurement showed an exclusive ceiling only relocates the boundary by one (see
     * [termPinnedAtCeiling]), so neither bound moved. The containment went in at the *increment* instead.
     *
     * The two bounds used to stay consistent for the simplest possible reason — they were the same
     * constant. **#1897 ended that.** [onMessage] now bounds the JUMP (`term - currentTerm > maxTermJump`)
     * rather than the value, so it can admit a term this site would refuse: a node at exactly `2^60`
     * adopts `2^60 + 1` off the wire, persists it, and its own next boot lands here. The asymmetry is
     * real and deliberate — it costs an *unreachable* case (reaching `2^60` at all now takes ~10^14
     * accepted frames rather than one) to remove a cliff that was reachable in a single frame, and this
     * site's job is unchanged: an out-of-range durable term surfaces here, loudly, whatever produced it.
     *
     * No argument about where a durable term came from is needed, and none would hold: `storage.term()`
     * is third-party input, which is the entire premise above. A durable term **above** the ceiling
     * therefore remains reachable, by at least three routes this engine cannot police — the #1897
     * asymmetry just described, a **pre-#1886 binary** that persisted `2^60 + 1` through
     * the escalation described above and then upgrades onto this refusal (snapshots publish on every push
     * to `main`), and a storage adapter that simply returns a corrupt value. All three land here, loudly,
     * which is the design: this guard is where an out-of-range durable term is *supposed* to surface.
     *
     * That escalation is now closed **twice over, at different layers**, and the division of labour is worth
     * being precise about because only one half generalises:
     *
     * - **#1889 closes the frame.** A higher-term `TimeoutNow` is dropped before it can step the victim down
     *   at all, so that specific remote route no longer reaches the ceiling term in the first place.
     * - **#1886 closes the increment.** Even when a node *does* hold a ceiling term, `startRealElection`
     *   will not persist above it. This is the half that still holds when the ceiling term arrives by any
     *   other means — a restored durable term (which no frame gate can see), or any future term-adopting
     *   path #1889's TimeoutNow-specific check does not cover.
     *
     * So a node restored at exactly `2^60` still starts, as it must, and then reports
     * [RaftMetric.ElectionSuppressedTermCeiling] on its first election attempt instead of silently failing
     * to elect.
     *
     * Dropping is also not available at this site: the value is not a message to discard but the node's own
     * identity, and continuing without it means either inventing a term (the clamp) or running on a
     * poisoned one (the shrug). The throw surfaces through the caller's scope, which is the documented
     * contract of `CoroutineScope.raftNode` — "any exception in the node propagates to the scope's
     * supervisor" — putting the persisted value in front of the operator, who can then tell a storage-
     * adapter bug from the remote escalation above by whether it is `2^60 + 1`.
     *
     * ### Scope boundary
     *
     * This bounds the restored **term** only. The rest of what the restore reads from the same storage —
     * `SnapshotMeta.lastIncludedTerm`/`lastIncludedIndex` and the terms/indices of restored [LogEntry]s —
     * is bounded by its siblings [checkedRestoredSnapshotMeta] and [checkedRestoredEntries] (#1887), which
     * close the §5.4.1 domination this bound cannot see: a `RequestVote` carries the candidate's *term*,
     * never its `lastLogTerm`, so a node with a perfectly plausible term and a poisoned entry term passes
     * every check on this line. All three refuse rather than repair, for the reason argued above.
     */
    private fun checkedRestoredTerm(restored: Long): Long {
        if (restored < 0L || restored > MAX_PLAUSIBLE_TERM) {
            throw CorruptDurableStateException(
                "RaftStorage returned an implausible persisted term ($restored): a term must be in " +
                    "0..$MAX_PLAUSIBLE_TERM. Refusing to start ${transport.selfId.value} — adopting it " +
                    "would isolate this node silently, and clamping it would let it vote twice in a term " +
                    "it had forgotten (Raft §5.2). Inspect the storage adapter's persisted term, then " +
                    "repair it or re-provision this node from empty state.",
            )
        }
        return restored
    }

    /**
     * True iff [config] names **no voters on a currently-active side** — the one shape of
     * [ConfigPayload] that no honest producer in this engine can emit, and the one that disarms
     * [onMessage]'s §5.2 leader-authority gate when adopted (#2676).
     *
     * **Why an empty `new` is the dangerous one.** The gate is conditioned on
     * `membershipState.voters.isNotEmpty()` — a deliberate carve-out for the pre-bootstrap learner
     * seed, which must accept a leader's frames to catch up at all. That carve-out was reasoned about
     * in the *arming* direction only; a config that un-seats every voter puts an **established** node
     * back into the unarmed state, for every subsequent sender. What follows is not term inflation: the
     * log path does no `from` validation, so any non-voter's `AppendEntries` then truncates the
     * victim's committed log and installs itself as `_leader`.
     *
     * **Why an empty `old` is bounded too, though it fails differently.** [MembershipState.Joint]'s
     * `voters` is the *union*, so an empty `old` leaves §5.2 armed. It takes out quorum instead —
     * [MembershipState.voterQuorumReached] and [MembershipState.committedIndex] take **independent**
     * majorities of each side, and a majority of the empty set is unreachable. Either side alone is
     * sufficient damage, so both are checked.
     *
     * **No honest producer emits one.** [onChangeMembership] refuses an empty target voter set, so
     * every in-tree [ConfigPayload] is built from a non-empty one, and `old` is a settled `Simple`
     * config held by a *leader* — which a node with no voters can never become
     * ([MembershipState.electionTargets] is empty and it cannot self-credit). The learner seed is a
     * `bootstrapConfig`, never a payload, which is why this predicate is not a `require` on
     * [ClusterConfig]: one there would make the seed unconstructible.
     *
     * Reads only the payload and never local state, so it is the *well-formedness* half #1880
     * identified as locally checkable, not the *content* check that issue weighed and rejected
     * ("is this config reachable from what I last committed" cannot work — a long-absent node must be
     * catchable-up to an arbitrarily distant config). #1898's staleness relaxation is untouched: a node
     * holding `{A,B,X}` still adopts `{X,C,D}`. Authorization remains open under #1907.
     *
     * **The one definition, for the wire and for the restore (#2840).** [configPayloadRefusal] drops a
     * wire config through this function, and [checkedRestoredEntries] and [checkedRestoredSnapshotMeta]
     * judge a stored one through it too. Keep it that way. What the wire gate admits reaches storage,
     * and since #2838 a learner seed whose restored snapshot config fails this check refuses to start.
     * So a wire gate narrower than this predicate would let a seed install a snapshot its own build
     * accepted and then fail to boot on it. `NoActiveVotersAgreementTest` runs one table of configs
     * through both wire lanes and both restore lanes and reds if they disagree.
     */
    private fun namesNoActiveVoters(config: ConfigPayload): Boolean =
        config.new.voters.isEmpty() || (config.old != null && config.old.voters.isEmpty())

    /**
     * Returns [meta] if a real node could have stored it; otherwise refuses to start (#1887).
     *
     * The sibling of [checkedRestoredTerm] for the snapshot baseline. #1855 bounded the restored term and
     * left everything else the init-restore reads adopted verbatim, which leaves the **whole** §5.4.1
     * lever reachable through storage: [RaftState.lastLogPosition] falls back to
     * `(snapshotTerm, snapshotIndex)` when the log is empty, and §5.4.1 orders positions by
     * `(term, index)` **lexicographically**, so a node restored with a huge `lastIncludedTerm` is
     * unbeatable in every election — `isLogUpToDate` tells every honest peer *its own* log is less
     * current, so all of them grant the vote. It then becomes leader carrying a log it cannot justify and
     * overwrites the cluster's. This is exactly #1832 (AppendEntries) and #1868 (InstallSnapshot), reached
     * from storage instead of the wire, and [checkedRestoredTerm] cannot see it: a `RequestVote` carries
     * the candidate's `term`, never its `lastLogTerm`.
     *
     * **Both halves are bounded, for the reason in [MAX_PLAUSIBLE_INDEX]'s KDoc** — tying on term and
     * winning on index dominates just as surely as a huge term does, so bounding only the term half leaves
     * the violation reachable. `lastIncludedIndex` additionally seeds the compaction floor, `commitIndex`,
     * and the `entries(snapshotIndex + 1)` filter, and `Long.MAX_VALUE` there would overflow that `+ 1`
     * to `Long.MIN_VALUE` and load the compacted prefix straight back into the positional log.
     *
     * The ceilings are the same constants the [RaftMessage.InstallSnapshot] lane uses in
     * [snapshotChunkRefusal], and inclusive for the same reason: a pure plausibility filter with no
     * progress obligation creates no fixed point at the boundary.
     *
     * **`config` IS bounded here, and by a different disposition from the two numeric halves — see
     * the section below.** The wire routes by which a peer could plant a degenerate one are closed
     * ([configPayloadRefusal], #2663); a snapshot written before that landed, by an older peer, or by a
     * torn store would otherwise still restore its `config` verbatim into [RaftState.snapshotConfig],
     * and an empty voter set there un-arms [onMessage]'s §5.2 gate for the whole life of the process.
     * That half was split out of the wire fix rather than landed with it, because its *disposition* is a
     * different decision: a config has a third option the two bounds below do not (fall back to
     * `bootstrapConfig`, which [recomputeMembership] already does for a null config), and refusing to
     * start would strand a node whose snapshot predates the wire fix. It refuses anyway on the one
     * bootstrap that fallback cannot arm, the learner seed; see the last section of this KDoc.
     *
     * **Refuse, don't repair** — the disposition [checkedRestoredTerm] argues for, and the reason it also
     * applies to the alternative available *here* but not there. A trailing corrupt suffix could in
     * principle be truncated back to the snapshot baseline and re-replicated, which is safe iff the
     * truncation point is at or below `commitIndex`. But `commitIndex` is itself seeded from this very
     * `loadSnapshot()`, so that safety predicate is computed from the corrupt input it is meant to police.
     * A node that refuses to start on a poisoned durable *term* and silently repairs a poisoned *entry
     * term* would be incoherent besides.
     *
     * ### `config` is the one field this *does* repair (#2676)
     *
     * A [SnapshotMeta.config] that [namesNoActiveVoters] is **dropped**, not refused — the only
     * departure from the paragraph above, and it turns on the one thing that makes `config` unlike the
     * two numeric halves: **it has a fallback they do not**. `recomputeMembership` already resolves a
     * snapshot carrying no config to `Simple(bootstrapConfig)`, which is the documented meaning of
     * `SnapshotMeta.config == null` — "the covered prefix carried no config change". So nulling one
     * lands the node in a state the engine reaches routinely on every cluster that never changed
     * membership, rather than one invented for the occasion; the two are measurably identical, which
     * `RestoredConfigValidationTest.snapshotWithNoConfig_alreadyFallsBackToBootstrapWithTheGateArmed`
     * pins beside the repaired arm. Nothing real is lost, because [namesNoActiveVoters] is exactly the
     * shape no honest producer can emit — this is not the "silently losing every committed membership
     * change" that `MembershipTest.installSnapshot_adoptsConfigCompactedAwayFromTheLog` guards, since
     * the discarded value never encoded a committed membership.
     *
     * Refusing to start instead would **strand any node whose snapshot predates the wire fix**: the
     * `InstallSnapshot` route wrote such payloads to disk before #2663 closed it, so a node would stop
     * booting on data that was legitimate when written, with no in-place remedy but re-provisioning.
     * That is a worse trade than a fallback into an already-reachable state, and it is why this half was
     * split out of #2663 rather than landed with it.
     *
     * ### …except on the learner seed, where it refuses (#2676)
     *
     * The fallback is only a repair while the config it falls back *to* seats voters, because that is
     * what arms the gate. `raftNode` admits one shape of bootstrap that does not: a learner seed,
     * `voters = ∅` with this node among the `learners`. Dropping a poisoned config there puts the node
     * back on the unarmed seed, the same result as adopting it. So when `bootstrapConfig` has no voters this
     * **refuses to start**, with the disposition and exception [checkedRestoredEntries] gives a poisoned
     * restored entry. A snapshot whose `config` is `null` is untouched: that is the legitimate "no
     * config change in the covered prefix", and the node boots as the seed, the accepted exposure the
     * §5.2 carve-out in [onMessage] documents.
     *
     * The refusal keys on the bootstrap, not on what [recomputeMembership] will resolve. A config entry
     * in the restored log above the snapshot would arm the gate for now, but nothing restored says it is
     * committed, so a leader's truncation can remove it and leave the node on the seed.
     *
     * The stranding cost argued above applies here too: a seed whose pre-fix snapshot carries a config
     * naming no voters stops booting and must be re-provisioned. The alternative is a node any stranger
     * can take over with one frame, so the cost is accepted.
     */
    private fun checkedRestoredSnapshotMeta(meta: SnapshotMeta): SnapshotMeta {
        if (meta.lastIncludedTerm < 0L || meta.lastIncludedTerm > MAX_PLAUSIBLE_TERM) {
            throw CorruptDurableStateException(
                "RaftStorage returned a snapshot with an implausible lastIncludedTerm " +
                    "(${meta.lastIncludedTerm}): it must be in 0..$MAX_PLAUSIBLE_TERM. Refusing to start " +
                    "${transport.selfId.value} — §5.4.1 orders log positions by (term, index) " +
                    "lexicographically, so adopting it would make this node unbeatable in every election " +
                    "while carrying a log it cannot justify. Inspect the storage adapter's persisted " +
                    "snapshot metadata, then repair it or re-provision this node from empty state.",
            )
        }
        if (meta.lastIncludedIndex < 0L || meta.lastIncludedIndex > MAX_PLAUSIBLE_INDEX) {
            throw CorruptDurableStateException(
                "RaftStorage returned a snapshot with an implausible lastIncludedIndex " +
                    "(${meta.lastIncludedIndex}): it must be in 0..$MAX_PLAUSIBLE_INDEX. Refusing to start " +
                    "${transport.selfId.value} — it seeds the positional log math, the compaction floor, " +
                    "and commitIndex, so adopting it would corrupt all three at once. Inspect the storage " +
                    "adapter's persisted snapshot metadata, then repair it or re-provision this node from " +
                    "empty state.",
            )
        }
        val config = meta.config
        if (config != null && namesNoActiveVoters(config)) {
            // A voterless bootstrap is a learner seed, voters = ∅ with this node among the learners
            // (`raftNode` admits no other voterless shape), and falling back to it would not arm the gate —
            // so refused rather than dropped. See the learner-seed section of this function's KDoc.
            if (bootstrapConfig.voters.isEmpty()) {
                throw CorruptDurableStateException(
                    "RaftStorage returned a snapshot (lastIncludedIndex=${meta.lastIncludedIndex}, " +
                        "lastIncludedTerm=${meta.lastIncludedTerm}) whose config names no voters on a " +
                        "currently-active side (config=$config), and this node's bootstrapConfig " +
                        "($bootstrapConfig) has no voters to fall back to. Refusing to start " +
                        "${transport.selfId.value} — dropping the config would leave this node on the learner " +
                        "seed with the §5.2 leader-authority gate unarmed, so any peer's AppendEntries could " +
                        "truncate this log and replace it. No honest leader emits such a config. Inspect the " +
                        "storage adapter's persisted snapshot metadata, then repair it or re-provision this " +
                        "node from empty state.",
                )
            }
            // Dropped rather than refused — see the `config` section of this function's KDoc. Logged at
            // debug rather than traced for the reason [checkedRestoredTerm]'s restore gives: neither the
            // actor nor its `trace` flow exists yet at this point in `init`.
            debug {
                "init-restore: DISCARD snapshot config $config — it names no voters on a " +
                    "currently-active side, which no honest producer emits and which would un-arm the " +
                    "§5.2 leader-authority gate for the life of this process. Falling back to " +
                    "bootstrapConfig ($bootstrapConfig), the same resolution a snapshot carrying no " +
                    "config takes."
            }
            return meta.copy(config = null)
        }
        return meta
    }

    /**
     * Returns [entries] if they are a log a real node could have persisted; otherwise refuses to start
     * (#1887). Runs after [checkedRestoredTerm] and [checkedRestoredSnapshotMeta], whose results it uses.
     *
     * Four properties, each of which the engine's own append paths hold by construction and any
     * [RaftStorage] can break — `RaftStorageConformanceSuite` constrains none of these fields, so an
     * adapter can pass the whole TCK and still hand back garbage. That is true of kuilt's own
     * `DurableStoreRaftStorage` as much as of a consumer's: it faithfully returns whatever is on the
     * medium, so a damaged file reaches this check rather than being repaired behind it.
     *
     * - **Term in `0..state.currentTerm`.** The wire analogue is [batchRefusal]'s
     *   `entry.term > m.term` — "no entry may carry a term above the leader's"; here the ceiling is the
     *   node's *own* persisted term. `storage.term() >= max(log entry terms)` is an invariant of every
     *   append path, because [persistTermAndVote] is storage-first and runs before `storage.appendEntries`.
     *   This subsumes a separate [MAX_PLAUSIBLE_TERM] range check: `state.currentTerm` was already bounded
     *   by [checkedRestoredTerm], so anything above the ceiling is above `currentTerm` too. It is also the
     *   §5.4.1 lever [checkedRestoredSnapshotMeta] closes on the snapshot half —
     *   [RaftState.lastLogPosition] reads the *last entry* when the log is non-empty.
     * - **Index in `0..`[MAX_PLAUSIBLE_INDEX].** Bounded independently of contiguity: with a snapshot at
     *   the ceiling, `snapshotIndex + 1` is a *contiguous* position that is nonetheless out of range.
     * - **Contiguity.** [RaftLogMath] reads positionally (`log[index - snapshotIndex - 1]`, which assumes
     *   the list begins at `snapshotIndex + 1`), so a gap silently returns the wrong entry for **every**
     *   lookup above it — wrong `prevTerm`, wrong conflict checks, wrong applies, with no error anywhere.
     *   Distinct from the compacted-*prefix* case (#1221) that the `entries(snapshotIndex + 1)` filter
     *   handles and `nodeRestart_filtersCompactedPrefix_whenLogDiscardCrashedMidWay` pins: that shape has
     *   entries *below* the baseline, which the filter removes; this one has a gap the filter cannot see.
     * - **Non-decreasing terms (§5.3).** A leader only ever appends at its own `currentTerm`, which never
     *   decreases, and conflict resolution truncates a suffix rather than rewriting the middle — so terms
     *   run non-decreasing along any real log. §5.3's fast-backup search and the Log Matching argument
     *   both assume it.
     * - **A `config` that seats voters on every active side** (#2676). `recomputeMembership` resolves the
     *   *highest-index config entry in the live log* ahead of the snapshot's, so this is the **dominant**
     *   of the two durable routes by which a degenerate [ConfigPayload] reaches [membershipState] — a
     *   bound on the snapshot half alone would be guarding the losing branch. See [namesNoActiveVoters]
     *   for what the shape costs and why no honest producer emits it.
     *
     * Disposition and its rejected alternative: see [checkedRestoredSnapshotMeta] — including why the
     * `config` arm here **refuses** while that function's `config` arm drops (except on the learner
     * seed, where it has nothing to fall back to and refuses too). The asymmetry is not an
     * oversight: a snapshot's config is local metadata this engine alone owns, so nulling it reproduces a
     * state the engine already reaches whenever a snapshot carries none. A log entry is **replicated
     * content**. This node can become leader and serve that entry onward, so repairing the field in
     * memory would have it publish a different config at a committed `(index, term)` than the rest of the
     * cluster holds — a divergence Log Matching is keyed on `(index, term)` and would not notice. The
     * stranding cost that argues *against* refusing on the snapshot half is also much smaller here: the
     * `AppendEntries` lane is self-healing (the attacker's own truncation removes the poisoned entry, as
     * #2663 measured), so the window in which one survives to disk is narrow, where a poisoned snapshot
     * has no fallback and is permanent.
     */
    private fun checkedRestoredEntries(entries: List<LogEntry>): List<LogEntry> {
        var previousTerm = state.snapshotTerm
        entries.forEachIndexed { i, entry ->
            if (entry.index < 0L || entry.index > MAX_PLAUSIBLE_INDEX) {
                throw CorruptDurableStateException(
                    "RaftStorage returned a restored log entry with an implausible index " +
                        "(index=${entry.index}, term=${entry.term}): it must be in 0..$MAX_PLAUSIBLE_INDEX. " +
                        "Refusing to start ${transport.selfId.value} — §5.4.1 orders log positions by " +
                        "(term, index) lexicographically, so a log position past any honest one dominates " +
                        "every election. Inspect the storage adapter's persisted log, then repair it or " +
                        "re-provision this node from empty state.",
                )
            }
            if (entry.term < 0L || entry.term > state.currentTerm) {
                throw CorruptDurableStateException(
                    "RaftStorage returned a restored log entry outside 0..${state.currentTerm} " +
                        "(index=${entry.index}, term=${entry.term}): no entry may carry a term above this " +
                        "node's own persisted term, which every append path guarantees by persisting the " +
                        "term before the entry. Refusing to start ${transport.selfId.value} — under §5.4.1 " +
                        "a restored entry term above every honest peer's makes this node unbeatable in " +
                        "every election while carrying a log it cannot justify. Inspect the storage " +
                        "adapter's persisted log, then repair it or re-provision this node from empty state.",
                )
            }
            val expected = state.snapshotIndex + 1L + i
            if (entry.index != expected) {
                throw CorruptDurableStateException(
                    "RaftStorage returned a log that is not contiguous from the snapshot baseline: " +
                        "entry $i has index=${entry.index}, expected $expected (snapshotIndex=" +
                        "${state.snapshotIndex}, entries=${entries.size}). Refusing to start " +
                        "${transport.selfId.value} — the log math reads positionally " +
                        "(log[index - snapshotIndex - 1]), so a gap silently resolves the wrong entry for " +
                        "every lookup above it. Inspect the storage adapter's persisted log, then repair " +
                        "it or re-provision this node from empty state.",
                )
            }
            if (entry.term < previousTerm) {
                throw CorruptDurableStateException(
                    "RaftStorage returned a log whose terms decrease: entry $i (index=${entry.index}, " +
                        "term=${entry.term}) is below the preceding term $previousTerm. Refusing to start " +
                        "${transport.selfId.value} — Raft §5.3 requires log terms to be non-decreasing, " +
                        "and both the fast-backup search and the Log Matching argument assume it. Inspect " +
                        "the storage adapter's persisted log, then repair it or re-provision this node " +
                        "from empty state.",
                )
            }
            val config = entry.config
            if (config != null && namesNoActiveVoters(config)) {
                throw CorruptDurableStateException(
                    "RaftStorage returned a restored log entry whose config names no voters on a " +
                        "currently-active side (index=${entry.index}, term=${entry.term}, config=$config). " +
                        "Refusing to start ${transport.selfId.value} — adopting it would leave this node " +
                        "with an empty voter set, which un-arms the §5.2 leader-authority gate for the " +
                        "life of the process and lets any peer's AppendEntries truncate this log and " +
                        "replace it. No honest leader emits such a config. Inspect the storage adapter's " +
                        "persisted log, then repair it or re-provision this node from empty state.",
                )
            }
            previousTerm = entry.term
        }
        return entries
    }

    /**
     * Persist term+vote durably, THEN update in-memory — uniform crash-consistent ordering.
     *
     * Every new term comes through here, so here ends what the leader of the old one began to send: another leader can have
     * other bytes for the same snapshot, and nothing in a chunk says so (#4893).
     */
    private suspend fun persistTermAndVote(term: Long, vote: NodeId?) {
        if (term != state.currentTerm) snapshotReceiver.reset()
        storage.saveTermAndVotedFor(term, vote)
        state.currentTerm = term
        state.votedFor = vote
    }

    /** Persist a vote grant durably, then in-memory (term unchanged). */
    private suspend fun persistVote(vote: NodeId?) {
        storage.saveVotedFor(vote)
        state.votedFor = vote
    }

    // ── Pending-failure helper ────────────────────────────────────────────────

    /** Complete every in-flight propose() deferred exceptionally and clear the queue. */
    private fun failPending(cause: Throwable) {
        pending.forEach { (_, deferred) -> deferred.completeExceptionally(cause) }
        pending.clear()
    }

    /** Fail the in-flight changeMembership deferred (if any) and clear the change fields. */
    private fun failPendingConfigChange(cause: Throwable) {
        pendingConfigChange?.completeExceptionally(cause)
        pendingConfigChange = null
    }

    // ── Role helper ───────────────────────────────────────────────────────────

    /**
     * The office of this node while it does not lead, following [leader]: [Office.Learner] if its configuration makes it a learner
     * and it may not stand for election, [Office.Follower] otherwise. A learner has no election timer.
     *
     * A voter that is made a learner stays a follower until it knows that to be committed (#3405), as a voter that is removed
     * does: the group may need it to finish the change. See [promotable].
     */
    private fun restingOffice(leader: NodeId? = office.leader): Office =
        if (state.membershipState.isLearner(transport.selfId) && !promotable) Office.Learner(leader) else Office.Follower(leader)

    /**
     * Whether this node may start an election or keep leading (#3123): false exactly when a configuration
     * that excludes it as a voter is committed and no configuration after it names it one.
     *
     * Read from live state at each decision rather than kept as a flag, because it depends on the log
     * (append, truncate, snapshot install) **and** on the commit index (`leaderCommit`, InstallSnapshot), and
     * an edge-triggered disarm would need a hook on every one of those writes, with a missed edge a silent
     * permanent wedge.
     *
     * **Why commit and not append.** Dissertation §4.2.2, last paragraph: "a server that is not part of its
     * own latest configuration should still start new elections, as it might still be needed until the Cnew
     * entry is committed (as in Figure 4.6)". Figure 4.6 is removing leader S1 from {S1, S2}: S2 still needs
     * S1's vote for a majority of C_old, and S1 denies it because S2's log is behind, so S1 alone can make
     * progress. Here that is a removed leader that crashed after appending `Simple(C_new)`, before its peer
     * received it; gating on the latest configuration alone would leave that cluster with no candidate.
     * §4.2.2 also says when the gate may close: the commit of C_new is "the first point when the new
     * configuration can definitely operate without participation from the removed leader".
     *
     * **Why the uncommitted suffix, and not only the latest entry.** The commit index is volatile, so after a
     * restart it falls back to the snapshot (or 0) and the latest committed configuration may predate this
     * node's admission: a learner seed's bootstrap names no voters. Any configuration above the commit index
     * that names this node is a change involving it that may still need it, so it stays promotable until the
     * node learns that suffix is committed. A win in that window commits the suffix on its own term, and the
     * leader-side check in [advanceCommit] then steps it down.
     *
     * **A voter that is made a learner** is in the same place as one that is removed (#3405), and [restingOffice] reads this too.
     *
     * A joint configuration counts both sides (§4.3). Votes and appends are answered whatever this says (§4.1).
     */
    private val promotable: Boolean
        get() {
            val self = transport.selfId
            // The latest configuration is either in the uncommitted suffix or is the latest committed one, so
            // naming self there settles it. This is the steady state, and it keeps the leader-side check in
            // [advanceCommit] O(1) per commit.
            if (state.membershipState.isVoter(self)) return true
            // Walk the configuration entries newest first: one naming self wins; the first committed one that
            // does not is the latest committed configuration, and nothing after it named self.
            for (i in state.log.indices.reversed()) {
                val entry = state.log[i]
                val config = entry.config ?: continue
                if (config.namesVoter(self)) return true
                if (entry.index <= state.currentCommitIndex) return false
            }
            // No committed configuration in the log: the snapshot's is committed by construction; failing
            // that, the bootstrap. A bootstrap that seats voters but not this node therefore never
            // campaigns; whether `raftNode` should refuse that shape is tracked by #3406.
            return state.snapshotConfig?.namesVoter(self) ?: (self in bootstrapConfig.voters)
        }

    /** True iff [id] is a voter on either side of this configuration. */
    private fun ConfigPayload.namesVoter(id: NodeId): Boolean = id in new.voters || old?.voters?.contains(id) == true

    // ── Trace helper ──────────────────────────────────────────────────────────

    private suspend fun emitTrace(event: RaftTraceEvent) = _trace.emit(event)

    private fun nextClock() = ++traceClock

    /**
     * The single site at which a guard refuses an inbound frame (#1989, widened past the dispatch
     * boundary in #2033).
     *
     * Each guard still `return`s on its own line — this only adds the attribution. Before it, a
     * refusal's only observable was the absence of a state change, which several guards produce
     * identically, so an upstream guard's coverage silently went to zero as soon as a downstream one
     * refused the same frames (#1980).
     *
     * Called from two shapes of site. The dispatch-boundary gates and [onTimeoutNow]'s five guards
     * refuse inline and call this directly. The handler-lane validators — [batchRefusal],
     * [snapshotChunkRefusal], [committedTermFloorRefusal], [adoptLeaderForTerm] — instead *return* a
     * [RefusalGate] and let their caller do this, which is what keeps the non-suspend ones non-suspend
     * and, more usefully, makes a new refusing clause in any of them uncompilable without naming a
     * gate. See [RefusalGate]'s KDoc for what that does and does not enforce.
     *
     * **Which of the two observables fires is [RefusalGate.wedgeGate]'s exhaustive `when`, not this
     * function's.** The trace event is emitted for every gate; [noteRefusedLeaderFrame] is called for
     * the gates that map to a [RaftMetric.WedgeSuspected.Gate], which is the two at
     * `RaftEngine.onMessage`'s dispatch boundary and none of the gates past it. Routing both through
     * one place is what keeps the metric and the trace from ever naming different gates for the same
     * frame; the mapping being a closed `when` is what stops a new guard being wired to one and not
     * the other.
     *
     * `m.wireTerm` is recomputed rather than passed in — it is a pure `when` over the frame, so it is
     * the same value both `onMessage` call sites already hold in a local.
     *
     * `suspend` because [emitTrace] is. That never blocks the actor loop: `_trace` is a
     * `MutableSharedFlow` with `DROP_OLDEST`, on which `emit` is documented never to suspend, which is
     * precisely why it is safe here — every caller is on a path a *remote frame* controls. For the
     * same reason nothing here throws (#1818): a `require` on this path would convert one hostile
     * frame into permanent node death.
     */
    private suspend fun refuseFrame(from: NodeId, m: RaftMessage, gate: RefusalGate) {
        emitTrace(RaftTraceEvent.FrameRefused(nextClock(), transport.selfId, from, m.messageType, gate))
        val wedge = gate.wedgeGate
        if (wedge != null) noteRefusedLeaderFrame(from, m, m.wireTerm, wedge)
    }

    // ── Metric helper ─────────────────────────────────────────────────────────

    /** Emit [metric] to the [onMetric] hook (no-op when null). */
    private fun emitMetric(metric: RaftMetric) = onMetric?.invoke(metric)

    /**
     * Real-sink replication trace at `debug` level via kotlin-logging. Lazy — the message lambda is
     * only built when debug logging is enabled. Unlike [emitTrace] (the [trace] flow), it does not
     * route through a flow, so it stays visible even when a test's virtual clock stalls — the
     * failure mode that hid the post-install AppendEntries reject loop.
     */
    private inline fun debug(crossinline msg: () -> String) {
        logger.debug { "[raft:${transport.selfId}] ${msg()}" }
    }

    // ── Timers ────────────────────────────────────────────────────────────────

    private fun randomElectionTimeoutMillis(): Long = raftConfig.random.nextLong(
        raftConfig.electionTimeoutMin.inWholeMilliseconds,
        raftConfig.electionTimeoutMax.inWholeMilliseconds,
    )

    private fun resetElectionTimeout() {
        electionJob?.cancel()
        if (office is Office.Learner) return
        armElectionTimer(randomElectionTimeoutMillis())
    }

    private fun armElectionTimer(millis: Long) {
        electionJob?.cancel()
        electionJob = scope.launch {
            delay(millis)
            cmd.trySend(EngineCommand.ElectionTimeout)
        }
    }

    /**
     * Mark the leader as alive and start a lease timer. When the timer fires the lease expires and
     * [leaderAlive] is cleared, allowing pre-votes to be granted again.
     */
    private fun armLeaderLease() {
        leaderAlive = true
        letOthersStandFirst = false
        leaderLeaseJob?.cancel()
        leaderLeaseJob = scope.launch {
            delay(raftConfig.electionTimeoutMin.inWholeMilliseconds)
            cmd.trySend(EngineCommand.LeaseExpired)
        }
    }

    /** No leader has spoken for an election timeout. So nobody says any more whether the group waits for an update, or has lost its leader. */
    private fun onLeaseExpired() {
        leaderAlive = false
        _groupWaitsForUpdate.value = false
    }

    // ── Election ──────────────────────────────────────────────────────────────

    /**
     * `true` when [state]`.currentTerm` has reached [MAX_PLAUSIBLE_TERM], so an election's
     * `currentTerm + 1` is refused rather than performed.
     *
     * Written as `>=` against the ceiling rather than `currentTerm + 1 > MAX_PLAUSIBLE_TERM` so the
     * guard against an overflowing increment does not itself compute one.
     *
     * ### What it is for, after #1897
     *
     * This predicate was introduced under #1886 with a second justification that **#1897 retired**: that
     * the proposed `currentTerm + 1` *"would be dropped as implausible by every peer including this
     * node"*. [onMessage] no longer bounds a term's value against this constant — it bounds the JUMP —
     * so a step of one is admissible at every term, `2^60 + 1` included. That half of the argument is
     * gone, and with it the boundary the #1886 analysis below was written about.
     *
     * Two reasons survive, and they are now the whole justification:
     *
     * 1. **Overflow headroom.** `currentTerm + 1` on a `Long` wraps near [Long.MAX_VALUE]. Since #1897
     *    made adoption relative, nothing else bounds `currentTerm` above, so this predicate is the
     *    *sole* reason the two increment sites cannot wrap. That is a stronger role than it had.
     * 2. **Never persist a term this node cannot restore.** [checkedRestoredTerm] still refuses a
     *    durable term above [MAX_PLAUSIBLE_TERM], so incrementing past it would brick the next boot.
     *
     * ### The liveness cost, which #1897 changed the shape of
     *
     * It remains **containment, not a fix**, and the containment is now stricter than the surrounding
     * mechanism requires: a node pinned here still cannot become leader, but its peers would no longer
     * refuse the term it wanted to propose. So this suppresses an election that could otherwise have
     * succeeded, in exchange for reasons (1) and (2) above. Reaching the state at all now costs ~10^14
     * accepted frames rather than one, which is why it is contained rather than redesigned; whether the
     * trade is still the right one is open, and deliberately not decided here.
     *
     * What it does buy is the removal of #1833's headline complaint — *"no exception, no log line, every
     * node reports itself healthy"*: the node emits [RaftMetric.ElectionSuppressedTermCeiling] on every
     * attempt and warn-logs once.
     *
     * ### The state this does not warn about: a healthy leader sitting *on* the ceiling
     *
     * A cluster can legitimately be serving with a leader whose term is exactly the ceiling — an election
     * from `2^60 - 1` persists `2^60` and wins. Nothing is suppressed there and nothing should be: a
     * leader never increments its own term, so it replicates normally. But that cluster is **one
     * leader-lifetime from being unable to elect**: the moment that leader dies, is partitioned, or is
     * stepped down by `CheckQuorum`, every voter is pinned and no election can succeed. The guard fires
     * only at that transition — the earliest point at which anything is actually wrong — so a green
     * cluster can already be one failure away with no metric saying so.
     *
     * ### Placement
     *
     * One predicate, two emission sites — [onElectionTimeout] (the `PreVote` at `currentTerm + 1`) and
     * [startRealElection] (the `RequestVote`, and the `persistTermAndVote` that makes it durable).
     * Both are needed: `startRealElection` is entered directly from [onTimeoutNow] without passing
     * through [onElectionTimeout], and [onElectionTimeout] emits a frame before `startRealElection` is
     * ever reached. Guarding here rather than at the three `currentTerm` writers is deliberate — the
     * writers are already bounded (#1833/#1855); it is the *increment off* a bounded value that
     * escapes, and both increments live in these two functions.
     */
    private fun termPinnedAtCeiling(): Boolean = state.currentTerm >= MAX_PLAUSIBLE_TERM

    /**
     * The operator-facing diagnostic for [termPinnedAtCeiling], naming the election [attempt] suppressed.
     *
     * Built by a function rather than inlined so the `warn` and `debug` call sites share one text while
     * both stay lazy — neither builds the string unless its level is enabled.
     *
     * **Names both provenances, and orders the remediation accordingly.** A term at the ceiling is *not*
     * only reachable from a hostile frame: `storage.term()` is whatever the medium held, so an adapter
     * that returns a corrupt term — a truncated column, a sign-extended `Int`, a torn read — reaches this
     * state with no attacker and no malformed frame at all. `DurableStoreRaftStorage` is kuilt's own
     * adapter and does not change that: it validates no ranges, by design.
     * That is the case [checkedRestoredTerm] argues at length, and an operator told to hunt for an attacker
     * who does not exist would be sent to the wrong half of the system by the very line that is supposed to
     * be this change's whole deliverable. Local storage is checked first because it is the cheaper check and
     * the likelier cause.
     */
    private fun ceilingDiagnostic(attempt: String): String =
        "suppressed $attempt: currentTerm=${state.currentTerm} has reached the plausibility ceiling " +
            "$MAX_PLAUSIBLE_TERM, so the term this election must propose would be written to durable " +
            "storage successfully and then REFUSED BY THIS NODE'S OWN RESTORE GUARD ON ITS NEXT START, " +
            "leaving it permanently unbootable. The election is suppressed to keep this node startable, " +
            "and to keep the increment clear of Long overflow (#1886). This node can no longer be " +
            "elected and will not " +
            "recover. A term this high has two possible origins: this node's own durable storage (a " +
            "RaftStorage adapter that returned a corrupt term — no attacker required), or a malformed or " +
            "hostile frame from a peer. Inspect this node's persisted term first, then the peer that last " +
            "raised it; then re-provision this node from empty state."

    /**
     * Report the [termPinnedAtCeiling] condition on the engine's two observable surfaces.
     *
     * Never throws: this is reached from the actor loop on a path a remote frame controls, so a `require`
     * here would convert one hostile frame into permanent node death (#1818).
     *
     * Also closes the election-metric lifecycle. Both call sites return *before* the
     * [RaftMetric.ElectionTimedOut] emit that [startRealElection] would otherwise perform, and no
     * [RaftMetric.ElectionStarted] will ever follow, so a prior unresolved election's `ElectionTimedOut`
     * has to fire here or the `ElectionStarted → ElectionWon`/`ElectionTimedOut` pair documented on
     * [RaftMetric] never terminates. Mirrors `relinquishToFollower`'s identical closure.
     */
    private fun reportTermPinnedAtCeiling(attempt: String) {
        if (electionStartTime != null) {
            emitMetric(RaftMetric.ElectionTimedOut(electionStartTerm))
            electionStartTime = null
        }
        emitMetric(RaftMetric.ElectionSuppressedTermCeiling(state.currentTerm, MAX_PLAUSIBLE_TERM))
        // Latched to once per node — see ceilingWarnLogged. The metric above is not latched.
        if (ceilingWarnLogged) {
            debug { ceilingDiagnostic(attempt) }
        } else {
            ceilingWarnLogged = true
            logger.warn { "[raft:${transport.selfId}] ${ceilingDiagnostic(attempt)}" }
        }
    }

    private suspend fun onElectionTimeout() {
        if (leads) return
        // A re-timing-out Candidate (probe didn't gather quorum) drops back to follower role
        // for the probe phase so the role accurately reflects "not yet a candidate".
        office = restingOffice()
        // #1886/#1897: the PreVote below would carry `currentTerm + 1`, above the ceiling. Peers no
        // longer refuse that term — #1897 made adoption bound the JUMP, so a peer at our term admits a
        // step of one — but this node must still not reach it: `checkedRestoredTerm` refuses a durable
        // term above the ceiling, so campaigning there ends in a node that cannot boot. Report it and
        // re-arm rather than campaign toward that state — re-arming keeps the metric repeating so the
        // condition reads as a level (the log is latched separately). See termPinnedAtCeiling: this
        // contains, it does not fix.
        //
        // Deliberately placed AFTER the role write, not before it. A node can land exactly ON the
        // ceiling and become a Candidate there (an election from `2^60 - 1` persists `2^60`, which the
        // wire bound admits); if that election then fails to win, guarding earlier would return with the
        // role still `Candidate` FOREVER — a permanently wrong `role` flow on the one change whose entire
        // product is diagnosability, and a direct contradiction of what this state reports. Ordering it
        // here also inherits the normal path's Learner handling: `restingOffice` re-derives the role from
        // live `membershipState`, so a demoted node is corrected before `resetElectionTimeout` reads
        // `office` to decide whether to re-arm at all (a learner must not).
        if (termPinnedAtCeiling()) {
            reportTermPinnedAtCeiling("pre-vote")
            resetElectionTimeout()
            return
        }
        // #3123: a node whose removal is committed sends no PreVote. The timer re-arms as an idle tick, so a
        // later configuration that names this node again is honoured at the next timeout. See [promotable].
        if (!promotable) {
            debug { "onElectionTimeout: not promotable (removal committed) — no campaign" }
            resetElectionTimeout()
            return
        }
        // A node that can read the log had better win, for then nobody has to hand over. So this one waits once for the longest time that another one
        // may take. What restarts the timer meanwhile brings back the ordinary wait, so it is never later than that.
        if (state.tooOld && !letOthersStandFirst) {
            letOthersStandFirst = true
            armElectionTimer(raftConfig.electionTimeoutMax.inWholeMilliseconds)
            return
        }
        val proposed = state.currentTerm + 1
        preVoteTerm = proposed
        preVoteRound++
        preVotesGranted.clear()
        preVotesGranted += transport.selfId
        resetElectionTimeout()
        // Single-voter (or all other voters already granted): self pre-vote satisfies quorum — skip probe.
        if (state.membershipState.voterQuorumReached(preVotesGranted - transport.selfId, transport.selfId)) { startRealElection(); return }
        emitTrace(RaftTraceEvent.PreVoteStarted(nextClock(), transport.selfId, proposed))
        val pv = RaftMessage.PreVote(proposed, state.lastLogIndex, state.lastLogTerm, preVoteRound)
        otherVoters.forEach { send(it, pv) }
    }

    /**
     * Gate the actual term bump behind a pre-vote quorum. Verbatim body of the old [onElectionTimeout].
     *
     * [leadershipTransfer] is threaded onto every [RaftMessage.RequestVote] this election emits. It is
     * `true` only when the election was triggered by a [RaftMessage.TimeoutNow] (a §3.10 graceful
     * transfer), granting the candidate §4.2.3 "permission to disrupt" a leader the recipients still
     * believe is alive. A normal (pre-vote-gated) election leaves it `false` so leader-stickiness holds.
     */
    private suspend fun startRealElection(leadershipTransfer: Boolean = false) {
        // #1886/#1897: `persistTermAndVote(currentTerm + 1, …)` below would write a term above the
        // ceiling to DURABLE storage, which [checkedRestoredTerm] then refuses to restart on (#1855),
        // bricking the next boot. That is now the WHOLE reason, and it is enough on its own: #1897 made
        // adoption bound the jump, so the RequestVote carrying that term is NOT refused by a peer at the
        // same term — it is admitted, and every voter that receives it persists the term too via
        // `stepDown`, spreading the unbootable state rather than containing it. Reached from
        // [onTimeoutNow] without passing [onElectionTimeout]'s guard, so this is a second, independent
        // check rather than a redundant one. See [termPinnedAtCeiling].
        if (termPinnedAtCeiling()) {
            preVoteTerm = null
            reportTermPinnedAtCeiling("election")
            resetElectionTimeout()
            return
        }
        // #3123: the second election entry point, not a redundant one. [onTimeoutNow] reaches here without
        // [onElectionTimeout] (§3.10 skips PreVote), so this is the only gate on that lane. A PreVote round
        // cannot complete across the removal-commit edge, because a follower's commit index moves only on an
        // accepted AppendEntries or InstallSnapshot and both clear [preVoteTerm]; for that lane the check is
        // defence in depth.
        if (!promotable) {
            preVoteTerm = null
            debug { "startRealElection: not promotable (removal committed) — no election" }
            resetElectionTimeout()
            return
        }
        preVoteTerm = null
        // If a prior election is still pending, it timed out — emit before overwriting the term.
        if (electionStartTime != null) {
            emitMetric(RaftMetric.ElectionTimedOut(electionStartTerm))
            logger.warn { "[raft:${transport.selfId}] election timed out for term $electionStartTerm" }
        }
        persistTermAndVote(state.currentTerm + 1, transport.selfId)
        votesGranted.clear()
        votesGranted += transport.selfId
        office = Office.Candidate
        resetElectionTimeout()
        // Record the election start time and emit the metric.
        electionStartTime = TimeSource.Monotonic.markNow()
        electionStartTerm = state.currentTerm
        emitMetric(RaftMetric.ElectionStarted(state.currentTerm))
        logger.debug { "[raft:${transport.selfId}] election started for term ${state.currentTerm}" }
        // Single-voter cluster: self-vote already satisfies quorum — become leader immediately.
        if (state.membershipState.voterQuorumReached(votesGranted - transport.selfId, transport.selfId)) { becomeLeader(); return }
        emitTrace(RaftTraceEvent.Timeout(nextClock(), transport.selfId, state.currentTerm))
        val rv = RaftMessage.RequestVote(state.currentTerm, state.lastLogIndex, state.lastLogTerm, leadershipTransfer)
        otherVoters.forEach { peer ->
            emitTrace(RaftTraceEvent.RequestVote(nextClock(), transport.selfId, peer, state.currentTerm, state.lastLogIndex, state.lastLogTerm))
            send(peer, rv)
        }
    }

    private suspend fun onRequestVote(from: NodeId, m: RaftMessage.RequestVote) {
        // §4.2.3 leader-stickiness: a node within its leader-lease rejects a higher-term
        // RequestVote without adopting the term, preventing a partitioned voter from deposing
        // a healthy leader the moment it regains connectivity.
        //
        // §3.10 exception: if we are the leader and a transfer to `from` is in flight, we must
        // NOT apply leader-stickiness — the transfer explicitly authorises this candidate to run
        // an election. Step down before normal vote processing so the vote is granted naturally.
        //
        // §4.2.3 exception: a transfer target's RequestVote carries the [leadershipTransfer] "permission
        // to disrupt" flag. Every OTHER voter (not just the old leader) must process it even while it
        // believes a leader is alive — otherwise at n>=4 the target loses its first election to
        // lease-holding voters. The flag ONLY bypasses this stickiness deny; term / §5.4.1 log / already-
        // voted checks below still run.
        val isTransferCandidate = leads && transfer.inFlightTarget == from
        if (!isTransferCandidate && !m.leadershipTransfer && leaderAlive && m.term > state.currentTerm) {
            // Sole reason by construction: this is an early return taken BEFORE any other conjunct is
            // evaluated, so no other clause has an opinion yet.
            emitTrace(RaftTraceEvent.VoteDenied(nextClock(), transport.selfId, from, m.term, setOf(DenyReason.LeaderAlive)))
            send(from, RaftMessage.RequestVoteResponse(state.currentTerm, false))
            return
        }
        if (m.term > state.currentTerm) stepDown(m.term, StepDownReason.HigherTermObserved)
        // #2052: each clause of the decision is evaluated ONCE into a named local, and the denial is
        // attributed by testing those same locals. The reason was previously re-derived from `state` by
        // a priority-ordered `when` whose last arm was a FALLTHROUGH — `else -> LogNotUpToDate` named
        // §5.4.1 without ever consulting [logOk]. That was sound only by an argument about the
        // `stepDown` above (it resolves `m.term > currentTerm`, so a false `grant` past the first two
        // arms did imply `!logOk`) and about the conjunction being exactly these three clauses. Adding a
        // fourth clause to `grant` and not to the `when` would have reported the new reason as
        // `LogNotUpToDate` forever, with nothing failing. There is no fallthrough now, so there is no
        // argument to keep true.
        val termOk = m.term == state.currentTerm
        val logOk = isLogUpToDate(ours = state.lastLogPosition, candidate = m.lastLogPosition)
        // The candidate is [from] — the transport's origin — never a payload field (#1912).
        val voteFree = state.votedFor == null || state.votedFor == from
        val grant = termOk && logOk && voteFree
        if (grant) {
            persistVote(from)
            resetElectionTimeout()
            emitTrace(RaftTraceEvent.VoteGranted(nextClock(), transport.selfId, from, m.term))
        } else {
            // `grant` is the conjunction of exactly these three locals, evaluated four lines up with no
            // state mutation in between, so `!grant` is `!termOk || !logOk || !voteFree` by De Morgan
            // and at least one branch below fires. That is a mechanical fact about names in scope, not
            // an argument about a distant line — and if it were ever false, `reasons.first()` throws
            // rather than mis-attributing. `!termOk` means BELOW our term: the `stepDown` above already
            // adopted anything higher. Arm order fixes [RaftTraceEvent.VoteDenied.reason].
            val reasons = buildSet {
                if (!termOk) add(DenyReason.StaleTerm)
                if (!voteFree) add(DenyReason.AlreadyVoted)
                if (!logOk) add(DenyReason.LogNotUpToDate)
            }
            emitTrace(RaftTraceEvent.VoteDenied(nextClock(), transport.selfId, from, m.term, reasons))
        }
        send(from, RaftMessage.RequestVoteResponse(state.currentTerm, grant))
    }

    private suspend fun onRequestVoteResponse(from: NodeId, m: RaftMessage.RequestVoteResponse) {
        if (m.term > state.currentTerm) { stepDown(m.term, StepDownReason.HigherTermObserved); return }
        if (office !is Office.Candidate || m.term != state.currentTerm) return
        if (m.voteGranted) {
            votesGranted += from
            if (state.membershipState.voterQuorumReached(votesGranted - transport.selfId, transport.selfId)) becomeLeader()
        }
    }

    /**
     * Respond to a pre-vote request: grant iff the proposed term is higher than ours, the
     * candidate's log is at least as up-to-date, and we have not heard from a live leader recently.
     * Does NOT mutate term, votedFor, or timers — pre-vote is hypothesis-only.
     */
    private suspend fun onPreVote(from: NodeId, m: RaftMessage.PreVote) {
        // #2052, as in [onRequestVote]: one evaluation per clause into a named local, attribution built
        // from those locals, no fallthrough arm. `else -> StaleTerm` previously named the term clause
        // without testing it.
        val termOk = m.term > state.currentTerm
        val logOk = isLogUpToDate(ours = state.lastLogPosition, candidate = m.lastLogPosition)
        val noLeader = !leaderAlive
        val grant = termOk && logOk && noLeader
        if (grant) {
            emitTrace(RaftTraceEvent.PreVoteGranted(nextClock(), transport.selfId, from, m.term))
        } else {
            // Arm order preserves what this handler has always reported first, which is NOT
            // [onRequestVote]'s order: on the pre-vote path a live leader is the actionable signal, so
            // it leads even though a stale term may have failed too.
            val reasons = buildSet {
                if (!noLeader) add(DenyReason.LeaderAlive)
                if (!logOk) add(DenyReason.LogNotUpToDate)
                if (!termOk) add(DenyReason.StaleTerm)
            }
            emitTrace(RaftTraceEvent.PreVoteDenied(nextClock(), transport.selfId, from, m.term, reasons))
        }
        send(from, RaftMessage.PreVoteResponse(state.currentTerm, grant, m.term, m.round, follows = leaderToVouchFor))
    }

    /**
     * The leader that this node follows right now, for a [RaftMessage.PreVoteResponse]. It is [leaderForTerm] and not
     * `_leader`, which says what the app may be told. It comes only from that leader's own messages, so a node never passes on a
     * name that it was told by a third one.
     *
     * It names only a voter of its own set. Otherwise nodes that all have the set without a removed leader could let it in on
     * each other's word for ever.
     */
    private val leaderToVouchFor: NodeId?
        get() = leaderForTerm?.takeIf { leaderAlive && it != transport.selfId && it in state.membershipState.voters }

    /**
     * Ask the voters that this node knows whom they follow (#4899).
     *
     * [onMessage] has just refused somebody who says that it leads. It may be a forger, or a leader that was made a voter while
     * this node was away. Any voter answers a [RaftMessage.PreVote] with the leader that it follows, and [heedVouch] hears that.
     * This one asks for no vote: it proposes the term that this node is in, so no answer counts towards an election.
     *
     * It asks only while it hears no leader, and once in an election timeout, however many messages are refused. A voter in
     * search of a leader sends as many. A learner, or a node that was removed, sends none, so it has to ask here.
     */
    private fun askWhoLeads() {
        if (leaderAlive || askedWhoLeadsJob?.isActive == true) return
        askedWhoLeadsJob = scope.launch { delay(raftConfig.electionTimeoutMin) }
        val question = RaftMessage.PreVote(state.currentTerm, state.lastLogIndex, state.lastLogTerm, preVoteRound)
        otherVoters.forEach { send(it, question) }
    }

    /**
     * A voter may have said whom it follows. Returns `false` if that contradicts what this node holds for the same term.
     *
     * Two leaders in one term mean that somebody lies (§5.2). Which one, this node cannot tell, so it keeps the one it has,
     * reports [RefusalGate.ForgedLeaderForTerm], and warns once for that term. It keeps the name of a voter that it knows as well:
     * that one is as much the first of two as a stranger is.
     *
     * Only a voter of this node's own set can vouch. A term below this node's own counts as well: the leader's message is then
     * answered with the higher term, as any other late one is, and the group moves on to it.
     */
    private suspend fun heedVouch(from: NodeId, m: RaftMessage.PreVoteResponse): Boolean {
        val leader = m.follows ?: return true
        if (from !in state.membershipState.voters) return true
        val pinned = leaderForTerm.takeIf { m.term == state.currentTerm }
        val agrees = (pinned == null || pinned == leader) && vouchedLeader.take(LeaderForTerm(m.term, leader))
        if (agrees) return true
        if (m.term > warnedOfTwoLeadersIn) {
            warnedOfTwoLeadersIn = m.term
            logger.warn {
                "[raft:${transport.selfId}] TWO LEADERS NAMED for term ${m.term} — $from follows $leader, and this node has " +
                    "heard of another one. A term has one leader, so a member of this group lies. Keeping the first."
            }
        }
        refuseFrame(from, m, RefusalGate.ForgedLeaderForTerm)
        return false
    }

    private suspend fun onPreVoteResponse(from: NodeId, m: RaftMessage.PreVoteResponse) {
        if (!heedVouch(from, m)) return
        if (m.term > state.currentTerm) { stepDown(m.term, StepDownReason.HigherTermObserved); return }
        if (preVoteTerm == null || m.proposedTerm != preVoteTerm || m.round != preVoteRound) return
        if (m.voteGranted) {
            preVotesGranted += from
            if (state.membershipState.voterQuorumReached(preVotesGranted - transport.selfId, transport.selfId)) startRealElection()
        }
    }

    private suspend fun becomeLeader() {
        val elapsed = electionStartTime?.elapsedNow() ?: Duration.ZERO
        electionStartTime = null
        emitMetric(RaftMetric.ElectionWon(state.currentTerm, elapsed))
        logger.debug { "[raft:${transport.selfId}] won election for term ${state.currentTerm} in ${elapsed.inWholeMilliseconds}ms" }

        letOthersStandFirst = false
        _groupWaitsForUpdate.value = false
        if (state.tooOld) {
            office = Office.Caretaker
            successors.begin(otherVoters)
            logger.info {
                "[raft:${transport.selfId}] leads term ${state.currentTerm} only to hand over: it is too old for its log. It brings the others up to " +
                    "date, and serves nobody. The apps see no leader."
            }
        } else {
            office = Office.Leader(transport.selfId)
        }
        // Winning the term IS the establishing event for it (#1906), and it cannot collide with an
        // earlier pin: becomeLeader is reachable only from Candidate, and becoming a Candidate bumps
        // the term, which invalidates whatever was pinned for the previous one.
        pinLeaderForTerm(transport.selfId)
        electionJob?.cancel()
        leaderAlive = true
        leaderLeaseJob?.cancel()
        // Clear, then initialise (#3124). This closes the cross-term hole by itself: a peer outside the
        // config cannot carry a value from an earlier leadership of this node into this one. The prune in
        // [recomputeMembership] also closes it, but only because this node's follower-side recompute saw
        // the removal; this line does not depend on that. It is what makes every matchIndex a this-term
        // value, which the onTimeoutNow guards below lean on. Keep both.
        state.resetPeerIndices(otherMembers, firstIndex = state.lastLogIndex + 1L)
        emitTrace(RaftTraceEvent.BecomeLeader(nextClock(), transport.selfId, state.currentTerm))
        heartbeatJob = scope.launch {
            while (true) {
                cmd.trySend(EngineCommand.HeartbeatTick)
                // The Duration overload, NOT `inWholeMilliseconds` (#1991). That floors, so any interval
                // under a millisecond became delay(0) and this loop spun as fast as the dispatcher would
                // schedule it — a hot loop on the leader in production, and under virtual time a loop that
                // never yields the clock, so a test hangs rather than fails. delay(Duration) quantises to
                // the same millisecond grid but rounds *up*, so it has no zero to fall into.
                withContext(timed) { delay(raftConfig.heartbeatInterval) }
            }
        }
        recentVoterContacts.clear()
        quorumCheckJob?.cancel()
        quorumCheckJob = scope.launch {
            while (true) {
                delay(randomElectionTimeoutMillis())
                cmd.trySend(EngineCommand.QuorumCheck)
            }
        }
        // ReadIndex state: reset for this leadership term. Any reads queued from a prior term
        // are already failed by relinquishToFollower; start fresh.
        readIndexTracker.reset()
        // Transfer state: a pending transfer can survive a step-down (#1243 — it resolves only on the
        // target's leader-authored message or its auto-timeout). If WE won an election first, the target
        // did not: fail the pending transfer so the resumed leadership doesn't inherit its propose gate.
        transfer.onSelfElected()?.let {
            debug { "becomeLeader: pending leadership transfer to ${it.value} abandoned — this node won instead" }
        }
        // §5.4.2: append a no-op from the new term so the commit guard (entry.term == currentTerm)
        // can advance commitIndex over any prior-term entries inherited from a previous leader.
        // appendNoOp arms readIndexTracker's no-op gate (onNoOpAppended) so readIndex() knows when to gate.
        appendNoOp()
        // §4.1: complete a transition this leader inherited already-committed (see below). Runs after the
        // no-op is appended so a single-voter leader that commits the no-op inline in appendNoOp has already
        // advanced commitIndex — and after it so the Simple(C_new) lands at lastLogIndex+1 above the no-op.
        finalizeInheritedCommittedJoint()
    }

    /**
     * §4.1 orphaned-Joint completion on election. The normal Joint→Simple(C_new) auto-append fires ONLY
     * from [advanceCommit]'s commit-window scan (via [onConfigCommitted]), and only on a leader. A
     * newly-elected leader can inherit a Joint whose entry is ALREADY committed, in either of two ways:
     *  - The ordinary one: it learned of the commit as a follower, which appends nothing (#4654), and won
     *    before the old leader's `Simple(C_new)` reached it.
     *  - Its commit was seeded directly, by an InstallSnapshot cut at/after the Joint
     *    ([finalizeInstalledSnapshot]) or restart recovery from such a snapshot (`init`).
     *
     * No later commit window on this node contains the Joint entry, so without this `Simple(C_new)` would
     * never be appended and the cluster would stay in Joint forever — every [onChangeMembership] rejected
     * by the settled-Simple guard, the dual quorum persisting indefinitely.
     *
     * When we become leader holding a committed Joint, append `Simple(C_new)` here — exactly what
     * [onConfigCommitted]'s Joint branch would have done — reusing [appendConfigEntry] so the behaviour
     * matches the normal path (the trailing `Simple(C_new)` commits, [onConfigCommitted]'s Simple branch
     * only completes any pending change, and [advanceCommit] steps a removed leader down afterwards).
     *
     * Two guards keep this from stepping on the normal path:
     *  - `membershipState is Joint` ⇒ no `Simple(C_new)` follows the Joint in the log yet (membership always
     *    reflects the last config entry). This is the same double-append guard [onConfigCommitted] uses; a
     *    leader that inherited the Joint's trailing Simple already resolves to Simple and is skipped.
     *  - The Joint must already be committed (`currentCommitIndex >= jointIndex`). A Joint still in flight
     *    (its entry above `commitIndex`) is finished by the commit-window path when the no-op carries it to
     *    commit — pre-empting that here would double-append.
     */
    private suspend fun finalizeInheritedCommittedJoint() {
        val joint = state.membershipState as? MembershipState.Joint ?: return
        // The Joint entry's index: its position in the live log, or — when it was compacted into the
        // snapshot (no config entry survives in the log) — the snapshotIndex, which is committed by
        // definition. Since membershipState is Joint, the last config entry (when present) IS the Joint.
        val jointIndex = state.log.lastOrNull { it.config != null }?.index ?: state.snapshotIndex
        if (state.currentCommitIndex < jointIndex) return // still in flight — the commit-window path finishes it
        debug { "becomeLeader: inherited a committed Joint (index=$jointIndex) — appending Simple(C_new=${joint.new})" }
        appendConfigEntry(ConfigPayload(old = null, new = joint.new))
    }

    private suspend fun appendNoOp() {
        val noOpIndex = state.lastLogIndex + 1L
        readIndexTracker.onNoOpAppended(noOpIndex)   // gate for readIndex(): must not return before this commits
        val noOp = LogEntry(noOpIndex, state.currentTerm, byteArrayOf(), isNoOp = true)
        state.append(noOp)
        storage.appendEntries(listOf(noOp))
        otherMembers.forEach { sendEntries(it) }
        // Single-voter: no peers will ACK — check for immediate commit.
        tryAdvanceLeaderCommit()
    }

    private suspend fun stepDown(newTerm: Long, reason: StepDownReason) {
        // higher term: adopt it, then relinquish leadership
        persistTermAndVote(newTerm, null)
        relinquishToFollower(reason)
    }

    /**
     * Same-term step-down: relinquish leadership without bumping the term (CheckQuorum path).
     * The term is already current — no persistence required.
     */
    private suspend fun stepDownToFollower(reason: StepDownReason) = relinquishToFollower(reason)

    /**
     * Demote to the appropriate follower/learner role on contact from a live leader — a valid
     * AppendEntries or InstallSnapshot ([onAppendEntries] / [onInstallSnapshot]). The common case, a
     * Follower/Candidate/Learner recognising the leader, is a cheap role assignment.
     *
     * Defense-in-depth (#1250): if this node is somehow STILL [Office.Leader] when a same-term
     * leader-contact message arrives, Election Safety was violated (two leaders in one term — an
     * F1-class bug, or storage misbehaviour). A bare `office = restingOffice` would leave the
     * deposed leader's heartbeat/quorum-check/lease jobs running, its pending proposals/config-changes/
     * reads unresolved, and its dedup cache populated. Route that demotion through the same-term
     * relinquish path so all of it tears down. Unreachable while Election Safety holds; free otherwise.
     * (A higher-term message already relinquished via [stepDown] before we get here, so this only ever
     * observes Leader in the same-term, Election-Safety-violating case.)
     */
    private suspend fun demoteToFollowerOnLeaderContact() {
        if (leads) {
            stepDownToFollower(StepDownReason.AppendEntriesFromLeader)
        } else {
            office = restingOffice()
        }
    }

    /**
     * Shared leadership-relinquish body: cancel all leader jobs, fail pending proposals,
     * reset follower state, emit the trace event, and restart the election timer.
     * Called by both [stepDown] (after a term adoption) and [stepDownToFollower] (same-term).
     *
     * An in-flight leadership transfer is deliberately NOT resolved here (#1243): the sender of the
     * message that triggered the step-down identifies neither the election winner nor even a campaigner,
     * so completing (or failing) the transfer on step-down mis-resolves it on degraded networks. The
     * transfer stays pending; it completes only via `transfer.onLeaderElected` — a leader-authored
     * message *sent by* the target at a higher term ([onAppendEntries]/[onInstallSnapshot]) — and
     * otherwise fails on its auto-timeout, an explicit cancel, or this node's own re-election
     * ([becomeLeader] → `transfer.onSelfElected`).
     */
    private suspend fun relinquishToFollower(reason: StepDownReason) {
        if (leads) {
            heartbeatJob?.cancel()
            quorumCheckJob?.cancel()
            val cause = LeadershipLostException()
            failPending(cause)
            failPendingConfigChange(cause)
            readIndexTracker.failAll(LeadershipLostException("lost leadership before read confirmed"))
            debug { "relinquishToFollower($reason): failed in-flight proposals, config change, and pending reads" }
            outboxes.withdrawAppendEntries()   // a new term's streams begin with nothing on their way
            snapshotSender.abandonAll()   // leader-only transfer state — abandon any in-flight snapshot sends
            dedupCache.clear()     // leader-only best-effort dedup cache — a new leader starts cold
            // An in-flight leadership transfer intentionally survives this step-down — see the KDoc.
        }
        leaderAlive = false
        leaderLeaseJob?.cancel()
        _groupWaitsForUpdate.value = false
        preVoteTerm = null          // discard any in-flight pre-vote probe when stepping down
        // If we were a candidate, the election for the prior term implicitly timed out.
        if (office is Office.Candidate && electionStartTime != null) {
            emitMetric(RaftMetric.ElectionTimedOut(electionStartTerm))
            electionStartTime = null
        }
        office = restingOffice(leader = null)
        emitTrace(RaftTraceEvent.BecomeFollower(nextClock(), transport.selfId, state.currentTerm, reason))
        resetElectionTimeout()
    }

    /**
     * CheckQuorum tick: count voters that reached us this window (+1 for self).
     * If fewer than quorumSize, the leader is on the minority side of a partition — step down
     * at the same term (no term bump).
     */
    private suspend fun onQuorumCheck() {
        if (!leads) return
        val contacted = recentVoterContacts.toSet()
        recentVoterContacts.clear()
        // membershipState.quorumOfContacts credits self per voter set (only when self ∈ that set).
        if (!state.membershipState.quorumOfContacts(contacted, transport.selfId)) {
            debug { "onQuorumCheck: lost quorum — contacted=$contacted membershipState=${state.membershipState}" }
            stepDownToFollower(StepDownReason.LostQuorum)
        } else if (office is Office.Caretaker) {
            _groupWaitsForUpdate.value = successors.nobodyIsThere(contacted, otherVoters)
        }
    }

    // ── ReadIndex ─────────────────────────────────────────────────────────────

    /**
     * Handle a readIndex() request from the actor channel.
     *
     * Non-leader: complete exceptionally with [NotLeaderException] immediately. The leadership check is
     * engine state; the freshness/gate arithmetic is delegated to [readIndexTracker]. On a
     * [ReadIndexTracker.ReadDecision.ResolveNow] (self alone is a fresh quorum) the engine completes the
     * deferred here; on [ReadIndexTracker.ReadDecision.Queued] it logs and awaits a later quorum ACK via
     * [onAppendEntriesResponse] → [ReadIndexTracker.resolve]; on [ReadIndexTracker.ReadDecision.Gated]
     * (the §8 current-term-no-op gate is not yet crossed) the tracker parks the re-invocation below —
     * redelivered from [advanceCommit] via [ReadIndexTracker.onNoOpCommitted] once the no-op commits.
     */
    private fun onRequestReadIndex(deferred: CompletableDeferred<Long>) {
        if (!serves) {
            deferred.completeExceptionally(NotLeaderException("readIndex: not the current leader"))
            return
        }
        val decision = readIndexTracker.request(
            deferred = deferred,
            commitIndex = state.currentCommitIndex,
            membership = state.membershipState,
            selfId = transport.selfId,
            reinvoke = { onRequestReadIndex(deferred) },
        )
        when (decision) {
            ReadIndexTracker.ReadDecision.Gated -> Unit
            is ReadIndexTracker.ReadDecision.ResolveNow -> deferred.complete(decision.readIndex)
            is ReadIndexTracker.ReadDecision.Queued ->
                debug { "onRequestReadIndex: queued ri=${decision.readIndex} sinceRound=${decision.sinceRound} pendingReads=${decision.pendingCount}" }
        }
    }

    // ── Log replication ───────────────────────────────────────────────────────

    private suspend fun onHeartbeat() {
        if (!leads) return
        readIndexTracker.bumpRound()   // bump the round counter before sending so ACKs that arrive back reference a round > any pre-send sinceRound
        otherMembers.forEach {
            streamTo(it).heartbeat()
            sendHeartbeat(it)
        }
    }

    /** Tells [peer] that its leader is there, with entries if it lacks some that are not on their way. */
    private suspend fun sendHeartbeat(peer: NodeId) {
        if (!sendEntries(peer)) sendAppendEntries(peer, endOfWhatWasSent(peer), emptyList())
    }

    /**
     * What a heartbeat to [peer] names as the entry before it. That is the end of what was sent there, so the answer shows
     * whether it arrived. For a peer that gets a snapshot it is the end of the snapshot: the peer refuses it until it has all
     * of that, and [SnapshotSender.lost] reads the refusal.
     */
    private fun endOfWhatWasSent(peer: NodeId): LogPosition {
        val stream = streamTo(peer)
        if (!needsSnapshot(stream)) return positionOf(stream.prevLogIndex)
        return snapshotSender.goingTo(peer) ?: positionOf(state.snapshotIndex)
    }

    /**
     * Sends [peer] the entries that it lacks and that are not on their way, as many batches as its [EntryStream] takes, or
     * the next chunk of a snapshot. Returns whether anything was sent.
     */
    private suspend fun sendEntries(peer: NodeId): Boolean {
        val stream = streamTo(peer)
        if (needsSnapshot(stream)) return sendSnapshotChunk(peer)
        var any = false
        while (stream.takes(1)) {
            val batch = boundedBatch(logSliceFrom(state.log, state.snapshotIndex, stream.prevLogIndex + 1L))
            if (batch.entries.isEmpty() || !stream.takes(batch.bytes)) break
            sendAppendEntries(peer, positionOf(stream.prevLogIndex), batch.entries)
            stream.sent(batch.entries.last().index, batch.bytes, readIndexTracker.round)
            any = true
        }
        return any
    }

    /** A peer that joined after the election has no stream yet. Its first one begins at the start of the log. */
    private fun streamTo(peer: NodeId): EntryStream = state.streams.getOrPut(peer) { state.newStream(1L, since = newRound()) }

    /** Forgets what is on its way to [peer] and begins again at [nextIndex]. */
    private suspend fun restartStream(peer: NodeId, nextIndex: Long) {
        outboxes.withdrawAppendEntries(peer)
        streamTo(peer).restart(nextIndex, since = newRound())
        sendHeartbeat(peer)
    }

    private fun newRound(): Long {
        readIndexTracker.bumpRound()
        return readIndexTracker.round
    }

    /** §7: whether what the peer of [stream] needs next is compacted away, so that it gets a snapshot before any entry. */
    private fun needsSnapshot(stream: EntryStream): Boolean = stream.prevLogIndex < state.snapshotIndex

    private fun positionOf(index: Long): LogPosition {
        val term = if (index == state.snapshotIndex) {
            state.snapshotTerm
        } else {
            state.entryAt(index)?.term
                ?: error("prevTerm for in-window index $index missing (snapshotIndex=${state.snapshotIndex}, lastLogIndex=${state.lastLogIndex})")
        }
        return LogPosition(term = term, index = index)
    }

    private fun leadsAs(): LeadsAs = when {
        office !is Office.Caretaker -> LeadsAs.Leader
        _groupWaitsForUpdate.value -> LeadsAs.CaretakerOfAGroupThatWaits
        else -> LeadsAs.Caretaker
    }

    private suspend fun sendAppendEntries(peer: NodeId, prev: LogPosition, entries: List<LogEntry>) {
        debug { "sendAppendEntries($peer): prevIndex=${prev.index} prevTerm=${prev.term} entries=${entries.size} commit=${state.currentCommitIndex}" }
        emitTrace(
            RaftTraceEvent.AppendEntries(
                clock = nextClock(),
                from = transport.selfId,
                to = peer,
                term = state.currentTerm,
                prevLogIndex = prev.index,
                prevLogTerm = prev.term,
                entryCount = entries.size,
                leaderCommit = state.currentCommitIndex,
            )
        )
        send(
            peer,
            RaftMessage.AppendEntries(
                term = state.currentTerm,
                prevLogIndex = prev.index,
                prevLogTerm = prev.term,
                entries = entries,
                leaderCommit = state.currentCommitIndex,
                round = readIndexTracker.round,
                ct = leadsAs().ct,
            )
        )
    }

    /**
     * The entries [logSliceFrom] produced, truncated to [BATCH_BYTES] (#4833) and to what the transport can actually carry
     * (#2150). [EntryStream] says how many such batches are on their way at once.
     *
     * `logSliceFrom` returns the **entire** un-replicated tail. On a transport that publishes and
     * enforces a payload budget an over-budget frame is refused at the *sender*, which makes an
     * unbounded batch a permanent wedge rather than a slow round: the follower never sees the frame,
     * so it never rejects it and `nextIndex` never backs up; it never acks it, so `nextIndex` never
     * advances; and the next heartbeat mints the identical frame. Nothing self-heals it, and enough
     * wedged followers cost the leader its commit quorum.
     *
     * **Truncating is safe because AppendEntries is prefix-ordered.** The batch *begins* at the follower's
     * `nextIndex`, or behind the batch sent before it, so the §5.3 consistency check refuses it unless the
     * follower has all before it. The tail then drains in batches, each sent as soon as there is room for it.
     *
     * **Always at least one entry.** A single entry that cannot fit is sent anyway, alone, and dropped
     * loudly at the transport. Emitting zero would be worse: the frame degrades into a heartbeat the
     * follower *acks*, so the leader would spin forever with no log line naming why. Refusing such an
     * entry before it can reach the log is [checkProposeFitsTransport]'s job for a command and
     * [configRefusal]'s for a membership change (#2721). The residual case is an entry admitted under
     * a larger budget than the one it is sent under: this node's budget shrank, or it leads a term
     * after a leader whose budget was larger. No gate can close that, and it is exactly what the
     * drop-with-`warn` in `SeamRaftTransport.sendTo` exists to name.
     *
     * **Cost.** [encodedSize] is called until the budget is exceeded, so at most one entry more than
     * fits — bounded by the batch, not by the tail. In steady state the tail is one entry or none.
     *
     * **This makes the forward-only commit clamp in [onAppendEntries] load-bearing.** A truncated batch
     * carries the leader's own `leaderCommit`, which now routinely sits *above* where the batch ends —
     * the relation `leaderCommit <= lastNewIndex` that every full-suffix frame satisfied is gone. The
     * clamp, and the exact-attestation `lastNewIndex` it clamps against (#1248/#1249), are what stop a
     * follower committing entries it does not yet hold. See `ForwardOnlyCommitClampTest`.
     */
    private fun boundedBatch(tail: List<LogEntry>): Batch {
        val limit = minOf(BATCH_BYTES, (transport.maxPayloadBytes ?: Int.MAX_VALUE) - HEADER_BUDGET)
        var used = 0
        var fit = 0
        for (entry in tail) {
            val size = encodedSize(entry)
            if (fit > 0 && used + size > limit) break
            used += size
            fit++
        }
        return Batch(tail.subList(0, fit), used)
    }

    private class Batch(val entries: List<LogEntry>, val bytes: Int)

    /**
     * The bytes [entry] contributes to an encoded [RaftMessage.AppendEntries] — **measured, not
     * estimated**.
     *
     * CBOR elements are self-delimiting and a definite-length array is its header followed by the
     * concatenated elements, so a batch's cost is exactly the envelope plus the sum of these. It is
     * measured rather than derived from `command.size` because an entry costs more than its command:
     * its own `index` / `term` / `dedupKey` / `config`, plus the CBOR byte-string header on the
     * command itself, which steps with the command's length (#2160). The gap used to be a factor of
     * two on top of that, and measuring was already the answer then.
     */
    private fun encodedSize(entry: LogEntry): Int = raftCbor.encodeToByteArray(entry).size

    // ── §7 InstallSnapshot ──────────────────────────────────────────────────────

    /**
     * Raw state bytes carried per chunk of a snapshot whose membership is [config], on its way to
     * [peer]: the configured ceiling, or what the transport's payload budget leaves once the
     * **measured** envelope and the payload's own byte-string header are paid — whichever is smaller.
     * `null` refuses the transfer outright; see "Why a refusal" below.
     *
     * The two inputs are in **different units**, which is what this used to get wrong.
     * `snapshotChunkCeiling` bounds the *raw* state bytes in a chunk; `maxPayloadBytes` bounds the
     * *encoded frame*. Taking `minOf` of them directly and subtracting [HEADER_BUDGET] treated a wire
     * bound as a raw one, so a chunk sized to fit could encode to twice the budget and be dropped — at
     * the 16 KiB default ceiling, a chunk sized to 16128 B encoded to as much as 32258 B while CBOR
     * still wrote a `ByteArray` as an array of integers (#2150). Since #2160 the two units differ by
     * a 1–5 byte header rather than by a factor, and [snapshotSliceBytes] converts between them.
     *
     * **Why the reserve is measured and not [HEADER_BUDGET] (#2720).** [RaftMessage.InstallSnapshot]
     * carries `config: ConfigPayload?` — a [ClusterConfig] of consumer-supplied [NodeId]s — on *every*
     * chunk, deliberately, so an installer can adopt the membership whichever chunk it finalizes on. A
     * flat 256 B cannot cover that and no bound on anything the library controls can make it: five
     * twenty-character ids cost 309 B in a simple payload and 445 B in a joint one at the plausibility
     * ceiling, against an envelope of 175 B with no config at all, when #2720 was found. (#2160 took
     * 58 B off every one of those — 57 B for the short frame tags, one for the empty payload's
     * byte-string header; six such ids cost 276 B now, and a joint payload moving five to six
     * costs 391 B, 4 B of each for what a caretaker says.) Every full chunk was therefore
     * minted over the transport's budget, refused at [SeamRaftTransport.sendTo] (which must swallow
     * `PayloadTooLarge`), never acked — so [SnapshotSender] never advanced that peer's offset and the
     * leader re-sent the identical frame forever. A follower needing a snapshot could never be caught
     * up, and `AppendEntries` could not help it either: its prefix was compacted away.
     *
     * So this follows [checkProposeFitsTransport], which took the same shape one lane over for the
     * same reason: **published conservatively, enforced by measuring.** [HEADER_BUDGET] survives as
     * the floor — it binds only in the config-free case, where it preserves the sizing this module's
     * existing chunking tests were calibrated against — while a config-carrying snapshot is charged
     * what [snapshotChunkReserve] measures around its actual membership.
     *
     * **Correctness does not rest on that floor.** [snapshotChunkReserve] is already the true worst
     * case, so dropping the `maxOf` would leave every frame inside the budget. The floor changes two
     * things, neither of them safety. It makes config-free chunks smaller — 3838 raw bytes rather than
     * 3973 at a 4 KiB budget — and that stride is now pinned
     * (`InstallSnapshotTest.aChunkIsSizedToTheWireBudget_notTheRawOne`), so removing the floor reds.
     * And it **decides the refusal** for a config-free snapshot at budgets from 122 B to 256 B: the
     * measured config-free reserve is 121 B, so a one-byte chunk fits from 122 B, but the floor charges
     * 256 B and refuses everything up to it — a transfer that used to progress there, one byte per
     * chunk, before the refusal existed. No test sits in that band. The floor is kept for
     * compatibility — the existing chunking tests' arithmetic — and as the one number a reader of
     * [HEADER_BUDGET] may still rely on.
     *
     * **Why the slice is sized in closed form here, where the propose lane measures.**
     * [checkProposeFitsTransport] measures the command's *encoded* size, header included, and compares
     * it to `budget − reserved`, so it never has to know what the header costs. This lane has no bytes
     * yet — it must choose a slice *before* there are any — so it computes the header instead, in
     * [snapshotSliceBytes]: strip the one-byte header the empty-payload probe carries, and charge the
     * header of the whole window that is left. Merely dropping the old divisor would have charged the
     * empty payload's header against a chunk that carries a wider one, putting every full chunk 1–4 B
     * over budget at the plausibility ceiling — invisible to any assertion with slack, which is why
     * `SnapshotEnvelopeReserveTest.aSliceAtThePlausibilityCeilingFitsTheBudgetWithNoSlack` checks it
     * with none. Both of [SnapshotSender.nextChunk]'s checks — against the caller's record before the
     * load and against the loaded meta after it — call this, so they cannot disagree on the form.
     *
     * **Why a refusal, and why there is no `coerceAtLeast(0)` escape.** This used to floor at 1,
     * because a zero-byte chunk would never terminate a transfer. That floor is right for its original
     * reason and wrong once the envelope can exhaust the whole budget: the one-byte chunk is minted
     * over budget, refused at the transport, never acked, and re-sent forever — the same permanent
     * wedge, now produced *by* the guard, and silently, because a dropped frame emits nothing the
     * sender can see. Nor can this return `0` the way [checkProposeFitsTransport] does: there is no
     * caller on the stack to hand a typed `PayloadTooLarge` to, since a transfer runs on the actor
     * loop driven by heartbeats. So the honest answer is to send nothing and *say so* —
     * [reportSnapshotChunkEnvelopeOverBudget], whose [RaftMetric.SnapshotChunkEnvelopeOverBudget]
     * names both numbers an operator can move.
     *
     * **The ceiling is not this function's to guard; `RaftConfig.init` refuses one below 1 (#2839).**
     * The refusal above covers the *wire* term — no room left in the budget. The *ceiling* term is
     * consumer configuration, and a `0` or negative ceiling breaks the transfer on **both** paths: the
     * unbudgeted first line returns it as given, so a `0` yields zero-byte chunks that never advance
     * `done` and a negative value throws in `copyOfRange` on the actor loop. That is why the check
     * lives at construction rather than here. The trailing `maxOf(1, …)` predates it and never reached
     * the unbudgeted path; with the ceiling validated and `rawFromWire >= 1` established by the
     * refusal, `minOf` is already at least 1, so the floor changes nothing reachable. Do not read it
     * as what makes a small ceiling safe.
     *
     * A consequence worth naming: with **no** published budget this returns `snapshotChunkCeiling`
     * whole, where it once subtracted [HEADER_BUDGET] from it. That subtraction was never right —
     * `snapshotChunkCeiling` bounds the chunk's *state bytes*, and there is no frame limit to reserve
     * against when the transport names none.
     */
    private fun chunkBytes(peer: NodeId, config: ConfigPayload?): Int? {
        val wireCap = transport.maxPayloadBytes ?: return raftConfig.snapshotChunkCeiling
        val reserved = maxOf(HEADER_BUDGET, snapshotChunkReserve(config))
        val rawFromWire = snapshotSliceBytes(wireCap, reserved)
        if (rawFromWire < 1) {
            reportSnapshotChunkEnvelopeOverBudget(peer, reserved, wireCap)
            return null
        }
        return maxOf(1, minOf(raftConfig.snapshotChunkCeiling, rawFromWire))
    }

    /**
     * What a [RaftMessage.InstallSnapshot] carrying [config] and an **empty** payload costs on the
     * wire — the quantity [chunkBytes] holds back, **measured** around the snapshot's actual
     * membership rather than assumed to be [HEADER_BUDGET] (#2720).
     *
     * **Why an empty payload, and what it does not measure.** CBOR is definite in structure and every
     * enclosing header here is a function of element *count*, so the envelope's cost is additive in
     * the payload — `frame(data) == reserve − wire(empty) + wire(data)` — which is what makes the
     * probe `O(|config|)` rather than a second `O(chunk)` encode. What the empty payload does **not**
     * stand in for is the payload's own header: under [raftCbor]'s byte-string framing (#2160) that
     * steps 1 → 2 → 3 → 5 bytes across lengths 24 / 256 / 65536, and the probe carries the narrowest.
     * So this number is not the slice's reserve on its own: [snapshotSliceBytes] strips the empty
     * header back out and charges the header of the whole window instead. Using it directly — the
     * shape this lane had while CBOR wrote a `ByteArray` as an indefinite-length array with a constant
     * two-byte wrapper — puts every full chunk 1–4 B over budget, and the [HEADER_BUDGET] floor hides
     * that at the budgets most tests use. `SnapshotEnvelopeReserveTest` pins the sizing with no slack,
     * and it can only do so because it encodes with this file's [raftCbor]: a restated `Cbor` stayed
     * green through #2160's codec change (measured), so do not give it one.
     *
     * **Why the widest `Long`s.** `offset` grows across the very transfer this reserve bounds, and
     * `term` / `lastIncludedIndex` / `round` move on their own; charging [MAX_PLAUSIBLE_INDEX] /
     * [MAX_PLAUSIBLE_TERM] / [Long.MAX_VALUE] makes the result independent of when it is taken, so a
     * chunk sized at the start of a transfer is still sized correctly at the end. It is the same
     * conservatism [proposeEnvelopeBytes] takes and for the same reason; the cost is ~40 B of
     * over-reserve early in a transfer, and it is the direction that fails safe.
     *
     * **Why it says that a caretaker sends it.** The same transfer may go on under one, and what that says takes room.
     *
     * **Why `needs` is that of the stored snapshot.** A transfer in flight can carry an older one, and that one needs no more.
     *
     * **Why it is not cached.** The result is a pure function of the snapshot's `config` and `needs`, which
     * change only at a compaction; a cache keyed on them would be sound. But this runs once per chunk
     * (twice on a transfer's first, see `SnapshotSender.nextChunk`) on the actor loop against a
     * `copyOfRange` of up to `snapshotChunkCeiling` bytes taken in the same call, and it encodes only
     * the config — the copy dominates it by orders of magnitude. On a refusal there is no copy and no
     * load, so this `O(|config|)` encode is the whole per-heartbeat cost of a stranded peer.
     */
    private fun snapshotChunkReserve(config: ConfigPayload?): Int {
        val probe: RaftMessage = RaftMessage.InstallSnapshot(
            term = MAX_PLAUSIBLE_TERM,
            lastIncludedIndex = MAX_PLAUSIBLE_INDEX,
            lastIncludedTerm = MAX_PLAUSIBLE_TERM,
            offset = MAX_PLAUSIBLE_INDEX,
            data = ByteArray(0),
            done = false,
            config = config,
            round = Long.MAX_VALUE,
            needs = state.snapshotNeeds,
            ct = LeadsAs.CaretakerOfAGroupThatWaits.ct,
        )
        return raftCbor.encodeToByteArray(probe).size
    }

    /**
     * Report that no snapshot chunk can be sent to [peer] at all: the envelope alone costs
     * [reserved] B inside a [wireCap] B payload budget (#2720).
     *
     * Same split as [reportSnapshotRejectedSizeCeiling], and for the same reason. The
     * [RaftMetric.SnapshotChunkEnvelopeOverBudget] emit is **unlatched**, because a consumer samples
     * it as a level and "is this still happening?" is exactly what separates the two readings: a
     * transient dip — `Seam.maxPayloadBytes` is a reading, not a lease, so a peer attaching over a
     * tighter link lowers it and the transfer resumes on its own when that peer leaves — from a
     * standing misconfiguration in which this follower never converges and nothing recovers. The
     * `warn` is latched to once per node, since the remedy it names does not change with repetition
     * and an unlatched one would fire every heartbeat, for every stranded peer, forever.
     *
     * Never throws: this runs on the actor loop, where an escaping exception unwinds the loop and
     * tears the node down (#1818).
     */
    private fun reportSnapshotChunkEnvelopeOverBudget(peer: NodeId, reserved: Int, wireCap: Int) {
        emitMetric(RaftMetric.SnapshotChunkEnvelopeOverBudget(peer, reserved, wireCap))
        if (!snapshotEnvelopeOverBudgetWarnLogged) {
            snapshotEnvelopeOverBudgetWarnLogged = true
            logger.warn { "[raft:${transport.selfId}] ${snapshotEnvelopeDiagnostic(peer, reserved, wireCap)}" }
        } else {
            debug { snapshotEnvelopeDiagnostic(peer, reserved, wireCap) }
        }
    }

    /**
     * The operator-facing diagnostic for [reportSnapshotChunkEnvelopeOverBudget].
     *
     * Built by a function rather than inlined so the `warn` and `debug` call sites share one text
     * while both stay lazy — neither builds the string unless its level is enabled. Mirrors
     * [snapshotCeilingDiagnostic].
     *
     * Names the two numbers an operator can actually move, and what clears a joint-config refusal,
     * which differs by state. A joint configuration carries two [ClusterConfig]s, so a cluster whose
     * settled membership fits can still be stranded by a snapshot cut mid-change, and that does
     * **not** clear when the change commits: [onCompact] stamps a snapshot's config once, at the cut,
     * and nothing re-stamps it. A new snapshot cut past the change clears it whether or not a transfer
     * was in flight: a fresh attempt measures the stored snapshot, and a refused in-flight transfer
     * pinned below the stored snapshot is dropped for it (#2843) — [onCompact] still never touches
     * [snapshotSender], so a transfer that is *progressing* finishes on the snapshot it started with.
     */
    private fun snapshotEnvelopeDiagnostic(peer: NodeId, reserved: Int, wireCap: Int): String =
        "sendSnapshotChunk($peer): REFUSED — the InstallSnapshot envelope costs $reserved bytes and the " +
            "transport publishes maxPayloadBytes=$wireCap, so no chunk can carry any state bytes at all. " +
            "$peer cannot be caught up until one of those moves: raise the transport's payload budget " +
            "above $reserved with room for a chunk, or shorten the NodeIds — the envelope is dominated by " +
            "the snapshot's ConfigPayload, which rides on every chunk. A snapshot cut during a membership " +
            "change carries a joint config (two ClusterConfigs, roughly twice the cost) and keeps it after " +
            "the change commits. Publishing a new snapshot cut past the change clears it, including for a " +
            "transfer to $peer already in flight on the older snapshot (#2720, #2843)."

    /**
     * Sends the next snapshot chunk to [peer], unless one is on its way there (#4893), and returns whether it
     * did. It resumes the in-flight transfer from the peer's acked offset, and loads the stored snapshot
     * fresh, from offset 0, only when no transfer is in flight. A rewind of the same snapshot is never initiated here — the follower drives that via its
     * `ReAdvertise(0)` ack; a refused transfer pinned below the stored snapshot restarts on it (#2843).
     * The load/slice/advance arithmetic lives in [snapshotSender]; the engine keeps the trace/send
     * side-effects.
     */
    private suspend fun sendSnapshotChunk(peer: NodeId): Boolean {
        // null = a chunk is on its way, nothing to send yet, or chunkBytes refused this transfer outright (#2720) — in which
        // case it has already emitted RaftMetric.SnapshotChunkEnvelopeOverBudget naming why.
        // `state.snapshotIndex` / `state.snapshotConfig` track the stored snapshot (set beside every
        // `saveSnapshot`, and at restore), so a refusal can be decided before the stored snapshot is
        // loaded — see SnapshotSender.nextChunk's "A refusal costs no load" — and a refused transfer
        // pinned to an older snapshot can give way to the stored one (#2843). `round` is captured once
        // and stamped on the frame below: the sender keys stale-ack detection on exactly this value.
        val round = readIndexTracker.round
        val chunk = snapshotSender.nextChunk(
            peer,
            storedIndex = state.snapshotIndex,
            storedConfig = state.snapshotConfig,
            round = round,
        ) ?: return false
        val start = chunk.offset.toInt()
        val end = start + chunk.data.size
        debug { "sendSnapshotChunk($peer): through=${chunk.meta.lastIncludedIndex} offset=$start..$end/${chunk.totalBytes} done=${chunk.done}" }
        emitTrace(
            RaftTraceEvent.InstallSnapshot(
                nextClock(), transport.selfId, peer, chunk.meta.lastIncludedIndex, chunk.offset, chunk.done,
            )
        )
        send(
            peer,
            RaftMessage.InstallSnapshot(
                term = state.currentTerm,
                lastIncludedIndex = chunk.meta.lastIncludedIndex,
                lastIncludedTerm = chunk.meta.lastIncludedTerm,
                offset = chunk.offset,
                data = chunk.data,
                done = chunk.done,
                config = chunk.meta.config,
                round = round,
                needs = chunk.meta.needs,
                ct = leadsAs().ct,
            )
        )
        return true
    }

    /** Leader: advance or finish a snapshot transfer in response to a follower's ack. */
    private suspend fun onInstallSnapshotResponse(from: NodeId, m: RaftMessage.InstallSnapshotResponse) {
        if (m.term > state.currentTerm) { stepDown(m.term, StepDownReason.HigherTermObserved); return }
        if (!leads || m.term != state.currentTerm) return
        if (!isReplicationTarget(from)) return
        recentVoterContacts += from                // reachability signal for CheckQuorum
        readIndexTracker.recordAck(from, m.echoedRound)   // credit ACK to the round it actually responded to (BLOCKER 1a)
        confirmFreshReads()                        // ReadIndex: snapshot ACKs count as freshness evidence
        if (office is Office.Caretaker && from in otherVoters) successors.hasOfItsSnapshot(from, m.nextOffset)
        when (val outcome = snapshotSender.onAck(from, m.nextOffset, m.echoedRound)) {
            SnapshotSender.AckOutcome.NoTransfer -> return
            SnapshotSender.AckOutcome.Stale -> {
                debug { "onInstallSnapshotResponse($from): STALE ack offset=${m.nextOffset} round=${m.echoedRound} answers an earlier chunk — ignored" }
            }
            is SnapshotSender.AckOutcome.Complete -> {            // fully received
                state.matchIndex[from] = maxOf(state.matchIndex[from] ?: 0L, outcome.lastIncludedIndex)
                debug { "onInstallSnapshotResponse($from): COMPLETE through=${outcome.lastIncludedIndex}, resume AppendEntries" }
                restartStream(from, outcome.lastIncludedIndex + 1L)   // resume normal replication
                tryAdvanceLeaderCommit()
            }
            SnapshotSender.AckOutcome.SendNext -> {
                debug { "onInstallSnapshotResponse($from): ack offset=${m.nextOffset}, send next chunk" }
                sendSnapshotChunk(from)                            // next chunk
            }
        }
    }

    /**
     * §5.4.1 / §5.3 frame-internal well-formedness of an [RaftMessage.InstallSnapshot] chunk's
     * snapshot metadata (issue #1868) — the sibling of [batchRefusal] on the snapshot lane.
     *
     * `lastIncludedIndex` / `lastIncludedTerm` were inspected by nothing. [batchRefusal] guards
     * [RaftMessage.AppendEntries] and nothing else, and [onMessage]'s term bound guards a frame's own
     * `term` and nothing else — so a single frame carrying the recipient's *own*
     * current term (honest enough to clear both the stale-term check and the §5.2 leader-authority
     * gate) reached [finalizeInstalledSnapshot] with arbitrary metadata:
     *
     * - `lastIncludedIndex <= currentCommitIndex` is false at `Long.MAX_VALUE - 1`, so the etcd-style
     *   restore guard (#1219 / #1220) does not fire.
     * - [RaftState.entryAt] is null there, so the Log Matching check falls to the **discard-whole**
     *   branch: `truncateFrom(0)` and `state.log.clear()`.
     * - `snapshotIndex`, `snapshotTerm`, `currentCommitIndex` and `_commitIndex` are then set from
     *   the frame — a fabricated commit index over an emptied log.
     *
     * [RaftState.lastLogTerm] falls back to `snapshotTerm` when the log is empty, so the victim's
     * [RaftState.lastLogPosition] becomes `(Long.MAX_VALUE, Long.MAX_VALUE - 1)`: the same §5.4.1
     * lexicographic domination (§5.4 / Figure 3.2) [batchRefusal] prevents on its own lane. The
     * victim then denies every vote and wins every election it enters while holding none of the
     * committed entries a legitimate leader must have.
     *
     * Checkable without trust or extra state, exactly as for a batch: a snapshot's `lastIncludedTerm`
     * is the term of a log entry the sender held, and a node's log never carries a term above its own
     * `currentTerm`, which is what the frame states as `term`. So `lastIncludedTerm <= term` — the
     * identical §5.3 argument [batchRefusal] makes about entry terms. The `MAX_PLAUSIBLE_TERM`
     * ceiling is folded into the same bound, and is enforced *here* rather than inherited — which is
     * what makes this check survive #1897 unchanged, since [onMessage] no longer bounds `term` against
     * that constant at all.
     *
     * **Both halves of the position are bounded, because §5.4.1 needs only one of them.**
     * [LogPosition] orders by `(term, index)` lexicographically and [isLogUpToDate] is
     * `candidate >= ours`, so tying on term and winning on index dominates just as surely as a huge
     * term does. Bounding `lastIncludedTerm` alone left the violation fully reachable via
     * `lastIncludedTerm == term` — a value this check must accept — with the attack moved into
     * `lastIncludedIndex`. Hence [MAX_PLAUSIBLE_INDEX] alongside the term bound.
     *
     * **What this does NOT establish.** A plausibility ceiling rules out the *implausible* range only.
     * Nothing in the frame distinguishes a forged in-range snapshot from a legitimate one sent by a
     * far-ahead leader — a snapshot exists precisely to jump a follower past its own log (§7), so
     * "far ahead" is not evidence of anything. Snapshot metadata is **unauthenticated**, and within
     * `0..MAX_PLAUSIBLE_INDEX` a Byzantine voter can still advance a follower's `snapshotIndex`,
     * `commitIndex` and compaction floor to a position it never reached, and wipe its log. That is
     * not fixable at this boundary; it needs authentication or a cross-frame invariant. See #1876.
     * The same frame's `config` is bounded here too since #2663, but only for *well-formedness* — see
     * [configPayloadRefusal]. Its **content** stays unauthenticated by decision: #1880 closed as
     * accepted-unauthenticated because a recipient cannot separate a forged config from an honest
     * arbitrarily-distant one, and the mechanism that would is #1907, not a better local check.
     * The reassembly buffer behind `done = false` is no longer unbounded — it is capped by
     * `RaftConfig.snapshotTotalCeiling` in [SnapshotReceiver] (#1881) — but that is a resource bound,
     * not a validity one, and it lives there rather than in this frame-shape check.
     *
     * **Disposition: drop the frame, don't ack it.** No honest leader can emit one —
     * [sendSnapshotChunk] copies [SnapshotMeta] from a snapshot it stored while at its own term — so
     * there is no honest sender to answer, and an [RaftMessage.InstallSnapshotResponse] would hand a
     * forger a free lever on the leader's [SnapshotSender] transfer state. Dropping mirrors
     * [batchRefusal] and the §5.2 leader-authority gate in [onMessage]. It is deliberately not a
     * `require`: this runs inside the engine's actor loop, whose `try`/`finally` has no `catch`, so a
     * throw would convert a malformed frame into permanent node death (#1818).
     *
     * Called before the term check, so a malformed frame never adopts its term or resets the
     * recipient's election timeout either.
     *
     * **Returns the gate that refused, or `null` to admit** (#2033). The three snapshot-lane guards —
     * this one's two bounds and [committedTermFloorRefusal] — all drop without an ack and without
     * touching state, so they are mutually indiscriminable by any state-effect or wire assertion; the
     * gate is the only thing that tells them apart. The `RefusalGate?` return is also what makes a
     * fourth bound added here unable to compile without naming itself.
     */
    private fun snapshotChunkRefusal(from: NodeId, m: RaftMessage.InstallSnapshot): RefusalGate? {
        if (m.lastIncludedIndex < 0L || m.lastIncludedIndex > MAX_PLAUSIBLE_INDEX) {
            debug {
                "onInstallSnapshot($from): DROP — lastIncludedIndex=${m.lastIncludedIndex} outside 0..$MAX_PLAUSIBLE_INDEX"
            }
            return RefusalGate.InstallSnapshotIndexOutOfRange
        }
        val termCeiling = minOf(m.term, MAX_PLAUSIBLE_TERM)
        if (m.lastIncludedTerm < 0L || m.lastIncludedTerm > termCeiling) {
            debug {
                "onInstallSnapshot($from): DROP — lastIncludedTerm=${m.lastIncludedTerm} outside 0..$termCeiling " +
                    "(term=${m.term}, MAX_PLAUSIBLE_TERM=$MAX_PLAUSIBLE_TERM; no snapshot may carry a term above the leader's)"
            }
            return RefusalGate.InstallSnapshotTermOutOfRange
        }
        // Every chunk carries the same `config` (sendSnapshotChunk copies it from the SnapshotMeta), so
        // checking it here — on every chunk, ahead of reassembly — refuses a poisoned transfer at its
        // first frame rather than at the last one, and cannot be evaded by poisoning only chunk n.
        return configPayloadRefusal(from, "onInstallSnapshot", m.config)
    }

    /**
     * §5.4 cross-check of an [RaftMessage.InstallSnapshot]'s `lastIncludedTerm` against **local
     * committed state** (issue #1910) — the tighter sibling of [snapshotChunkRefusal]'s
     * frame-internal bound.
     *
     * [snapshotChunkRefusal] admits any `lastIncludedTerm` in `0..min(term, MAX_PLAUSIBLE_TERM)`,
     * which is everything a *stale, replayed or forged* frame naming a real earlier term needs. There
     * is a tighter bound available from state the recipient already holds:
     *
     * > `lastIncludedTerm` must be at or above the term of our own entry at [RaftState.currentCommitIndex].
     *
     * **Soundness — the floor never rejects a legitimate snapshot.** Let `C` be our commit frontier.
     * The frame cleared the stale-term check, so the sender's term is at least ours, hence at least
     * the term in which we committed `C`; by Leader Completeness (§5.4 / Figure 3.2) the sender's log
     * therefore contains our committed entry at `C` with the same term. A snapshot covering an index
     * above `C` is a compaction of a prefix that includes `C`, and terms are non-decreasing along a
     * log, so its `lastIncludedTerm` is at or above `C`'s term.
     *
     * **The floor is the term at `currentCommitIndex`, NOT [RaftState.lastLogTerm].** Uncommitted
     * entries can legitimately be overwritten by a snapshot carrying a *lower* term — a node holding
     * an uncommitted term-7 entry can be caught up by a legitimate term-8 leader whose log has term 5
     * at that index — so keying to `lastLogTerm` would reject honest snapshots. [RaftState.entryAt]
     * returns null at `currentCommitIndex` exactly when `currentCommitIndex == snapshotIndex` (the
     * index is at or below the compaction floor), hence the [RaftState.snapshotTerm] fallback, which
     * is by definition the term at that index; `snapshotIndex <= currentCommitIndex` always holds —
     * [finalizeInstalledSnapshot] and [onCompact] raise commit to the snapshot boundary, restore
     * seeds it the same way — so there is no third case.
     *
     * **Gated on the snapshot advancing our frontier**, mirroring [onInstallSnapshot]'s
     * `lastIncludedIndex <= currentCommitIndex` guard. The soundness argument holds only above `C`:
     * an honest *behind-commit* snapshot (a delayed duplicate, §7's retransmission case) has its
     * boundary at an index at or below `C`, where the sender's term is legitimately *lower* than
     * `C`'s. Those frames are inert — [answerThatWeHaveIt] acks and ignores them (#1219/#1220)
     * — and must keep being acked rather than dropped, so they are exempted here rather than
     * laundered through a bound that does not apply to them.
     *
     * **Disposition: drop the frame, don't ack it**, as for [snapshotChunkRefusal] — no honest
     * leader can emit one, so there is no honest sender to answer, and a reply would hand a forger a
     * lever on the sender's [SnapshotSender] transfer state. Deliberately not a `require`: this runs
     * inside the engine's actor loop, whose `try`/`finally` has no `catch`, so a throw would convert a
     * remote frame into permanent node death (#1818).
     *
     * Called at chunk 0, *before* [SnapshotReceiver] reassembles a payload we would refuse anyway
     * (composing with the reassembly ceiling of #1881), and before [stepDown]/[resetElectionTimeout],
     * so a refused frame grants its sender no leader authority either. It is called *after* the
     * stale-term reply, though — a frame from a leader at a term below ours fails the soundness
     * argument's premise, and the right disposition for it is the §5.1 term reply that deposes the
     * stale sender, not a silent drop.
     *
     * **What this does NOT establish.** The floor stops a *low*-term forgery and a stale/replayed or
     * buggy sender. The §5.4.1 domination lever wants a *high* `lastIncludedTerm`, and the attacker
     * picks the term — so this is bounded hardening, not a fix for the Byzantine case (#1876/#1907).
     * The decisive check — "only the node I recognise as leader for this term may install a snapshot"
     * — was blocked on there being a trustworthy leader identity to check against. [leaderForTerm]
     * (#1906) is now that identity, and [onInstallSnapshot] enforces adopt-if-unset-else-must-match
     * against it, so a snapshot from a peer that is not this term's established leader is already
     * dropped. Promoting that from an adoption rule to a full authority check — refusing an install
     * while the term's leader is genuinely unknown — is #1910's deferred half and is not done here.
     */
    private fun committedTermFloorRefusal(from: NodeId, m: RaftMessage.InstallSnapshot): RefusalGate? {
        if (m.lastIncludedIndex <= state.currentCommitIndex) return null
        val floor = state.entryAt(state.currentCommitIndex)?.term ?: state.snapshotTerm
        if (m.lastIncludedTerm < floor) {
            debug {
                "onInstallSnapshot($from): DROP — lastIncludedTerm=${m.lastIncludedTerm} below our committed floor " +
                    "$floor (the term of our own entry at commitIndex=${state.currentCommitIndex}); no snapshot " +
                    "covering ${m.lastIncludedIndex} can predate an entry we have committed"
            }
            return RefusalGate.InstallSnapshotBelowCommittedTermFloor
        }
        return null
    }

    /** Every answer to a leader is made here or in the function below, so that each says whether this node is too old for its log. */
    private fun installSnapshotResponse(nextOffset: Long, echoedRound: Long = 0L) =
        RaftMessage.InstallSnapshotResponse(state.currentTerm, nextOffset, echoedRound)

    private fun appendEntriesResponse(
        success: Boolean,
        matchIndex: Long = 0L,
        conflictIndex: Long? = null,
        conflictTerm: Long? = null,
        echoedRound: Long,
    ) = RaftMessage.AppendEntriesResponse(state.currentTerm, success, matchIndex, conflictIndex, conflictTerm, echoedRound, tooOld = state.tooOld)

    /**
     * [from] leads this term. A caretaker is not shown to the app: it takes no proposals, so they wait here for the next leader, as they do without one.
     * [leaderForTerm] names it all the same.
     */
    private fun follow(from: NodeId, leadsAs: LeadsAs) {
        office = restingOffice(leader = from.takeIf { leadsAs == LeadsAs.Leader })
        if (leadsAs == LeadsAs.Leader) successors.forget()
        _groupWaitsForUpdate.value = leadsAs == LeadsAs.CaretakerOfAGroupThatWaits
    }

    /** Follower: reassemble chunks in order, then install the snapshot once the final chunk arrives. */
    private suspend fun onInstallSnapshot(from: NodeId, m: RaftMessage.InstallSnapshot) {
        val malformed = snapshotChunkRefusal(from, m)
        if (malformed != null) { refuseFrame(from, m, malformed); return }
        if (m.term < state.currentTerm) { send(from, installSnapshotResponse(0L)); return }
        val belowFloor = committedTermFloorRefusal(from, m)
        if (belowFloor != null) { refuseFrame(from, m, belowFloor); return }
        if (m.term > state.currentTerm) stepDown(m.term, StepDownReason.HigherTermObserved)
        demoteToFollowerOnLeaderContact()
        // #1906: the demotion above fires FIRST and unconditionally — a same-term leader-contact
        // reaching a node that still believes it is Leader must still tear that leadership down
        // (#1250) — but the sender does not thereby get to install itself as this term's leader. The
        // two concerns are separable and both are kept; see [adoptLeaderForTerm]. Placed before every
        // remaining side-effect so a refused frame also cannot cancel an in-flight pre-vote probe or
        // hold this node's election timer open.
        val forged = adoptLeaderForTerm(from, "onInstallSnapshot")
        if (forged != null) { refuseFrame(from, m, forged); return }
        preVoteTerm = null          // a live leader appeared — cancel any in-flight pre-vote probe
        // The leader is [from]: the peer that authored this frame, not a payload claim (#1912).
        follow(from, m.leadsAs)
        // §3.10 (#1243): a leader-authored message from the transfer target at a higher term is the
        // conclusive transfer-success signal — the target actually won its election.
        if (transfer.onLeaderElected(from, m.term)) {
            debug { "leadership transfer confirmed: ${from.value} is leader at term ${m.term}" }
        }
        resetElectionTimeout()
        armLeaderLease()

        val meta = SnapshotMeta(m.lastIncludedIndex, m.lastIncludedTerm, m.config, m.needs)
        if (m.lastIncludedIndex <= state.currentCommitIndex) {
            answerThatWeHaveIt(from, m, meta)
            return
        }
        when (val outcome = snapshotReceiver.onChunk(meta, m.offset, m.data, m.done)) {
            is SnapshotReceiver.ChunkOutcome.ReAdvertise -> {
                debug { "onInstallSnapshot($from): out-of-order offset=${m.offset} (have=${outcome.haveOffset}) → re-advertise, await resend" }
                send(from, installSnapshotResponse(outcome.haveOffset, echoedRound = m.round))
            }
            is SnapshotReceiver.ChunkOutcome.TooLarge -> {
                // The reassembly was discarded before the append, so we hold nothing: re-advertise 0,
                // exactly as the ReAdvertise arm does when the buffer is gone. Unlike a malformed frame
                // this IS answerable — an honest leader can legitimately have an oversized snapshot, and
                // the ack is what tells it to restart rather than keep feeding a buffer that is no longer
                // there. If its snapshot is genuinely above the ceiling the transfer will not converge;
                // that is the intended loud, configurable failure in place of an OOM (#1881) — and
                // `loud` is what reportSnapshotRejectedSizeCeiling makes true (#1926): before it, the
                // whole signal was one `debug` line, so an operator saw a follower that never caught
                // up with nothing naming the knob that would fix it.
                reportSnapshotRejectedSizeCeiling(from, meta, outcome)
                send(from, installSnapshotResponse(0L, echoedRound = m.round))
            }
            is SnapshotReceiver.ChunkOutcome.AwaitMore -> {
                debug { "onInstallSnapshot($from): chunk offset=${m.offset} accepted (have=${outcome.haveOffset}), await more" }
                send(from, installSnapshotResponse(outcome.haveOffset, echoedRound = m.round))
            }
            is SnapshotReceiver.ChunkOutcome.Complete -> finalizeInstalledSnapshot(from, m, outcome.meta, outcome.bytes)
        }
    }

    /**
     * Report a `snapshotTotalCeiling` rejection on the engine's two observable surfaces (#1926).
     *
     * The disposition is not this function's business — [onInstallSnapshot] has already discarded the
     * reassembly and is about to re-advertise `0`, and that is correct either way. What this adds is a
     * *name* for the resulting state, because the two things a rejection can mean look identical in the
     * frame and are told apart only by whether it keeps happening:
     *
     * - **Once** is the bound working. The sender picks `done`, so a peer can hold a follower in
     *   reassembly forever and grow the buffer until the process dies; the ceiling is what stops that
     *   (#1881), and a single rejection is not an operator's problem.
     * - **Repeatedly, for the same peer and the same [SnapshotMeta]**, is a misconfiguration. An honest
     *   leader whose snapshot genuinely exceeds this follower's ceiling restarts from `0`, refills to
     *   the ceiling, is discarded again, and the follower never catches up. Nothing recovers on its
     *   own and the remedy — raise `RaftConfig.snapshotTotalCeiling` — is not derivable from the
     *   symptom.
     *
     * So the `warn` fires on the repeat rather than the first occurrence, and is latched to once per
     * node; the [RaftMetric.SnapshotRejectedSizeCeiling] emit is unlatched, because a consumer samples
     * it as a level and "is this still happening?" is exactly the question that separates the two cases
     * above. See [snapshotSizeRejectionWarnLogged] for why the latch is not merely tidiness.
     *
     * Never throws: this is reached from the actor loop on a path a remote frame controls, so a
     * `require` here would convert one hostile frame into permanent node death (#1818).
     */
    private fun reportSnapshotRejectedSizeCeiling(
        from: NodeId,
        meta: SnapshotMeta,
        outcome: SnapshotReceiver.ChunkOutcome.TooLarge,
    ) {
        emitMetric(RaftMetric.SnapshotRejectedSizeCeiling(outcome.attemptedTotal, outcome.ceiling))
        val rejection = from to meta
        val repeat = rejection == lastSnapshotSizeRejection
        lastSnapshotSizeRejection = rejection
        // Latched to once per node — see snapshotSizeRejectionWarnLogged. The metric above is not latched.
        if (repeat && !snapshotSizeRejectionWarnLogged) {
            snapshotSizeRejectionWarnLogged = true
            logger.warn { "[raft:${transport.selfId}] ${snapshotCeilingDiagnostic(from, outcome)}" }
        } else {
            debug { snapshotCeilingDiagnostic(from, outcome) }
        }
    }

    /**
     * The operator-facing diagnostic for [reportSnapshotRejectedSizeCeiling].
     *
     * Built by a function rather than inlined so the `warn` and `debug` call sites share one text while
     * both stay lazy — neither builds the string unless its level is enabled. Mirrors
     * [ceilingDiagnostic].
     *
     * **Names both cases, and says which one needs an operator.** The `warn` fires only on the repeat,
     * but the text is shared with the `debug` a first occurrence gets, so it cannot assume the reader is
     * looking at a misconfiguration — a line that told every reader to raise the ceiling would send an
     * operator to reconfigure a node whose only event was the bound successfully containing a hostile
     * peer.
     */
    private fun snapshotCeilingDiagnostic(from: NodeId, outcome: SnapshotReceiver.ChunkOutcome.TooLarge): String =
        "onInstallSnapshot($from): DISCARD — reassembly would reach ${outcome.attemptedTotal} bytes, above " +
            "snapshotTotalCeiling=${outcome.ceiling} → discard and re-advertise 0. Repeats for the same peer " +
            "and snapshot position mean this follower cannot install that snapshot at all and will never " +
            "catch up: raise RaftConfig.snapshotTotalCeiling above the leader's snapshot size and restart " +
            "this node (the ceiling is read once, when the node is built). A single occurrence is instead " +
            "the bound containing a peer that would otherwise grow this buffer without limit, and needs no " +
            "action (#1881, #1926)."

    /**
     * A snapshot at or below our commit index is one we have, and to install it could only take state back: wipe the committed
     * suffix behind it (#1219), or set the state machine back (#1220). A delayed repeat of a chunk brings one (§7).
     *
     * So no chunk of it is collected, and the answer is the one to a heartbeat that matched. By Leader Completeness the
     * leader's log agrees with ours up to our commit index. An answer in bytes would have to say zero after an install, and
     * a leader that sends chunks without waiting would then send them all again (#4893).
     */
    private fun answerThatWeHaveIt(from: NodeId, m: RaftMessage.InstallSnapshot, meta: SnapshotMeta) {
        debug { "onInstallSnapshot($from): through=${m.lastIncludedIndex} is covered by commit=${state.currentCommitIndex} — not collected" }
        snapshotReceiver.forget(meta)
        send(from, appendEntriesResponse(true, m.lastIncludedIndex, echoedRound = m.round))
    }

    /** Persist + apply a fully-reassembled snapshot above our commit index, reset the log around it, and emit the install. */
    private suspend fun finalizeInstalledSnapshot(
        from: NodeId,
        m: RaftMessage.InstallSnapshot,
        meta: SnapshotMeta,
        bytes: ByteArray,
    ) {
        // `meta` is the SnapshotReceiver.Complete outcome's meta — identical to the per-chunk meta the
        // receiver reassembled under (made in [onInstallSnapshot]),
        // so we reuse it here instead of rebuilding it from `m`.
        storage.saveSnapshot(meta, bytes)
        // Keep the suffix only if our entry at the boundary matches the snapshot's term (Log Matching);
        // otherwise the whole local log is suspect — discard it and rebuild from the snapshot.
        if (state.entryAt(m.lastIncludedIndex)?.term == m.lastIncludedTerm) {
            storage.discardLogPrefix(m.lastIncludedIndex)
            state.discardThrough(m.lastIncludedIndex)
        } else {
            storage.truncateFrom(0L)
            state.clearLog()
        }
        state.snapshotIndex = m.lastIncludedIndex
        state.snapshotTerm = m.lastIncludedTerm
        state.snapshotNeeds = m.needs
        val readable = m.lastIncludedIndex <= state.lastReadable
        if (state.currentCommitIndex < m.lastIncludedIndex) {
            state.currentCommitIndex = m.lastIncludedIndex
            if (readable) _commitIndex.value = m.lastIncludedIndex
        }
        _compactionFloor.value = state.snapshotIndex
        // Adopt the snapshot's effective config as the recompute baseline, then recompute membershipState:
        // the config entries that produced this membershipState were compacted away on the leader, so the
        // snapshot is the only place the installer can learn them. A non-null joint payload resumes the
        // joint phase. Falls through to log-based or bootstrapConfig when the snapshot carries no config.
        state.snapshotConfig = m.config
        state.snapshotVotersSince = m.lastIncludedIndex
        recomputeMembership()
        reevaluateSelfRole()
        if (readable) _committed.emit(Committed.Install(Snapshot(m.lastIncludedIndex, bytes)))
        snapshotReceiver.reset()
        debug { "finalizeInstalledSnapshot($from): INSTALLED through=${m.lastIncludedIndex} term=${m.lastIncludedTerm} commit=${state.currentCommitIndex} logTail=${state.log.firstOrNull()?.index}..${state.log.lastOrNull()?.index} membershipState=${state.membershipState}" }
        emitTrace(RaftTraceEvent.InstallSnapshotAccepted(nextClock(), from, transport.selfId, m.lastIncludedIndex))
        send(from, installSnapshotResponse(bytes.size.toLong(), echoedRound = m.round))
    }

    /**
     * §5.3 frame-internal well-formedness of an [RaftMessage.AppendEntries] batch (issue #1832).
     *
     * The protocol implies `entries[i].index == prevLogIndex + 1 + i` — contiguous, ascending,
     * starting immediately after the probed position — and `entries[i].term <= term`, since no entry
     * may carry a term above the leader's own. Nothing enforced either. [RaftState.entryAt] returns
     * null for *any* index past the tail, so the append scan's `existing == null` branch appended
     * whatever index the sender supplied, at any distance from the real tail.
     *
     * Two consequences, one of them a safety violation:
     *
     * - **Contiguity.** [logEntryAt] computes its offset as `index - (snapshotIndex + 1)`, valid only
     *   because indices are monotonically increasing with no gaps. A log holding `[… 7, MAX-1]`
     *   breaks that, so subsequent lookups resolve the wrong slot or fall out of range.
     * - **Leader Completeness (§5.4 / Figure 3.2).** [RaftState.lastLogPosition] is built from the
     *   last entry and §5.4.1 compares `(term, index)` lexicographically, so an entry at
     *   `term = Long.MAX_VALUE` makes the victim unbeatable by any honest node. It then wins every
     *   election it enters while its log does *not* hold the committed entries a legitimate leader
     *   must — and committed entries can be overwritten.
     *
     * **Scope — the AppendEntries lane.** This check guards [RaftMessage.AppendEntries] and nothing
     * else, and [onMessage]'s term bound guards a frame's own `term` and nothing else. [RaftMessage.InstallSnapshot]'s `lastIncludedTerm` / `lastIncludedIndex` are seen by
     * neither and reach the same §5.4.1 domination (plus a wiped log) through a sibling frame; that
     * lane has its own [snapshotChunkRefusal] (issue #1868), which bounds **both** halves of the
     * position. Note this lane needs no index ceiling and that one does: here `entries[i].index` is
     * pinned to `prevLogIndex + 1 + i` and Log Matching pins `prevLogIndex` against the local log, so
     * a forger cannot leap the index, whereas the snapshot lane's analogous term check fails open.
     * Neither check makes the frames trustworthy — in-range metadata stays unauthenticated (#1876).
     *
     * Unlike the in-range `matchIndex` / `nextOffset` lies of #1818, this is checkable without trust
     * or extra state: the leader states `prevLogIndex` in the same message, so the batch's required
     * indices are fully determined by the frame itself.
     *
     * **Disposition: drop the frame, don't reply `success = false`.** An honest leader cannot emit
     * such a batch — [sendAppendEntries] slices a contiguous suffix via [logSliceFrom] and sets
     * `prevIndex = nextIndex - 1`, and log terms never exceed the leader's `currentTerm` — so there
     * is no honest sender to answer, and a rejection would hand a forger a free lever on the leader's
     * §5.3 backup. Dropping mirrors the §5.2 leader-authority gate in [onMessage]. Crucially it is
     * also *not* a `require`: this runs inside the engine's actor loop, whose `try`/`finally` has no
     * `catch`, so a throw would convert a malformed frame into permanent node death (#1818).
     *
     * Called before the term check, so a malformed frame never adopts its term either.
     *
     * **Returns the gate that refused, or `null` to admit** (#2033). The bounds are silent apart from a
     * `debug { }` and return before every side-effect, so the refusal's only other observable is an
     * absence — one that a §5.3 consistency-check rejection a screen later produces just as well.
     * #2031's receipt is concrete: delete the overflow clause and the frame is *processed and answered*
     * with `AppendEntriesRejected(conflictIndex = 8)`, never reaching the log, so a log-based assertion
     * there is blind rather than merely ambiguous. The `RefusalGate?` return is also what makes a
     * fourth bound added here unable to compile without naming itself.
     */
    /**
     * §6 well-formedness of a [ConfigPayload] **arriving over the wire**: every currently-active side
     * must name at least one voter (issue #2663). Shared by [batchRefusal] (an `AppendEntries` entry's
     * `config`) and [snapshotChunkRefusal] (an `InstallSnapshot`'s), which are the only two routes by
     * which a peer's config reaches [recomputeMembership].
     *
     * **It decides through [namesNoActiveVoters], the predicate the restore path uses (#2840).** It used
     * to spell the same test inline. That was harmless while a restore that failed it only fell back to
     * the bootstrap, but since #2838 a learner seed refuses to start on one. Whatever this gate admits
     * is written to storage, so the two must never disagree. Only the log line's `new`/`old` is worked
     * out here.
     *
     * **What an empty `new` costs.** The §5.2 leader-authority gate in [onMessage] is conditioned on
     * `membershipState.voters.isNotEmpty()` — a deliberate carve-out for the pre-bootstrap learner seed,
     * which must accept the leader's frames to catch up at all. That carve-out was reasoned about in the
     * arming direction only, and this is the reverse: a config that un-seats every voter puts an
     * *established* node back into the unarmed state, permanently, for every subsequent sender. What
     * follows is not the term inflation a spoof-only reading suggests — the log path does no `from`
     * validation, so an arbitrary non-voter's `AppendEntries` then truncates the victim's committed log
     * and replaces it, and installs itself as `_leader`. Reproduced in #2663.
     *
     * **What an empty `old` costs, which is different.** [MembershipState.Joint]'s `voters` is the
     * *union* of both sides, so an empty `old` leaves §5.2 armed. It takes out quorum instead:
     * [MembershipState.voterQuorumReached] and [MembershipState.committedIndex] take **independent**
     * majorities of each side, and a majority of the empty set is unreachable — `quorumSize(∅)` is 1
     * and nothing can be granted from it. One frame and the node commits nothing and wins no election,
     * for good. Both sides are bounded because either alone is sufficient damage.
     *
     * **Checkable without trust, and without local state.** This reads only the payload, which is what
     * separates it from the *content* check #1880 weighed and rejected — "is this config reachable from
     * what I last committed" cannot work, because a long-absent node must be catchable-up to an
     * arbitrarily distant config and the intermediate entries are exactly what compaction removed. That
     * issue closed as accepted-unauthenticated with the observation that **well-formedness is** locally
     * checkable here; this is that half. #1898's staleness relaxation is untouched: a node holding
     * `{A,B,X}` still adopts `{X,C,D}`. The residue is authorization, tracked under #1907.
     *
     * **No honest sender can emit one.** [onChangeMembership] refuses an empty target voter set, so
     * every in-tree `ConfigPayload` is built from a non-empty one; `old` is a settled `Simple` config
     * held by a *leader*, and a node whose voter set is empty can never win an election to become one
     * ([MembershipState.electionTargets] is empty and it cannot self-credit). The learner seed is a
     * `bootstrapConfig`, not a wire payload, which is why the predicate lives here and not in a
     * `ClusterConfig` `init` — a `require` there would make the seed unconstructible.
     *
     * **Disposition: drop the frame**, like every sibling validator, and for the same two reasons —
     * there is no honest sender to answer, and a `require` on the actor loop would convert one hostile
     * frame into permanent node death (#1818). Not a repair: a config is an identity, and clamping one
     * launders a forgery into the most favourable valid value (#1817).
     */
    private fun configPayloadRefusal(from: NodeId, rpc: String, config: ConfigPayload?): RefusalGate? {
        if (config == null || !namesNoActiveVoters(config)) return null
        // The decision is the line above, and it is the restore path's too. Which side was empty is
        // worked out only for the log, so it cannot disagree with the verdict: both empty reports `new`.
        val emptySide = if (config.new.voters.isEmpty()) "new" else "old"
        debug {
            "$rpc($from): DROP — the config payload's `$emptySide` side names no voters ($config); a " +
                "wire config may not leave an active side voterless (§5.2's gate is conditioned on a " +
                "non-empty voter set, and a joint majority of the empty set is unreachable)"
        }
        return RefusalGate.ConfigPayloadEmptyVoterSet
    }

    private fun batchRefusal(from: NodeId, m: RaftMessage.AppendEntries): RefusalGate? {
        // A negative probe index is nonsense, and one within `entries.size + 1` of Long.MAX_VALUE
        // would overflow the expected-index arithmetic below. Neither is reachable honestly.
        if (m.prevLogIndex < 0L || m.prevLogIndex > Long.MAX_VALUE - m.entries.size - 1L) {
            debug { "onAppendEntries($from): DROP — implausible prevLogIndex=${m.prevLogIndex} (entries=${m.entries.size})" }
            return RefusalGate.AppendEntriesPrevLogIndexOutOfRange
        }
        m.entries.forEachIndexed { i, entry ->
            val expected = m.prevLogIndex + 1L + i
            if (entry.index != expected) {
                debug { "onAppendEntries($from): DROP — non-contiguous batch: entries[$i].index=${entry.index} expected=$expected (prevLogIndex=${m.prevLogIndex}, size=${m.entries.size})" }
                return RefusalGate.AppendEntriesNonContiguousBatch
            }
            if (entry.term < 0L || entry.term > m.term) {
                debug { "onAppendEntries($from): DROP — entries[$i].term=${entry.term} outside 0..${m.term} (no entry may carry a term above the leader's)" }
                return RefusalGate.AppendEntriesEntryTermOutOfRange
            }
            configPayloadRefusal(from, "onAppendEntries", entry.config)?.let { return it }
        }
        return null
    }

    private suspend fun onAppendEntries(from: NodeId, m: RaftMessage.AppendEntries) {
        val malformed = batchRefusal(from, m)
        if (malformed != null) { refuseFrame(from, m, malformed); return }
        if (m.term < state.currentTerm) {
            // Echo round 0, NOT `m.round` (issue #1831). This reply pairs OUR current term with a
            // request from an older one, and `ReadIndexTracker.round` resets to 0 on every
            // `becomeLeader` — so a round carried by a delayed AppendEntries from an earlier
            // leadership can be arbitrarily larger than anything the current leadership has stamped.
            // Echoing it produces a response that passes the leader's `m.term == currentTerm` guard
            // and reaches `recordAck(from, <foreign round>)`, seating this voter in `resolve`'s fresh
            // set for every read for the rest of the term: a stale read served as linearizable
            // (§3.7), with no forgery — two honest nodes reach it on their own in the async model.
            //
            // A round is a NONCE, so the disposition is to attest to nothing rather than to clamp
            // `m.round` into the current round — clamping would launder a foreign round into the
            // most favourable valid one, which is exactly the #1817 mistake. 0 can never satisfy
            // `ackRound > read.sinceRound` (sinceRound >= 0), which is correct: a stale-term
            // rejection genuinely answers nothing in the current round. Reachability for CheckQuorum
            // is unaffected — that runs off `recentVoterContacts`, which this response still feeds.
            //
            // Matches the sibling InstallSnapshot stale-term rejection, which already replies with
            // the `echoedRound = 0L` default.
            send(from, appendEntriesResponse(false, echoedRound = 0L))
            return
        }
        if (m.term > state.currentTerm) stepDown(m.term, StepDownReason.HigherTermObserved)
        // higher term: already adopted it via stepDown above, continue processing in new term.
        // Same-term: normally a cheap role flip, but if we were somehow still Leader (Election Safety
        // violated), route through the relinquish path so timers/deferreds/dedup tear down (#1250).
        demoteToFollowerOnLeaderContact()
        // #1906: the demotion above fires FIRST and unconditionally (that is #1250's defense in
        // depth), but the sender does not thereby get to install itself as this term's leader — the
        // two concerns are separable and both are kept. Placed before every remaining side-effect so
        // a refused frame cannot cancel an in-flight pre-vote probe, hold this node's election timer
        // open, resolve a §3.10 transfer, or reach the log. See [adoptLeaderForTerm].
        val forged = adoptLeaderForTerm(from, "onAppendEntries")
        if (forged != null) { refuseFrame(from, m, forged); return }
        preVoteTerm = null          // a live leader appeared — cancel any in-flight pre-vote probe
        // The leader is [from]: the peer that authored this frame, not a payload claim (#1912).
        follow(from, m.leadsAs)
        // §3.10 (#1243): a leader-authored message from the transfer target at a higher term is the
        // conclusive transfer-success signal — the target actually won its election.
        if (transfer.onLeaderElected(from, m.term)) {
            debug { "leadership transfer confirmed: ${from.value} is leader at term ${m.term}" }
        }
        resetElectionTimeout()
        armLeaderLease()

        // Log consistency check.
        //
        // The boundary entry at [snapshotIndex] is not in [log] — it was folded into the snapshot —
        // so `entryAt(snapshotIndex)` is null. A normal AppendEntries that resumes right after an
        // install carries `prevLogIndex == snapshotIndex` (the leader supplies `prevLogTerm =
        // snapshotTerm`, see sendAppendEntries). Treating that null as a conflict rejects the resume,
        // the leader backs nextIndex below the floor and re-sends the snapshot, and the
        // install→reject→install loop spins with no delay — freezing virtual time in tests. The
        // snapshot prefix is committed and cluster-agreed, so any `prevLogIndex <= snapshotIndex`
        // already matches; only check entries strictly above the floor.
        if (m.prevLogIndex > state.snapshotIndex) {
            val prev = state.entryAt(m.prevLogIndex)
            if (prev == null || prev.term != m.prevLogTerm) {
                // §5.3 fast backup: report conflict info. Two distinct rejection causes need distinct
                // replies, or the leader can never make progress:
                val conflictTerm: Long?
                val resolvedConflictIndex: Long
                if (prev == null) {
                    // "Log too short" — prevLogIndex is beyond our lastLogIndex, so there is no
                    // conflicting *term* to skip, only a gap to close. Report no term and point the
                    // leader straight at our end (lastLogIndex + 1, snapshot-aware) so it backs
                    // nextIndex to exactly where we can begin appending.
                    //
                    // What this branch bears is §5.3 fast-backup EFFICIENCY: one rejection closes
                    // the whole gap. Synthesising a term from our last entry here would make the
                    // leader's `lastOfTerm(term)+1` land above the gap on every round.
                    //
                    // It is NOT the sole barrier against #1246's livelock, though it was filed as
                    // one and this comment used to claim it (#2067). `nextIndexAfterFailure` clamps
                    // to `1..currentNextIndex - 1` — #1829's *exclusive* ceiling — so the fixed
                    // point is forbidden on the leader side whatever we reply. Mutating this branch
                    // therefore makes the backup CRAWL one index per round, not livelock. Measured,
                    // not argued: `FastBackupEfficiencyTest` reddens on the one-round property and
                    // stays green on strict progress.
                    conflictTerm = null
                    resolvedConflictIndex = state.lastLogIndex + 1L
                } else {
                    // A real term conflict at an existing index: report our term there and the first
                    // index carrying it, so the leader skips the whole conflicting term in one step.
                    // `prev` is an element of `state.log` (returned by entryAt), so the scan always
                    // finds at least it — a missing match is an impossible state, so crash loudly
                    // rather than shipping a plausible-but-wrong index.
                    conflictTerm = prev.term
                    resolvedConflictIndex = state.log.first { it.term == prev.term }.index
                }
                debug { "onAppendEntries($from): REJECT prevLogIndex=${m.prevLogIndex} prevLogTerm=${m.prevLogTerm} (have=${prev?.term}) snapshotIndex=${state.snapshotIndex} → conflictIndex=$resolvedConflictIndex conflictTerm=$conflictTerm" }
                emitTrace(
                    RaftTraceEvent.AppendEntriesRejected(
                        clock = nextClock(),
                        from = from,
                        to = transport.selfId,
                        conflictIndex = resolvedConflictIndex,
                        conflictTerm = conflictTerm,
                    )
                )
                send(
                    from,
                    appendEntriesResponse(
                        success = false,
                        conflictIndex = resolvedConflictIndex,
                        conflictTerm = conflictTerm,
                        echoedRound = m.round,
                    )
                )
                return
            }
        }

        // Truncate conflicting entries and append new ones — Fig.2 rule 3, applied to EVERY entry in the
        // batch, not just the first (issue #1248). Scan the batch in index order for the first entry that
        // diverges from our log:
        //   • an entry at index <= snapshotIndex is in the committed, cluster-agreed snapshot prefix — it
        //     can never diverge, and appending it would break `logEntryAt`'s offset invariant (the live log
        //     must begin at snapshotIndex + 1). Skip it — the explicit contiguity guard flagged in #1248.
        //   • an entry whose index exists locally with the SAME term is an exact duplicate — a no-op. Do
        //     NOT truncate on a match, so an idempotent re-delivery never rolls the log back.
        //   • the first entry whose index exists locally with a DIFFERENT term is a conflict: delete it and
        //     every following entry (§6 rollback safety), then append this entry and the rest of the batch.
        //   • the first entry past our tail begins the new suffix: append it and the rest of the batch.
        //
        // The old code checked only `m.entries.first()` for a conflict and then appended any entry whose
        // index we lacked — silently keeping a LATER entry whose index existed locally with a different
        // term, and over-attesting. It was safe only because the first batch entry already sits at/above
        // the first divergence, so the per-entry scan lands on exactly the same truncate/append. That
        // premise used to rest on the leader shipping the whole suffix from `nextIndex`; since #2150 the
        // batch is TRUNCATED to fit the transport, and since #4833 it can begin behind an earlier one that is
        // still on its way. So it rests instead on the check of `prevLogIndex` above: a batch is refused unless
        // our log matches the leader's up to where it begins. This remains behaviour-preserving
        // hardening for every reachable input; it removes the standing proof-obligation either way.
        if (m.entries.isNotEmpty()) {
            var appendFrom = -1
            for ((i, entry) in m.entries.withIndex()) {
                if (entry.index <= state.snapshotIndex) continue        // committed snapshot prefix — no-op
                val existing = state.entryAt(entry.index)
                if (existing == null) { appendFrom = i; break }         // first index past our tail
                if (existing.term != entry.term) {                      // term conflict — truncate from here
                    storage.truncateFrom(entry.index)
                    state.truncateFrom(entry.index)
                    // Adopt-on-append: recompute membershipState after rollback so a truncated config entry
                    // is immediately uneffected (§6 rollback safety).
                    recomputeMembership()
                    appendFrom = i
                    break
                }
                // same index+term: exact duplicate — keep scanning (idempotent)
            }
            if (appendFrom >= 0) {
                // The batch suffix from the first divergence onward. Indices are ascending, so any entry
                // at index <= snapshotIndex can only precede `appendFrom`; the guard is a defensive no-op.
                val toAdd = m.entries.subList(appendFrom, m.entries.size).filter { it.index > state.snapshotIndex }
                if (toAdd.isNotEmpty()) {
                    state.append(toAdd)
                    storage.appendEntries(toAdd)
                    // Adopt-on-append: recompute membershipState after adding entries — a config entry
                    // in toAdd takes effect immediately on the follower.
                    recomputeMembership()
                }
            }
        }

        // Exact attestation + Fig.2 rule 5 (issues #1248/#1249). `lastNewIndex` is the index of the last
        // entry THIS AppendEntries covered (`prevLogIndex + entries.size`; == prevLogIndex for a heartbeat).
        // Both the follower-commit bound and the success reply's matchIndex are keyed to it — NOT to
        // `state.lastLogIndex`, which can exceed the just-verified prefix when a stale suffix survives beyond
        // the batch. Under full-suffix sends the two coincided, so keying to the batch was behaviour-
        // preserving and merely removed a proof-obligation. Since #2150 they routinely DIVERGE — a
        // truncated batch attests a prefix while the leader's commit runs far ahead of it — so this is now
        // the only reading that keeps a catching-up follower from committing entries it does not hold.
        val lastNewIndex = m.prevLogIndex + m.entries.size

        if (m.leaderCommit > state.currentCommitIndex) {
            // Commit only up to what this AE verified, and clamp forward-only (`maxOf(_, currentCommitIndex)`).
            // [advanceCommit] ends with `state.currentCommitIndex = newCommit` UNCONDITIONALLY, so a batch
            // whose `lastNewIndex` sits below our committed prefix would otherwise un-commit it — silently,
            // because advanceCommit's emit loop `(currentCommitIndex + 1)..newCommit` is empty when
            // `newCommit` is lower: nothing is re-emitted and `_commitIndex` is left stale.
            //
            // This is now LOAD-BEARING ON THE HONEST PATH, which it was not before #2150. While
            // [sendAppendEntries] shipped the entire suffix, every minted frame had `lastNewIndex ==
            // the leader's lastLogIndex` and a `leaderCommit` that never exceeded it, so
            // `leaderCommit <= lastNewIndex` held as a relation between two fields OF THE FRAME, fixed
            // at mint time — and the clamp, needing the opposite, bit only on a malformed or foreign
            // frame. [boundedBatch] breaks that relation deliberately: a truncated batch still carries
            // the leader's own commit index, which sits above where the batch ends on the FIRST frame of
            // every catch-up. Committing to `leaderCommit` there would commit entries the follower does
            // not hold. The comment this replaced predicted exactly that ("one [sendAppendEntries] change
            // from load-bearing: any entry-count or payload cap produces `leaderCommit > lastNewIndex`
            // immediately"). Pinned by `ForwardOnlyCommitClampTest` (#2024) and, on the honest path now,
            // by `AppendEntriesBatchBoundTest`.
            advanceCommit(minOf(m.leaderCommit, maxOf(lastNewIndex, state.currentCommitIndex)))
        }
        // Once for the whole message, with the log and the commit index both where it leaves them. See [recomputeMembership].
        reevaluateSelfRole()

        val acceptedMatchIndex = lastNewIndex
        debug { "onAppendEntries($from): ACCEPT prevLogIndex=${m.prevLogIndex} +${m.entries.size} entries → matchIndex=$acceptedMatchIndex commit=${state.currentCommitIndex}" }
        emitTrace(
            RaftTraceEvent.AppendEntriesAccepted(
                clock = nextClock(),
                from = from,
                to = transport.selfId,
                matchIndex = acceptedMatchIndex,
            )
        )
        send(from, appendEntriesResponse(true, acceptedMatchIndex, echoedRound = m.round))
    }

    /**
     * Whether a same-term replication response from [from] still concerns this leader (#3124). A
     * response from a peer outside the replication targets answers a request sent before the peer was
     * removed. Acting on it would re-create the per-peer state [prunePeerState] dropped, and a rejection
     * would even resume replication to a non-member. Nothing honest is lost by ignoring it: CheckQuorum
     * and read freshness count only voters, and adopt-on-append puts a new peer among the targets before
     * the first AppendEntries goes to it.
     *
     * Callers check it after their higher-term step-down, never before, so a removed peer's higher-term
     * response still forces the §5.1 step-down.
     */
    private fun isReplicationTarget(from: NodeId): Boolean {
        val target = from in otherMembers
        if (!target) debug { "response from ${from.value}, which is not a replication target — ignored (#3124)" }
        return target
    }

    private suspend fun onAppendEntriesResponse(from: NodeId, m: RaftMessage.AppendEntriesResponse) {
        // stale-term peer response: step down and discard
        if (m.term > state.currentTerm) { stepDown(m.term, StepDownReason.HigherTermObserved); return }
        if (!leads || m.term != state.currentTerm) return
        if (!isReplicationTarget(from)) return
        recentVoterContacts += from                 // reachability signal for CheckQuorum (success or failure)
        noteWhetherItCanTakeOver(from, m)
        readIndexTracker.recordAck(from, m.echoedRound)   // credit ACK to the round it actually responded to (BLOCKER 1a)
        confirmFreshReads()                         // ReadIndex: check if any pending reads can now be confirmed
        if (m.success) {
            // Clamp to lastLogIndex: a leader can never have replicated entries it doesn't hold, so a
            // real follower's match never exceeds lastLogIndex; the clamp only bites on a malformed/
            // foreign response, turning a downstream prevTerm-missing crash (#1175) into a benign no-op.
            val matched = m.matchIndex.coerceIn(0L, state.lastLogIndex)
            state.matchIndex[from] = maxOf(state.matchIndex[from] ?: 0L, matched)
            val lost = streamTo(from).accepted(matched, m.echoedRound)
            snapshotSender.reached(from, matched)
            tryAdvanceLeaderCommit()
            // The commit can finish a membership change that removed [from], and [prunePeerState] then
            // drops its matchIndex. A removed peer counts as not caught up (#4662).
            // §3.10 step 2: if a transfer is in flight and the target's log now fully matches ours
            // (matchIndex == lastLogIndex, not merely commitIndex), send TimeoutNow.
            if (transfer.isTargetCaughtUp(from, state.matchIndex[from] ?: 0L, state.lastLogIndex)) sendTimeoutNow(from)
            handOverIfItIsNext(from)
            // The commit may have ended this leadership, or this peer's membership.
            if (leads && isReplicationTarget(from)) sendWhatIsNext(from, lost)
        } else if (needsSnapshot(streamTo(from))) {
            // Where the peer's log ends says nothing new. It lacks the snapshot, and perhaps the chunk on its way too.
            if (snapshotSender.lost(from, m.echoedRound)) sendSnapshotChunk(from)
        } else {
            // §5.3 fast backup: jump nextIndex to reduce O(n) recovery to O(#terms)
            val nextIndex = streamTo(from).restartAfter(m, state.log)
            debug { "onAppendEntriesResponse($from): REJECTED → nextIndex=$nextIndex (null: from before the last restart)" }
            if (nextIndex != null) restartStream(from, nextIndex)
        }
    }

    /** A caretaker hears from each voter whether it can take over. While one that may be able to answers, the group does not wait for an update. */
    private fun noteWhetherItCanTakeOver(from: NodeId, m: RaftMessage.AppendEntriesResponse) {
        if (office !is Office.Caretaker || from !in otherVoters) return
        if (m.success && m.matchIndex >= state.lastLogIndex) successors.answered(from, m.tooOld)
        if (successors.mayTakeOver(from)) _groupWaitsForUpdate.value = false
    }

    /**
     * A caretaker hands over to [voter], which has just answered, if that one can take over and it is its turn. While a hand-over is on its way nobody else
     * is asked: two that stand at once would split the vote, this node could win again, and so on. It ends after an election timeout
     * ([onTransferTimeout]), and the next answer is the next chance, if [SuccessorSearch] does not wait longer than that.
     */
    private suspend fun handOverIfItIsNext(voter: NodeId) {
        if (office !is Office.Caretaker || transfer.inFlightTarget != null || voter !in otherVoters) return
        val upToDate = otherVoters.filterTo(mutableSetOf()) { (state.matchIndex[it] ?: 0L) >= state.lastLogIndex }
        if (voter !in upToDate || !successors.isNext(voter, upToDate, heardSince = recentVoterContacts)) return
        successors.handedOverTo(voter)
        handOver(voter, response = null)
    }

    /** After an answer from [peer], what now has room on the way to it, and not only at the next heartbeat. */
    private suspend fun sendWhatIsNext(peer: NodeId, lost: Boolean) {
        val stream = streamTo(peer)
        when {
            lost -> restartStream(peer, stream.nextIndex)
            // A peer whose next entry is compacted away waits for the heartbeat: a snapshot's own answers bring its chunks.
            !needsSnapshot(stream) -> sendEntries(peer)
        }
    }

    /**
     * ReadIndex: ask [readIndexTracker] which pending reads a fresh voter-quorum now confirms (the
     * round-slip and joint dual-majority freshness arithmetic — BLOCKER 1 and 2 — live in the tracker,
     * documented on [ReadIndexTracker]), then emit the trace and complete each read's deferred here.
     * Called after every AppendEntries/InstallSnapshot ACK is credited via [ReadIndexTracker.recordAck].
     */
    private suspend fun confirmFreshReads() {
        readIndexTracker.resolve(state.membershipState, transport.selfId).forEach {
            emitTrace(RaftTraceEvent.ReadIndexConfirmed(nextClock(), it.readIndex, state.currentTerm))
            it.deferred.complete(it.readIndex)
        }
    }

    /**
     * Leader: advance `commitIndex` to the highest index a voter quorum holds — subject to §5.4.2.
     *
     * The quorum half and the §5.4.2 half live in two different places, and the split is easy to
     * misread in the other direction:
     *
     * - [MembershipState.committedIndex] is **quorum arithmetic only** — Simple vs Joint, self-credit
     *   per voter set (§6.4.1). Its entire input is a `matchIndex` map, the leader's last index and
     *   its own id; it is handed no term and reads no log, and neither is anything it delegates to
     *   (`simpleCommittedIndex`, `majorityCommitIndex`). No term reaches that call path at all, so it
     *   cannot bound one — and never has.
     * - The `entry.term == state.currentTerm` conjunct below **is §5.4.2 in its entirety** (the
     *   Figure 8 commit restriction): an entry from an *earlier* term must never be committed by
     *   counting replicas, because a later leader can still overwrite it. Such an entry commits only
     *   by implication — once an entry from *this* term commits above it, Log Matching carries the
     *   whole prefix with it. That is what [appendNoOp] exists to provoke.
     *
     * So the conjunct is not a redundant re-check of a bound already applied upstream. Deleting it
     * removes Raft's Figure 8 protection outright, and it is invisible to any test that asserts a
     * commit eventually *happens* — the guard only ever *withholds* one, so dropping it strictly
     * enlarges the green set (the rest of this module stayed green under the deletion, #2021). The
     * withholding direction is pinned by `Figure8CommitRestrictionTest`.
     */
    private suspend fun tryAdvanceLeaderCommit() {
        val majorityIdx = state.membershipState.committedIndex(state.matchIndex, state.lastLogIndex, transport.selfId) ?: return
        val entry = state.entryAt(majorityIdx)
        if (entry != null && entry.term == state.currentTerm && majorityIdx > state.currentCommitIndex) {
            advanceCommit(majorityIdx)
        }
    }

    private suspend fun advanceCommit(newCommit: Long) {
        val oldCommit = state.currentCommitIndex
        // Capture only the LAST committed config entry in this advance window; side-effects run AFTER
        // the loop so currentCommitIndex is already bumped and entryAt is not racing a mutation.
        // Keeping only the last is safe even if a Joint and its trailing Simple(C_new) both commit in
        // one window: C_new is then already in the log, so onConfigCommitted's Joint branch would only
        // re-append an entry C_new identical to what already exists — skipping it is harmless, and we
        // run the Simple(C_new) side-effect (complete the deferred) directly. The removed-leader step-down
        // is not a config side-effect: it runs after them, below, from live state.
        var committedConfigEntry: LogEntry? = null
        for (idx in (state.currentCommitIndex + 1)..newCommit) {
            val entry = state.entryAt(idx) ?: continue
            if (entry.config != null) committedConfigEntry = entry
            if (idx <= state.lastReadable) giveToTheApp(entry)
            val matches = pending.filter { (i, _) -> i == idx }
            pending.removeAll(matches)
            matches.forEach { (_, d) -> d.complete(entry) }
        }
        state.currentCommitIndex = newCommit
        emitTrace(RaftTraceEvent.AdvanceCommitIndex(nextClock(), transport.selfId, oldCommit, newCommit))
        // ReadIndex leader-completeness gate: if the current-term no-op just committed, re-deliver
        // any readIndex() requests that were parked waiting for it.
        readIndexTracker.onNoOpCommitted(state.currentCommitIndex).forEach { it() }
        // Config-commit side effects AFTER commitIndex is bumped — safe to call appendConfigEntry.
        committedConfigEntry?.let {
            onConfigCommitted(it)
            reevaluateSelfRole()
        }
        // §4.2.2 / §6.4.1: a leader steps down once a configuration excluding it as a voter is committed. This
        // is the ONE step-down site for that condition (#3123). [onConfigCommitted] used to carry a second copy
        // keyed on the window's last config entry; this one reads the condition from live state, so a leader
        // outside the committed membership cannot persist by a route that bypasses the window's last entry. It
        // reads the committed configuration, never only the latest: §4.2.2 has the removed leader wait for
        // C_new to commit before it steps down. It runs after [onConfigCommitted], so a changeMembership caller
        // is completed before the leader relinquishes. Pinned by the self-removal tests
        // (`MembershipTest.removeLeader_stepsDownRemovedFromConfig_survivorsElect` and siblings).
        if (leads && !promotable) {
            debug { "advanceCommit: leader not promotable (removal committed) — stepping down (RemovedFromConfig)" }
            stepDownToFollower(StepDownReason.RemovedFromConfig)
        }
    }

    /** A committed [entry], in the order of the log. [advanceCommit] calls it for nothing that this build is too old for, see [RaftState.lastReadable]. */
    private suspend fun giveToTheApp(entry: LogEntry) {
        if (entry.config != null || entry.isNoOp) {
            // A config entry or a §5.4.2 no-op: withhold the payload, but mark the index so a folding consumer's
            // applied prefix can still cross it (#1718).
            _committed.emit(Committed.Internal(entry.index))
        } else {
            detectCollision(entry)
            emitProposeCommittedAndApplied(entry)
            _committed.emit(Committed.Entry(entry))
            // Best-effort leader cache: record on the leader only (a follower would accumulate
            // entries it never serves; the cache is leader-scoped and cleared on step-down). A leader that
            // serves has served for its whole term and can read all of its log, so every entry that commits comes by here (#4572).
            // A caretaker misses those that it cannot read, and answers nobody, see [Office].
            if (serves) dedupCache.record(entry.dedupKey, entry)
        }
        _commitIndex.value = entry.index
    }

    /**
     * §8 collision check on every committed application entry: a committed entry under [myClientId]
     * bearing a serial above the caller's floor and everything this node has issued reads as another
     * live writer sharing the identity. A **durable** id (caller-supplied) is an operational error, or
     * a stale floor, which this node cannot tell apart from one: throw [ClientIdCollisionException]
     * loud from the actor loop. An **auto** id silently re-mints (fresh suffix, reset serial +
     * detector) and logs a warning; the in-flight writes already committed are unaffected. A same-seed
     * restart reaching its own earlier key is how an auto id stops aliasing the last incarnation.
     */
    private fun detectCollision(entry: LogEntry) {
        if (!collisions.isForeign(entry.dedupKey)) return
        if (isDurableId) {
            throw ClientIdCollisionException(
                "another writer committed under durable clientId '${myClientId.value}' " +
                    "(foreign serial ${entry.dedupKey?.requestId} at index ${entry.index}, booted with " +
                    "issuedThrough $issuedFloor): two processes share one id, or the floor is stale",
            )
        }
        val old = myClientId
        myClientId = ClientId.auto(transport.selfId, raftConfig.random)
        heldClientIds.update { it + myClientId }
        serial = 0L
        collisions = CollisionDetector(myClientId, issuedThrough = 0L)
        logger.warn {
            "[raft:${transport.selfId}] clientId collision: auto id '${old.value}' seen with a foreign " +
                "serial ${entry.dedupKey?.requestId} — re-minted as '${myClientId.value}'"
        }
    }

    /**
     * Emit [RaftMetric.ProposeCommitted] then [RaftMetric.ProposeApplied] for [entry].
     * Both share the same elapsed time snapshot so the sequence is consistent. Logs at warn
     * when elapsed exceeds [RaftConfig.slowProposeThreshold], debug otherwise.
     * Removes the start-time entry from [proposeStartTimes].
     */
    private fun emitProposeCommittedAndApplied(entry: LogEntry) {
        val startMark = proposeStartTimes.remove(entry.index) ?: return
        val elapsed = startMark.elapsedNow()
        emitMetric(RaftMetric.ProposeCommitted(entry.index, elapsed))
        emitMetric(RaftMetric.ProposeApplied(entry.index, elapsed))
        if (elapsed >= raftConfig.slowProposeThreshold) {
            logger.warn { "[raft:${transport.selfId}] slow propose at index ${entry.index}: ${elapsed.inWholeMilliseconds}ms (threshold ${raftConfig.slowProposeThreshold.inWholeMilliseconds}ms)" }
        } else {
            logger.debug { "[raft:${transport.selfId}] propose at index ${entry.index} applied in ${elapsed.inWholeMilliseconds}ms" }
        }
    }

    /**
     * Snapshot the committed log for [committedFrom]. Runs in the actor, so [currentCommitIndex] and
     * [log] are read at a single consistent point in the commit stream — the caller has already
     * registered a live subscriber, so entries committed after this cut tail through that
     * subscription without a gap.
     *
     * Every committed index in the window is represented exactly once, classified by [asCommitted]:
     * an application entry replays as [Committed.Entry], an internal no-op/config entry as a
     * payload-free [Committed.Internal] marker. Replaying the marker rather than dropping the entry
     * is what lets a resuming consumer's applied prefix cross a withheld index (#1718) — and it is
     * why a config entry can no longer reach a consumer as a [Committed.Entry] it would try to
     * decode as an application command.
     *
     * When [fromIndex] falls at or below [snapshotIndex], loads the stored snapshot and
     * prepends a [Committed.Install] so the subscriber can reset its state machine.
     *
     * Of what lies past [RaftState.lastReadable] it hands out nothing, and the cut is still the whole commit index: an entry that the subscriber's
     * buffer holds from before a snapshot that this build cannot read has lost what came before it.
     */
    private suspend fun onCommitCut(c: EngineCommand.CommitCut) {
        val upTo = minOf(state.currentCommitIndex, state.lastReadable)
        val install = if (c.fromIndex <= state.snapshotIndex && state.snapshotIndex in 1L..upTo)
            storage.loadSnapshot()?.let { Snapshot(it.meta.lastIncludedIndex, it.state) } else null
        val from = maxOf(c.fromIndex, state.snapshotIndex + 1)
        val replay = logSliceFrom(state.log, state.snapshotIndex, from)
            .filter { it.index <= upTo }
            .map { it.asCommitted() }
        c.response.complete(CommitCutResult(replay, state.currentCommitIndex, install))
    }

    private suspend fun onCompact() {
        val s = snapshots.value ?: return
        if (s.throughIndex <= state.snapshotIndex || s.throughIndex > state.currentCommitIndex) return
        if (s.throughIndex > state.lastReadable) return     // the app was not given all of it
        val term = state.termAt(s.throughIndex) ?: return   // must be a live, committed entry
        // The membershipState the snapshot must carry is the config as of `throughIndex` — the highest-index
        // config entry at or below the cut, else the config the prior snapshot already recorded. It must
        // NOT be the live `membershipState`, which may reflect a later config entry between the cut and the
        // log tail (that would stamp the snapshot with a future config and corrupt an installer's view).
        val configAsOfCut = state.log.lastOrNull { it.config != null && it.index <= s.throughIndex }?.config
            ?: state.snapshotConfig
        val votersSince = configAsOfCut?.let { firstIndexThatNames(it.new.voters, upTo = s.throughIndex) } ?: 0L
        val needs = state.log.filter { it.index <= s.throughIndex }.maxOfOrNull { it.needs } ?: 0
        val meta = SnapshotMeta(s.throughIndex, term, configAsOfCut, maxOf(needs, state.snapshotNeeds))
        storage.saveSnapshot(meta, s.state)                                  // durable FIRST
        storage.discardLogPrefix(s.throughIndex)                             // then drop prefix
        state.discardThrough(s.throughIndex)
        state.snapshotIndex = s.throughIndex
        state.snapshotTerm = term
        // Retain the compacted config as the snapshot baseline so a subsequent recompute (or restart)
        // still resolves membershipState correctly once the config entry is gone from the live log.
        state.snapshotConfig = configAsOfCut
        state.snapshotNeeds = meta.needs
        state.snapshotVotersSince = votersSince
        _compactionFloor.value = state.snapshotIndex
        emitTrace(RaftTraceEvent.Compacted(nextClock(), transport.selfId, state.snapshotIndex, state.snapshotTerm))
    }

    // ── propose() ─────────────────────────────────────────────────────────────

    /**
     * Actor-loop entry for a **local** proposal: stamp this node's own [DedupKey] (auto-serial when
     * [requestId] is null, else the caller-pinned serial), record it as issued for collision detection,
     * then hand off to [onPropose] which appends-or-forwards with the stamped key. Stamping here (not in
     * [onPropose]) is deliberate: forwarded proposals reach [onPropose] via [onForward] carrying the
     * *originator's* key, which must NOT be re-stamped and must NOT count as a serial this node issued.
     */
    private suspend fun onLocalPropose(command: ByteArray, requestId: Long?, needs: Int, response: CompletableDeferred<LogEntry>) {
        if (state.tooOld) {
            response.completeExceptionally(LogNeedsUpdateException())
            return
        }
        val reqId = requestId ?: ++serial
        collisions.issued(reqId)
        onPropose(command, DedupKey(myClientId, reqId), needs, response)
    }

    private suspend fun onPropose(command: ByteArray, dedupKey: DedupKey?, needs: Int, response: CompletableDeferred<LogEntry>) {
        if (serves) {
            // §3.10: a transfer still rejects proposals while the target catches up.
            val transferInFlight = transfer.inFlightTarget
            if (transferInFlight != null) {
                response.completeExceptionally(NotLeaderException("leadership transfer in flight to ${transferInFlight.value}"))
                return
            }
            // Resolve a cache-resident commit before measuring today's append budget. Both local
            // pinned requests and forwards reach this actor-owned lookup; no new entry is needed.
            dedupCache.lookup(dedupKey)?.let { committed ->
                if (committed.command.contentEquals(command)) {
                    response.complete(committed)
                } else {
                    // A ForwardResponse carries only index/term; acknowledging different bytes
                    // would make the originator manufacture a commit receipt for those new bytes.
                    // onForward maps this type to ForwardOutcome.RequestIdConflict, so the forwarder
                    // throws the same type a leader-local caller sees.
                    response.completeExceptionally(
                        RequestIdConflictException("requestId ${committed.dedupKey?.requestId} reused with a different command"),
                    )
                }
                return
            }
        }
        // Cache misses must fit before append; non-leaders must fit before queueing/forwarding.
        // Measure around the originator's id, which is preserved in the appended entry.
        proposeRefusal(command, dedupKey?.clientId ?: clientIdProbe, needs)?.let { refusal ->
            response.completeExceptionally(refusal)
            return
        }
        if (!serves) {
            // Follower/Candidate/Learner: forward to the leader (Raft §8). Wait, cancellably,
            // if none is known yet. Cleanup of cancelled entries is handled on the actor loop:
            // EngineCommand.ReapCancelledForwards, which proposeWithRequestId enqueues on cancel.
            // Do NOT use invokeOnCompletion to mutate the forwarder maps — that runs on the
            // caller's thread and races the actor loop, which is the sole owner of the maps.
            when (val d = forwarder.forward(response, command, dedupKey, office.leader, transport.selfId, needs)) {
                is ProposalForwarder.ForwardDecision.SendToLeader ->
                    send(d.leaderId, RaftMessage.Forward(d.id, d.command, d.dedupKey, d.needs))
                ProposalForwarder.ForwardDecision.Queued -> Unit
            }
            return
        }
        val index = state.lastLogIndex + 1L
        val entry = LogEntry(index, state.currentTerm, command, dedupKey = dedupKey, needs = needs)
        state.append(entry)
        storage.appendEntries(listOf(entry))
        emitTrace(RaftTraceEvent.ClientRequest(nextClock(), transport.selfId, index, state.currentTerm))
        proposeStartTimes[index] = TimeSource.Monotonic.markNow()
        emitMetric(RaftMetric.ProposeAccepted(index, state.currentTerm))
        logger.debug { "[raft:${transport.selfId}] propose accepted at index $index term ${state.currentTerm}" }
        pending += index to response
        otherMembers.forEach { sendEntries(it) }
        // Single-voter: no peers will ACK — check for immediate commit (peerQuorum == 0).
        tryAdvanceLeaderCommit()
    }

    /**
     * A serial this node drew for itself can never be on disk before it is issued, so a durable id's
     * floor could not cover it. Measured with the auto serial resuming from the floor, and the caller
     * holding the highest serial any call had returned: the serial in flight at a crash either read
     * as a collision on catch-up, or was drawn again and the next command was acknowledged and then
     * dropped. A caller with no floor lost a command to a snapshot past its last entry, and mixing
     * the forms reused a serial with no crash at all. Refused here, before anything is drawn.
     */
    override suspend fun propose(command: ByteArray): LogEntry {
        if (isDurableId) {
            throw AutoSerialRefusedException(
                "propose(command) is refused under ClientIdentity.Durable ('${clientIdProbe.value}'): a serial the " +
                    "node draws cannot be persisted before it is issued. Commit a requestId as the new issuedThrough, " +
                    "then call propose(command, requestId), or use ClientIdentity.Auto.",
            )
        }
        return proposeWithRequestId(command, null)
    }

    override suspend fun propose(command: ByteArray, requestId: Long): LogEntry =
        proposeWithRequestId(command, requestId)

    /** [propose] for a command whose reader has to know [needs]. Nothing in this build writes one. Its tests do, in the part of a newer build. */
    internal suspend fun proposeNeeding(needs: Int, command: ByteArray): LogEntry {
        require(needs <= knows) { "this build reads up to $knows, and cannot write what needs $needs" }
        return proposeWithRequestId(command, requestId = null, needs)
    }

    override fun mayHaveProposed(entry: LogEntry): Boolean {
        val key = entry.dedupKey ?: return true
        return key.clientId in heldClientIds.value
    }

    /**
     * Refuse [command] if it cannot fit the transport's published payload budget (#2069) — **before**
     * it can enter the log.
     *
     * There is no un-propose. An over-budget command that reaches `state.log` rides out in an
     * `AppendEntries` that nothing chunks, is dropped at the transport ([SeamRaftTransport.sendTo]
     * must swallow `PayloadTooLarge`, since [send] invokes it unguarded and a throw would fail the
     * engine coroutine rather than one message), and is therefore never acked — so `nextIndex` never
     * advances and the leader retries that same frame forever. AppendEntries is prefix-ordered, so no
     * *later* entry can commit behind it either: one oversize command wedges the log permanently.
     *
     * Auto-serial calls preflight on the caller's coroutine so a refusal burns no serial. Pinned
     * requests enter the actor first: [onPropose] resolves a leader's cached committed result before
     * [proposeRefusal], and refuses cache misses before appending. On a non-leader the same actor
     * gate bounds the [RaftMessage.Forward] hop before queueing or sending it. A fitting forward
     * reaches [onPropose] on the leader through [onForward], where the leader's own budget applies
     * after cache lookup. A size refusal is returned as [ForwardOutcome.PayloadTooLarge] (#2155).
     *
     * **Why the budget is read per propose rather than snapshotted at construction.**
     * `Seam.maxPayloadBytes` is "a reading, not a lease": a mesh reports the minimum across its live
     * links, so a peer attaching over a tighter transport lowers it, and `RoutedRaftTransport`'s is a
     * `get()` over a moving value. A cached copy would refuse commands the fabric could carry and
     * admit ones it cannot.
     *
     * **Why [HEADER_BUDGET] is the floor and not the answer (#2156).** The command does not ride
     * alone: it is wrapped in the CBOR [RaftMessage.AppendEntries] envelope alongside `prevLogIndex` /
     * `prevLogTerm` / `leaderCommit` / `round`, plus the entry's own `index` / `term` / `dedupKey`.
     * A flat 256 B **cannot** cover that for every id this API admits: the envelope holds eight
     * `Long`s, each of which CBOR widens from one byte to nine as the log grows, so the headroom the
     * reserve leaves an id is not a constant, and the id itself is the consumer's. Measured
     * (`raftCbor`, every `Long` in the frame at the given value), the longest [ClientId] 256 B covers
     * is 125 characters on a fresh log, 93 at 1e9 entries, and 61 from about 4.3e9 on, where every
     * `Long` is already at its widest — up to [MAX_PLAUSIBLE_INDEX] / [MAX_PLAUSIBLE_TERM]. A
     * `ClientIdentity.Durable` id is whatever the consumer persists, and `ClientId.auto` is
     * `"auto:" + NodeId + "-" + 16 hex`, so it outgrows the reserve for any `NodeId` past 39
     * characters. (Before #2160's short frame tags took 55 B off the envelope, even the shortest
     * auto id did: 23 characters cost 268 B at the ceiling, where it now costs 217 B.)
     *
     * So this follows `SeamRoom.maxPayloadBytes`, which has the identical shape over a long `PeerId`:
     * **published conservatively, enforced exactly.** [HEADER_BUDGET] survives as the number a caller
     * may *rely* on — the reserve never drops below it, so no transport gets a more generous limit
     * than before — while the refusal is taken against [proposeEnvelopeBytes], measured around this
     * node's actual id. The reserve therefore stops being an assumption the bound rests on.
     *
     * **The measurement is deliberately conservative rather than exact, so that the published bound
     * is stable over the node's lifetime.** The entry's `index` and `term` do not exist yet — they
     * are assigned only when appending, and the auto-serial preflight runs outside the actor — so
     * [proposeEnvelopeBytes] charges the widest values the engine will admit. The reserve therefore
     * depends only on this node's [ClientId], and the limit is a constant a caller may read once.
     *
     * Measuring the *true* envelope instead — on the actor loop, where those values are known — would
     * be exact, and would make the limit **drift with log position**: `index` and `term` widen through
     * CBOR's size steps as the log grows, so a command accepted yesterday is refused today with
     * nothing about the payload having changed, which reads as a transport fault. That is the same
     * objection that rules out subtracting the actual `dedupKey` size — exactness destroys the single
     * readable number — reached from the other direction. Recorded as #2729, whose reopen trigger is a
     * fabric publishing a budget small enough that the over-reserve is material.
     *
     * The cost is ~70 B of over-reserve on a young log. That is **~0.1%** of a real fabric's budget,
     * which runs to tens of kilobytes; it looks large only against a deliberately tiny test budget
     * (`InstallSnapshotTest` uses 296 B so `chunkBytes` yields an observable chunk count). And it is
     * the safe direction, the same one [HEADER_BUDGET]'s own KDoc argues: a byte reserved and not
     * needed costs a byte of payload, one that falls short costs a silently dropped frame the sender
     * believed it had sized to fit. Pessimism fails safe and is diagnosable from the published bound;
     * drift fails open, then closed.
     *
     * **Why `coerceAtLeast(0)` and not `maxOf(1, …)`.** [chunkBytes] floors at 1 because a zero-byte
     * chunk would never terminate a transfer. Here `0` is the honest answer: a transport whose whole
     * budget is smaller than the envelope cannot carry *any* entry, and refusing every propose is
     * correct rather than a lie.
     *
     * **Why the cost is measured, and why [PayloadTooLarge.payloadBytes] is therefore not
     * `command.size`.** The bound compared `command.size` against the budget. That was wrong by up to a
     * factor of two before #2160, when `raftCbor` rendered a [ByteArray] as an array of integers and
     * every byte outside CBOR's one-byte range cost two; a command at exactly the old limit therefore
     * produced a frame the transport refused — the precise wedge this gate exists to prevent, reached
     * *through* the gate. **Byte-string framing narrowed the gap but did not close it**: a command now
     * costs its own length plus a 1/2/3/5-byte header, so `ByteArray(limit)` still encodes past `limit`
     * and a raw-counting gate still admits a frame the transport drops. The measurement stays; it is
     * now exact rather than a correction. The refusal names what the command will actually cost on the
     * wire — the number the budget is denominated in, and the only one a caller can compare against
     * it. The raw size is still recoverable by the caller: it is the array they passed.
     *
     * **What this does not bound.** The *aggregate*: N individually-legal entries can still sum past
     * the budget, which is [boundedBatch]'s job, not this one's. And it covers the **propose** lane
     * only: a membership change is measured by [configRefusal] instead (#2721). The snapshot lane
     * had the same exposure through a `ConfigPayload` this measurement cannot see, and now takes this
     * gate's shape for itself in [chunkBytes] / [snapshotChunkReserve] (#2720); note the reserve
     * differs there by the payload array's own header, for the reason [snapshotChunkReserve] gives.
     */
    private fun checkProposeFitsTransport(command: ByteArray, needs: Int) {
        proposeRefusal(command, clientIdProbe, needs)?.let { throw it }
    }

    /**
     * [checkProposeFitsTransport]'s measurement, **returned** rather than thrown: the refusal for
     * [command] carried in an entry stamped with [clientId], or `null` when it fits (or the transport
     * names no budget).
     *
     * The caller preflight passes this node's own [clientIdProbe]. [onPropose] passes the **originator's**
     * id, because that is the id the appended entry will carry: the leader appends a forward under
     * the proposer's [DedupKey] unchanged, so measuring the envelope around its own id would
     * under-reserve for every forwarder whose id is wider (#2155).
     */
    private fun proposeRefusal(command: ByteArray, clientId: ClientId, needs: Int): PayloadTooLarge? {
        val budget = transport.maxPayloadBytes ?: return null
        val reserved = maxOf(HEADER_BUDGET, proposeEnvelopeBytes(clientId, needs))
        val limit = (budget - reserved).coerceAtLeast(0)
        val wireBytes = raftCbor.encodeToByteArray(ByteArraySerializer(), command).size
        return if (wireBytes > limit) PayloadTooLarge(wireBytes, limit, reserved) else null
    }

    /**
     * What an [RaftMessage.AppendEntries] carrying one proposed entry costs *beyond* its command —
     * the quantity [checkProposeFitsTransport] holds back, **measured** around this node's own
     * [clientIdProbe] rather than assumed to be [HEADER_BUDGET] (#2156).
     *
     * **Why an empty command rather than the real one.** CBOR is definite-length and every enclosing
     * structure here is a map or an array whose header depends on element *count*, never on payload
     * *size*; the only size-dependent header in the frame is the command's own, which
     * [checkProposeFitsTransport] already measures separately. The overhead is therefore exactly
     * additive — `frame(command) == overhead + wireBytes(command)` — so the probe costs
     * `O(|clientId|)` instead of a second `O(payload)` encode. Pinned by
     * `ProposeEnvelopeReserveTest`, which measures both sides independently rather than trusting the
     * identity. Byte-string framing (#2160) does not disturb this: the command's header is still the
     * only size-dependent one, it just steps 1→2→3→5 instead of being a flat two.
     *
     * **What #2160 did to this quantity: its two halves pull differently, and both were measured.**
     * *Byte-string framing alone left it unchanged.* The result is a *difference* —
     * `frame(empty) − wire(empty)` — and that change moves both terms by the same one byte, since the
     * empty command inside the frame and the empty command encoded alone are the same value under the
     * same codec: 268 B either way for a 23-character [ClientId] at the plausibility ceiling. *The
     * short frame tags did move it*, by about 55 B — `AppendEntries`' tag went from its 58-byte
     * fully-qualified class name to `ae` — so the same id cost 213 B then. That is what moved the
     * id-length table in [checkProposeFitsTransport] (from 81 / 48 / 11 characters, as #2156
     * measured it, to 129 / 97 / 65 under the method stated there) and what put the shortest
     * `ClientId.auto` inside [HEADER_BUDGET]. (What a caretaker says took 4 B back since (#4572):
     * 217 B, and 125 / 93 / 61.) The ~70 B of over-reserve on a young log recorded in
     * #2729 carries over as it stands: it is the gap between this probe and a real young-log frame,
     * and both carry the same tag, so the tag cancels. What moved for the caller besides is the
     * limit itself, because `wireBytes(command)` fell from about twice the command to the command
     * plus a header: roughly twice the payload now fits the same budget.
     *
     * **Why the widest `Long`s.** `index` / `term` are assigned on the actor loop and do not exist at
     * this call site, and `round` moves on its own; charging [MAX_PLAUSIBLE_INDEX] /
     * [MAX_PLAUSIBLE_TERM] / [Long.MAX_VALUE] makes the result independent of when it is taken.
     * Reading the current values instead would be both a data race and unsound — a CBOR width step
     * between the read here and the append there is worth up to four bytes per field.
     *
     * **Why it says that a caretaker sends it.** An [Office.Caretaker] may have to copy the entry later, and what that says takes room. An entry that
     * filled an ordinary leader's message would never leave it.
     *
     * **Why it is recomputed per propose rather than cached.** The result is a pure function of
     * [clientIdProbe], which never changes, so a cache would be correct — but this runs on the
     * caller's coroutine, so the cache would be shared mutable state needing a lock to be worth
     * having. It encodes roughly 250 bytes, against a command the same call is already encoding in
     * full; the lock would cost more than the saving.
     *
     * [clientId] is the id the entry will carry: this node's [clientIdProbe] for a local propose, the
     * originator's for a forwarded one (see [proposeRefusal]).
     */
    private fun proposeEnvelopeBytes(clientId: ClientId, needs: Int): Int {
        val empty = ByteArray(0)
        val probe: RaftMessage = RaftMessage.AppendEntries(
            term = MAX_PLAUSIBLE_TERM,
            prevLogIndex = MAX_PLAUSIBLE_INDEX,
            prevLogTerm = MAX_PLAUSIBLE_TERM,
            entries = listOf(
                LogEntry(
                    index = MAX_PLAUSIBLE_INDEX,
                    term = MAX_PLAUSIBLE_TERM,
                    command = empty,
                    dedupKey = DedupKey(clientId, Long.MAX_VALUE),
                    needs = needs,
                ),
            ),
            leaderCommit = MAX_PLAUSIBLE_INDEX,
            round = Long.MAX_VALUE,
            ct = LeadsAs.CaretakerOfAGroupThatWaits.ct,
        )
        return raftCbor.encodeToByteArray(probe).size -
            raftCbor.encodeToByteArray(ByteArraySerializer(), empty).size
    }

    private suspend fun proposeWithRequestId(command: ByteArray, requestId: Long?, needs: Int = 0): LogEntry {
        // Auto-serial calls cannot be committed retries; keep their refusal before serial allocation.
        // Pinned requests must reach the actor so a leader can consult its committed-result cache.
        if (requestId == null) checkProposeFitsTransport(command, needs)
        val d = CompletableDeferred<LogEntry>()
        try {
            cmd.send(EngineCommand.Propose(command, requestId, needs, d))
        } catch (_: ClosedSendChannelException) {
            throw NotLeaderException("node is closed")
        }
        try {
            return d.await()
        } finally {
            // If this coroutine was cancelled before the deferred completed, mark the deferred
            // cancelled so the actor loop's flushWaitingForLeader sees isCompleted==true and
            // drops it rather than forwarding a cancelled request, then ask the actor to release
            // whatever it still holds for it, since a forward already sent is never flushed (#3054).
            // This is the only mutation of d that touches the caller's thread; all other map/state
            // mutations stay on the actor. Losing the race to the actor costs one empty sweep:
            // cancel() on a completed deferred is a harmless no-op. The channel is unlimited, so
            // trySend fails only once it is closed, and teardown's failAll then releases everything.
            if (!d.isCompleted) {
                d.cancel()
                cmd.trySend(EngineCommand.ReapCancelledForwards)
            }
        }
    }

    override suspend fun readIndex(): Long {
        val d = CompletableDeferred<Long>()
        try {
            cmd.send(EngineCommand.RequestReadIndex(d))
        } catch (_: ClosedSendChannelException) {
            throw NotLeaderException("node is closed")
        }
        return d.await()
    }

    /**
     * Which peers the leader-side per-peer state is keyed by, read on the actor (#3124). Lets an
     * engine-level test pin that [prunePeerState] runs; nothing in production calls it.
     */
    internal suspend fun inspectPeerState(): PeerStateKeys {
        val d = CompletableDeferred<PeerStateKeys>()
        try {
            cmd.send(EngineCommand.InspectPeerState(d))
        } catch (_: ClosedSendChannelException) {
            throw NotLeaderException("node is closed")
        }
        return d.await()
    }

    private fun peerStateKeys(): PeerStateKeys = PeerStateKeys(
        nextIndex = state.streams.keys.toSet(),
        matchIndex = state.matchIndex.keys.toSet(),
        snapshotPeers = snapshotSender.trackedPeers(),
        readAckPeers = readIndexTracker.ackedPeers(),
    )

    // ── Membership ────────────────────────────────────────────────────────────

    /**
     * Recompute [membershipState] from the current log + [snapshotConfig] + [bootstrapConfig].
     *
     * Resolution order: highest-index config entry in the live log, else snapshot config, else
     * Simple(bootstrapConfig). This is a deterministic function of (log, snapshot, bootstrap),
     * plus a [RaftTraceEvent.ConfigChange] trace event on genuine transitions. The adopt-on-append and rollback model means there is no separate undo path;
     * truncation simply removes entries and recomputing this function produces the correct
     * rolled-back config automatically.
     *
     * Called after every append, truncate, and snapshot install so the engine always operates under
     * the config justified by its current log state. Emits [RaftTraceEvent.ConfigChange] on both
     * the leader (via [appendConfigEntry]) and followers (via [onAppendEntries]), covering rollback
     * on truncate as well.
     *
     * **It leaves this node's role alone.** The role depends on the commit index too ([restingOffice]), so a caller looks at it with
     * [reevaluateSelfRole] once both have moved. In between, a former voter that gets a whole log at once would be a follower
     * for a moment, though the log makes it a learner.
     */
    private suspend fun recomputeMembership() {
        val prior = state.membershipState
        val configEntry = state.log.lastOrNull { it.config != null }
        val logConfig = configEntry?.config
        val resolved = logConfig ?: state.snapshotConfig
        val newMembership = when {
            resolved == null           -> MembershipState.Simple(bootstrapConfig)
            resolved.old != null       -> MembershipState.Joint(resolved.old, resolved.new)
            else                       -> MembershipState.Simple(resolved.new)
        }
        val branch = when {
            configEntry != null    -> "log[${configEntry.index}]"
            state.snapshotConfig != null -> "snapshot"
            else                   -> "bootstrap"
        }
        val changed = newMembership != prior
        state.membershipState = newMembership
        if (changed) {
            prunePeerState()
            _membership.value = newMembership.effectiveConfig
            debug { "recomputeMembership: $prior → $newMembership (source=$branch)" }
            // `old` is the prior effective config — on the first ever change that is the
            // bootstrap config, which is more informative than null.
            val configIndex = configEntry?.index ?: if (state.snapshotConfig != null) state.snapshotIndex else state.lastLogIndex
            emitTrace(
                RaftTraceEvent.ConfigChange(
                    nextClock(), transport.selfId, configIndex, prior.effectiveConfig, newMembership.effectiveConfig,
                ),
            )
        }
    }

    /**
     * Forget the leader-side state of every peer outside the replication targets of the config just
     * adopted (#3124): its indices, its in-flight snapshot transfer, its read-freshness evidence. A
     * Joint's targets are both sides, so nobody still voting on either side loses anything.
     *
     * It runs on every change, committed or not, and in every role. Each value it drops is volatile
     * leader state with a safe initial value, so a peer that comes back is rebuilt as if it were new.
     * On a leader its own config entries never roll back (Leader Append-Only, §5.3). A rollback only
     * happens on a follower, where these maps are dead state that [becomeLeader] rebuilds anyway.
     * Pruning only once the entry commits would buy no safety, and would keep the leak open for the
     * whole window.
     */
    private fun prunePeerState() {
        val targets = otherMembers
        state.retainPeerIndices(targets)
        snapshotSender.retain(targets)
        readIndexTracker.retain(targets)
    }

    /**
     * Re-evaluate this node's resting role, once the log and the commit index have both moved.
     *
     * A previously-learner node whose new config makes it a voter should leave [Office.Learner]
     * and become election-eligible. A voter node whose new config makes it a learner should enter
     * [Office.Learner] once it knows that config to be committed, see [restingOffice]. Only adjusts the follower/learner
     * resting role — does not disturb an active [Office.Candidate] or [Office.Leader].
     */
    private fun reevaluateSelfRole() {
        val current = office
        if (leads || current is Office.Candidate) return
        val desired = restingOffice()
        if (current != desired) {
            debug { "reevaluateSelfRole: $current → $desired" }
            office = desired
            if (desired is Office.Learner) {
                // Learners do not stand for election.
                electionJob?.cancel()
                electionJob = null
            } else {
                // Promoted INTO a voting role (Learner → Follower). Arm the election timer now — a
                // freshly-promoted voter that never hears from a leader must be able to start an
                // election, rather than staying passive until the next inbound AppendEntries.
                debug { "reevaluateSelfRole: promoted to voter — arming election timer" }
                resetElectionTimeout()
            }
        }
    }

    /**
     * Append a config log entry to the leader's log (adopt-on-append), replicate it, and
     * try to advance commit. This is `onPropose` specialized for internal config entries:
     * it does NOT touch [pending]/[_committed]/[proposeStartTimes].
     *
     * Called by [onChangeMembership] (learner-set-only Simple entry) and by [onConfigCommitted]
     * (the C_new Simple entry that finalises a Joint after it commits).
     */
    private suspend fun appendConfigEntry(payload: ConfigPayload) {
        val index = state.lastLogIndex + 1L
        val entry = LogEntry(index, state.currentTerm, byteArrayOf(), config = payload)
        state.append(entry)
        storage.appendEntries(listOf(entry))
        // recomputeMembership() emits the ConfigChange trace event (unified leader+follower path),
        // so we do not emit it here — doing so would double-emit on the leader.
        recomputeMembership()
        debug { "appendConfigEntry: index=$index payload=$payload membershipState=${state.membershipState}" }
        state.membershipState.replicationTargets(transport.selfId).forEach { sendEntries(it) }
        tryAdvanceLeaderCommit()
    }

    /**
     * The index from which on the log, read [upTo] an entry, says that [voters] are the voters. A node that holds the log up to
     * here knows the present ones, this leader among them, and refuses it no more. A log that is read in pieces can end at an
     * older set before.
     *
     * A change of the learners alone does not move it, and neither does a snapshot. So learners that come and go keep nobody
     * from catching up, and nor does a leader that compacts as it goes. At least 1: a node that has accepted nothing knows only
     * what it was started with.
     */
    private fun firstIndexThatNames(voters: Set<NodeId>, upTo: Long = Long.MAX_VALUE): Long {
        fun ConfigPayload.says() = old == null && new.voters == voters
        var from = 1L
        for (entry in state.log.asReversed()) {
            if (entry.index > upTo) continue
            val config = entry.config ?: continue
            if (!config.says()) return from
            from = entry.index
        }
        return if (state.snapshotConfig?.says() == true) maxOf(1L, state.snapshotVotersSince) else from
    }

    /**
     * Who has to catch up before this leader can let [target] vote in the place of [present]. Every new voter does, since it counts
     * against the majority at once. A voter that stays one does if the new voters have no majority without it: it can have been
     * away for so long that everybody it knows has gone. Otherwise it is not asked, or nobody could remove a dead one.
     *
     * Every matchIndex is from this term ([RaftState.resetPeerIndices]), and only an accepted append or a whole snapshot moves it.
     */
    private fun behindFor(target: Set<NodeId>, present: Set<NodeId>): Set<NodeId> {
        if (target == present) return emptySet()
        val from = firstIndexThatNames(present)
        val behind = target.filterTo(mutableSetOf()) { it != transport.selfId && (state.matchIndex[it] ?: 0L) < from }
        val caughtUp = target.size - behind.size
        return if (caughtUp * 2 > target.size) behind - present else behind
    }

    /**
     * Leader: validate and initiate a membershipState change request from [changeMembership].
     *
     * A learner-set-only change (voter set unchanged) appends a single `Simple(target)` entry — no
     * quorum shift, so no joint phase. A voter-set change appends a `Joint(old, new)` entry and
     * transitions through §6 joint consensus: dual majorities for commit/election until C_new commits,
     * at which point [onConfigCommitted] appends `Simple(new)` and completes the change. Rejected when
     * not leader, when a change is already in progress, when the target voter set is empty, when a new
     * voter does not yet hold the present voter set or too few of the new voters do (#4906), or when the config entry cannot fit the
     * transport ([configRefusal]).
     */
    private suspend fun onChangeMembership(target: ClusterConfig, deferred: CompletableDeferred<ClusterConfig>) {
        if (!serves) {
            debug { "onChangeMembership: rejected — not leader (office=$office)" }
            deferred.completeExceptionally(NotLeaderException())
            return
        }
        // §3.10 step 1: while a leadership transfer is in flight, reject new requests — a membership
        // change is a new request, exactly like a proposal (mirrors the onPropose gate). Appending a
        // config entry mid-transfer would move the lastLogIndex goalpost the target is chasing.
        val transferInFlight = transfer.inFlightTarget
        if (transferInFlight != null) {
            debug { "onChangeMembership: rejected — leadership transfer in flight to ${transferInFlight.value}" }
            deferred.completeExceptionally(NotLeaderException("leadership transfer in flight to ${transferInFlight.value}"))
            return
        }
        if (pendingConfigChange != null) {
            debug { "onChangeMembership: rejected — change already in progress" }
            deferred.completeExceptionally(MembershipChangeInProgressException(MembershipRefusal.PendingLocalChange))
            return
        }
        // One-change-at-a-time, log-grounded: reject while the last config entry is still UNCOMMITTED —
        // a superset of the in-memory `pendingConfigChange` guard above that also covers the
        // inherited-config paths where `pendingConfigChange` is null (no local caller): the Simple(C_new)
        // appended by `finalizeInheritedCommittedJoint` on election, and by `onConfigCommitted` when a
        // leader inherits an in-flight Joint. Adopt-on-append flips `membershipState` to Simple the instant
        // that entry is appended, so without this guard a change arriving in the window before it commits
        // passes BOTH the settled-Simple and `pendingConfigChange` checks, appends a Joint above the
        // uncommitted Simple, and can hand the new caller the wrong committed config. The normal path is
        // unaffected: a genuine in-flight Joint's entry is already > commitIndex (rejected identically to
        // today), and a fully-settled config's last config entry is <= commitIndex (a new change is allowed).
        val lastConfigIndex = state.log.lastOrNull { it.config != null }?.index ?: -1L
        if (lastConfigIndex > state.currentCommitIndex) {
            debug { "onChangeMembership: rejected — last config entry (index=$lastConfigIndex) not yet committed (commit=${state.currentCommitIndex})" }
            deferred.completeExceptionally(MembershipChangeInProgressException(MembershipRefusal.UncommittedConfigEntry))
            return
        }
        if (target.voters.isEmpty()) {
            debug { "onChangeMembership: rejected — target voters is empty" }
            deferred.completeExceptionally(IllegalArgumentException("target voter set must not be empty"))
            return
        }
        // A change may only start from a settled Simple config. An in-flight — or orphaned, after a
        // leader crash mid-transition — Joint config means a §6 transition is still converging; reject
        // until C_new commits. This also makes the `current.config` read below total.
        val current = state.membershipState
        if (current !is MembershipState.Simple) {
            debug { "onChangeMembership: rejected — joint transition in progress ($current)" }
            deferred.completeExceptionally(MembershipChangeInProgressException(MembershipRefusal.UnsettledJointConfig))
            return
        }
        // Voter-set change → §6 joint consensus. Append Joint(old=current, new=target); on its
        // commit, onConfigCommitted appends Simple(C_new) and the transition completes when that
        // entry commits. Commit and election require dual majorities throughout the joint phase.
        // Learner-set-only change: append a Simple(target) entry, no joint phase needed.
        val old = current.config.takeIf { target.voters != it.voters }
        val payload = ConfigPayload(old = old, new = target)
        val tooLarge = configRefusal(payload)
        if (tooLarge != null) {
            debug { "onChangeMembership: rejected — config entry over budget (${tooLarge.message})" }
            deferred.completeExceptionally(tooLarge)
            return
        }
        val behind = behindFor(target.voters, current.config.voters)
        if (behind.isNotEmpty()) {
            debug { "onChangeMembership: rejected — not caught up in term ${state.currentTerm}: $behind" }
            deferred.completeExceptionally(VoterNotCaughtUpException(behind))
            return
        }
        pendingConfigChange = deferred
        debug { "onChangeMembership: accepted — $target, joint=${old != null} (old=${current.config})" }
        appendConfigEntry(payload)
    }

    /**
     * The refusal for a membership change that starts by appending [payload], or `null` when it fits
     * (or the transport names no budget) — [proposeRefusal]'s counterpart for a config entry (#2721).
     *
     * This is the last point at which the caller can be told. Once appended, an entry no frame can
     * carry is dropped at the transport on every heartbeat, and everything behind it in the log
     * waits with it.
     *
     * **One measurement covers the whole change.** [payload] is its largest entry: a joint change
     * closes with `Simple(new)`, which is this payload without its `old`.
     *
     * **The frame is measured whole, at the widest values the engine admits**, for the reason
     * [proposeEnvelopeBytes] gives: the entry is re-sent for as long as any follower lacks it, under
     * terms and indices that only grow. [HEADER_BUDGET] is not a floor here, because no caller was
     * ever promised a config limit, and flooring would refuse changes that fit.
     *
     * It reads this node's budget now. A budget that shrinks later, or a new leader with a tighter
     * one, can still meet an entry it cannot carry; that residue is [boundedBatch]'s.
     */
    private fun configRefusal(payload: ConfigPayload): PayloadTooLarge? {
        val budget = transport.maxPayloadBytes ?: return null
        val widest: RaftMessage = RaftMessage.AppendEntries(
            term = MAX_PLAUSIBLE_TERM,
            prevLogIndex = MAX_PLAUSIBLE_INDEX,
            prevLogTerm = MAX_PLAUSIBLE_TERM,
            entries = listOf(LogEntry(MAX_PLAUSIBLE_INDEX, MAX_PLAUSIBLE_TERM, byteArrayOf(), config = payload)),
            leaderCommit = MAX_PLAUSIBLE_INDEX,
            round = Long.MAX_VALUE,
            ct = LeadsAs.CaretakerOfAGroupThatWaits.ct,
        )
        val frameBytes = raftCbor.encodeToByteArray(widest).size
        if (frameBytes <= budget) return null
        val payloadBytes = raftCbor.encodeToByteArray(payload).size
        val reserved = frameBytes - payloadBytes
        return PayloadTooLarge(payloadBytes, (budget - reserved).coerceAtLeast(0), reserved)
    }

    /**
     * Called by [advanceCommit] after a config entry commits.
     *
     * Joint committed (`payload.old != null`): the C_{old,new} transition is now durable under both
     * majorities — the leader appends `Simple(new)` to drive the cluster onto C_new alone, and nobody
     * else does (#4654). The deferred is NOT completed yet; it completes when that `Simple(new)` entry commits (the branch below).
     *
     * Simple committed: the transition is complete — this branch only wakes the [changeMembership]
     * caller. A leader that is not a voter in C_new (removed-leader / leader-replace, §6.4.1) is stepped
     * down afterwards by [advanceCommit], from live state, once C_new is durable (#3123).
     *
     * While the office is being handed over, the leader writes nothing, `Simple(new)` included. The target would lack that entry, and lose.
     * Whoever leads next finishes the change, or this node does once the hand-over has failed: [writeAgain].
     */
    private suspend fun onConfigCommitted(entry: LogEntry) {
        val payload = entry.config ?: return
        debug { "onConfigCommitted: entry.index=${entry.index} payload=$payload" }
        if (payload.old != null) {
            // Finishing the transition is the LEADER's job, so a follower only notes the commit (#4654). A
            // follower can get here with the Joint still last in its log: [boundedBatch] cuts a batch to
            // the transport's budget, so one can end at the Joint while its `leaderCommit` already covers
            // it. The leader may hold a client's command in the next slot. An entry minted here would share
            // that command's index and term, so log matching (§5.3) could not tell them apart, and this
            // node would commit it. `FollowerJointCommitTest` pins this line.
            //
            // The transition is still finished if that leader is lost. The next one either wins already
            // knowing the Joint is committed, and [finalizeInheritedCommittedJoint] appends C_new, or
            // commits the Joint under its own no-op and comes through here as leader.
            //
            // `membershipState` reflects the last config entry in the log, so `is Joint` says no
            // Simple(C_new) follows yet. No leader is known to reach the false branch: it appends C_new in
            // the same step that commits the Joint, and a new leader's no-op commits an inherited pair in
            // one window, of which [advanceCommit] passes on only the last. It stays because a second C_new
            // would be wrong whoever wrote it.
            when {
                !leads ->
                    debug { "onConfigCommitted: Joint committed — C_new is the leader's to append (office=$office)" }
                transfer.inFlightTarget != null ->
                    debug { "onConfigCommitted: Joint committed — C_new waits for the hand-over to ${transfer.inFlightTarget?.value}" }
                state.membershipState is MembershipState.Joint -> {
                    debug { "onConfigCommitted: Joint committed — appending Simple(C_new=${payload.new})" }
                    appendConfigEntry(ConfigPayload(old = null, new = payload.new))
                }
                else ->
                    debug { "onConfigCommitted: Joint committed but C_new already in log (membershipState=${state.membershipState}) — skip duplicate append" }
            }
        } else {
            // Simple committed → transition complete; wake the changeMembership caller.
            val result = ClusterConfig(payload.new.voters, payload.new.learners)
            debug { "onConfigCommitted: Simple committed — completing pendingConfigChange with $result" }
            pendingConfigChange?.complete(result)
            pendingConfigChange = null
            // A removed leader's step-down is not here: [advanceCommit] does it from live state, after this
            // returns (#3123).
        }
    }

    override suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
        val d = CompletableDeferred<ClusterConfig>()
        try {
            cmd.send(EngineCommand.ChangeMembership(target, d))
        } catch (_: ClosedSendChannelException) {
            throw NotLeaderException("node is closed")
        }
        return d.await()
    }

    // ── §3.10 Leadership transfer ─────────────────────────────────────────────

    /**
     * Validate and initiate a leadership transfer to [target].
     *
     * Rejects immediately when: not leader, target is self, target is not a voter.
     * Once accepted: blocks new proposals, sends AppendEntries to sync target, sends [TimeoutNow],
     * and arms a one-election-timeout timer after which the transfer is auto-abandoned.
     */
    private suspend fun onTransferLeadership(target: NodeId, response: CompletableDeferred<Unit>) {
        if (!serves) {
            response.completeExceptionally(NotLeaderException("transferLeadership: not the current leader"))
            return
        }
        if (target == transport.selfId) {
            response.completeExceptionally(IllegalArgumentException("transferLeadership: target must not be this node (${transport.selfId.value})"))
            return
        }
        val currentVoters = state.membershipState.effectiveConfig.voters
        if (target !in currentVoters) {
            response.completeExceptionally(IllegalArgumentException("transferLeadership: target ${target.value} is not a voter in the current config ($currentVoters)"))
            return
        }
        // §3.10 step 1, the reverse direction of the onChangeMembership gate: refuse to start a transfer
        // while a membership change is still converging. pendingConfigChange stays non-null from
        // changeMembership until the resulting Simple entry commits (onConfigCommitted), and the
        // Joint→Simple auto-append fires inside that window — appending an entry that would grow
        // lastLogIndex mid-transfer, moving the goalpost the target is chasing. So a transfer and a change
        // that this leader was asked for exclude each other in both directions.
        //
        // A joint change that this leader inherited has no pendingConfigChange. If its entry commits during
        // the transfer, [onConfigCommitted] holds C_new back.
        if (pendingConfigChange != null) {
            response.completeExceptionally(
                MembershipChangeInProgressException(
                    "transferLeadership: a membership change is in progress",
                    MembershipRefusal.PendingLocalChange,
                ),
            )
            return
        }
        handOver(target, response)
    }

    /**
     * Give the office to [target], a voter: bring its log up to date, then tell it to stand. Whether that may be is the caller's to ask.
     * [response] is the app's that asked for it, and `null` for a caretaker, which hands over by itself.
     */
    private suspend fun handOver(target: NodeId, response: CompletableDeferred<Unit>?) {
        // A second concurrent call while one is already in flight: reject the second. `start` arms the
        // auto-timeout timer (one election-timeout window) and parks `response`, returning false iff a
        // transfer is already in flight — in which case `inFlightTarget` is the existing target.
        if (!transfer.start(target, state.currentTerm, response)) {
            response?.completeExceptionally(IllegalStateException("transferLeadership: a transfer to ${transfer.inFlightTarget?.value} is already in flight"))
            return
        }
        emitTrace(RaftTraceEvent.LeadershipTransferStarted(nextClock(), transport.selfId, target))
        debug { "handOver: transfer started to ${target.value}" }

        // Sync target's log; send TimeoutNow now iff it is already fully caught up (matchIndex >= lastLogIndex,
        // §3.10 step 2). Otherwise the AppendEntries ACK path (onAppendEntriesResponse → transfer.isTargetCaughtUp)
        // sends it once the target catches up. AppendEntries delivery is best-effort — the heartbeat loop retries.
        sendHeartbeat(target)
        if (transfer.isTargetCaughtUp(target, state.matchIndex[target] ?: 0L, state.lastLogIndex)) sendTimeoutNow(target)
    }

    /** Send a [RaftMessage.TimeoutNow] to [target]. */
    private suspend fun sendTimeoutNow(target: NodeId) {
        debug { "sendTimeoutNow: sending TimeoutNow to ${target.value} term=${state.currentTerm}" }
        send(target, RaftMessage.TimeoutNow(state.currentTerm))
    }

    /**
     * Auto-timeout fired: the target did not win an election within one election-timeout window.
     * Resume normal operation (re-enable proposals) and fail the transfer deferred.
     */
    private suspend fun onTransferTimeout(epoch: Long) {
        val target = transfer.onTimeout(epoch) ?: return   // already resolved or superseded — ignore stale timer
        outboxes.withdrawTimeoutNow(target)
        debug { "onTransferTimeout: transfer to ${target.value} timed out — resuming normal operation" }
        successors.turnIsOver()
        emitTrace(RaftTraceEvent.LeadershipTransferAbandoned(
            nextClock(), transport.selfId, target, LeadershipTransferAbandonReason.Timeout,
        ))
        writeAgain()
    }

    /**
     * Explicit cancel from the application: abort the in-flight transfer and resume proposals.
     */
    private suspend fun onCancelTransfer() {
        val target = transfer.onCancel() ?: return   // nothing in flight — no-op
        outboxes.withdrawTimeoutNow(target)
        debug { "onCancelTransfer: transfer to ${target.value} cancelled" }
        emitTrace(RaftTraceEvent.LeadershipTransferAbandoned(
            nextClock(), transport.selfId, target, LeadershipTransferAbandonReason.Cancelled,
        ))
        writeAgain()
    }

    /** The office stays here, if it still is here: write what [onConfigCommitted] held back. */
    private suspend fun writeAgain() {
        if (leads) finalizeInheritedCommittedJoint()
    }

    /**
     * §3.10 TimeoutNow received: immediately start a real election without waiting for election timeout.
     *
     * Only valid when this node is a voting follower (not a leader, candidate, or learner), only when
     * [from] is a current voter ([onMessage]'s §5.2/§8 authority gate — TimeoutNow is a leader→peer RPC,
     * so a non-voter sender is a forgery), and only when [from] is the node [leaderForTerm] holds as
     * this term's established leader (#1900 — no exceptions since the pin became durable; see the
     * guard below).
     * The message must carry **exactly** our current term: a stale one is ignored, and so is one
     * strictly ahead of us (#1889 — see the guard below for why nothing honest is lost).
     *
     * The pre-vote phase is intentionally skipped: the leader already validated this node's log is
     * up-to-date (it just sent AppendEntries to sync us), so the pre-vote safety check is redundant
     * and would only delay the election. We jump straight to a real RequestVote.
     */
    private suspend fun onTimeoutNow(from: NodeId, m: RaftMessage.TimeoutNow) {
        debug { "onTimeoutNow: from=${from.value} term=${m.term} currentTerm=${state.currentTerm} office=$office" }
        // Ignore if from a stale leader or if we are already leader/candidate.
        if (m.term < state.currentTerm) {
            debug { "onTimeoutNow: stale term ${m.term} < currentTerm=${state.currentTerm} — ignoring" }
            refuseFrame(from, m, RefusalGate.TimeoutNowStaleTerm)
            return
        }
        // The `Candidate` disjunct is currently dead as a *decision*, and is deliberately retained
        // anyway. Deleting it leaves the module green, and #1980's survey traced that to an equivalent
        // mutant rather than a coverage gap: three invariants together make a Candidate hold no pin for
        // its own term, so the leader-identity guard below would refuse every sender this arm could
        // ever see. (1) [Office.Candidate] is assigned at exactly one site, in [startRealElection],
        // after `persistTermAndVote(currentTerm + 1, …)` has already invalidated the previous term's
        // pin; (2) the pre-vote phase does not set the role — [onElectionTimeout] writes a resting office
        // — so a probing node is not a Candidate; (3) [adoptLeaderForTerm], the only pin site a peer
        // can drive, runs only after [demoteToFollowerOnLeaderContact] has cleared `Candidate`, in both
        // [onAppendEntries] and [onInstallSnapshot]. [adoptLeaderForTerm]'s KDoc argues the same thing
        // from the other side. Until #2000 it was additionally conditional on storage honouring its
        // own writes: the `init` restore seeded the pin RAW, so a record for a term above the restored
        // `currentTerm` — a torn write that lost the accompanying term — armed itself once this node
        // reached that term and put a Candidate on a live pin for its own term. The restore now drops
        // any record that is not a fact about the term it restored, which closes that route.
        //
        // Retained precisely because it rests on none of that. An unreachability argument is a smell
        // here (#1965, #1886): a guard that holds regardless outlives the invariants it would otherwise
        // lean on, at the cost of one `is` check on a path that already refuses the frame. If any of
        // the three moves, this arm becomes live — rather than becoming a bug found the hard way.
        if (leads || office is Office.Candidate) {
            debug { "onTimeoutNow: already $office — ignoring" }
            refuseFrame(from, m, RefusalGate.TimeoutNowSelfLeaderOrCandidate)
            return
        }
        // A TimeoutNow strictly ahead of our term carries NO authority we can check (#1889). The leader
        // identity below is meaningful only at our own term ([leaderForTerm] is by construction a fact
        // about `currentTerm`), so at a higher term there is nothing to authenticate the sender
        // against — which is precisely why the leader check below used to be scoped to the same-term lane,
        // and precisely why the higher-term lane was a free pre-vote-less election on demand for any peer
        // that could address us, repeatedly.
        //
        // Refusing it costs no honest §3.10 transfer. Unlike AppendEntries, TimeoutNow has no catch-up
        // role: [sendTimeoutNow] emits the *leader's own* currentTerm, and both call sites reach it only
        // once `isTargetCaughtUp` holds — matchIndex[target] >= lastLogIndex. matchIndex advances by
        // exactly two writes, [onAppendEntriesResponse] and [onInstallSnapshotResponse], both gated on
        // `leads && m.term == currentTerm` and both fed by a responder that replies with its
        // OWN post-adoption currentTerm. So a matchIndex value produced *this term* proves the target
        // already reached our term before the frame existed, and that causality survives arbitrary
        // reordering (the frame does not exist until the ACK lands).
        //
        // "Produced this term" used to have one hole. [becomeLeader] reset matchIndex only for the
        // current config's members and nothing cleared the map, so a peer removed while its matchIndex was
        // high, then re-admitted and made a transfer target, could satisfy `isTargetCaughtUp` on a stale
        // index. #3124 closed it: [becomeLeader] now clears both index maps before initialising them, and
        // [recomputeMembership] prunes a removed peer's entry. The guard stays as **fail-safe-then-retry**
        // all the same, because it holds without leaning on that. The premature frame is dropped with no
        // state touched, the in-flight transfer survives, and the next heartbeat ACK from the
        // now-same-term target re-fires [sendTimeoutNow] correctly. That lands well inside the
        // transfer's one-election-timeout auto-abandon window, since heartbeatInterval << electionTimeout.
        //
        // Either way a node that genuinely IS behind must catch up through the ordinary election-timeout
        // path, whose pre-vote round checks its log — not through an immediate election that skips it.
        //
        // Dropped WITHOUT adopting m.term, matching the precedence the §5.2 gate below and the
        // implausible-term bound (#1855/#1886) already set: sender-authority validation comes before
        // §5.1 term adoption, or an unauthenticated frame gets to move durable state on its way to the
        // floor. (This also closes the remote route into [checkedRestoredTerm] documented there.)
        if (m.term > state.currentTerm) {
            debug { "onTimeoutNow: unauthenticated future term ${m.term} > currentTerm=${state.currentTerm} — ignoring" }
            refuseFrame(from, m, RefusalGate.TimeoutNowFutureTerm)
            return
        }
        // Only this term's leader may issue TimeoutNow. m.term is now provably equal to currentTerm (the
        // two guards above), so a per-term leader identity is meaningful and the comparison is sound.
        //
        // Authenticated against [leaderForTerm], NOT `_leader` (#1900). The two differ precisely where it
        // matters here: `_leader` is "a live leader I can talk to" and [relinquishToFollower] nulls it on
        // a SAME-term step-down — reachable from [onQuorumCheck]'s LostQuorum and from RemovedFromConfig,
        // neither of which moves the term. A node that led term T and stood down at T therefore sat at
        // `_leader == null` for the rest of T and accepted a TimeoutNow from ANY voter. [leaderForTerm]
        // is sticky for the term (nothing clears it; staleness is decided at the read), so that node
        // still holds itself as the term's established leader and the frame is refused.
        //
        // The match is required OUTRIGHT — there is no `established == null` carve-out any more, and
        // removing it is the rest of #1900. The carve-out existed because the pin was in-memory: an
        // honest §3.10 target that ACKed at term T, restarted, and came back at T as a caught-up
        // Follower held no pin, so requiring a match would have dropped its TimeoutNow and failed the
        // transfer on its auto-timeout — and admitting that window admitted any voter's forgery with
        // it, since a node cannot locally tell the two apart. [pinLeaderForTerm] now writes through to
        // [RaftStorage.saveLeaderForTerm] and the `init` restore reads it back, so that target comes
        // back holding `L` and this guard passes on the identity rather than on the absence of one.
        //
        // Nothing else honest reaches here with no pin. A `TimeoutNow` is emitted only once
        // `isTargetCaughtUp` holds, i.e. once matchIndex[target] was advanced THIS term, and matchIndex
        // advances only on [onAppendEntriesResponse] / [onInstallSnapshotResponse] — both of which are
        // fed by a responder that ran [adoptLeaderForTerm] BEFORE replying. So a matchIndex value
        // produced this term proves the target pinned this leader for this term, and the pin now
        // outlives the process. The stale-matchIndex exception the higher-term guard above describes was
        // closed by #3124. Were it ever to reopen, this guard fails safe and retries in the same way: the
        // frame is dropped with no state touched, and the next heartbeat ACK re-fires [sendTimeoutNow]
        // well inside the transfer's one-election-timeout auto-abandon window.
        val established = leaderForTerm
        if (from != established) {
            debug {
                "onTimeoutNow: sender ${from.value} is not term ${state.currentTerm}'s established " +
                    "leader (${established?.value}) — ignoring"
            }
            refuseFrame(from, m, RefusalGate.TimeoutNowSenderNotEstablishedLeader)
            return
        }
        // A learner must never start an election. (It does answer a request for its vote, §4.1.)
        if (office is Office.Learner) {
            debug { "onTimeoutNow: self is a learner — ignoring" }
            refuseFrame(from, m, RefusalGate.TimeoutNowSelfLearner)
            return
        }
        // It would win and have to hand over itself. Two such nodes could go on like that for ever.
        if (state.tooOld) {
            debug { "onTimeoutNow: self is too old for its log — ignoring" }
            refuseFrame(from, m, RefusalGate.TimeoutNowSelfTooOld)
            return
        }
        // Start a real election immediately (skip pre-vote — we are already up-to-date per the leader's sync).
        // §4.2.3: this election's RequestVotes carry the disrupt flag so the OTHER voters grant it despite
        // their leader-lease being live (needed at n>=4, where the transferring leader alone is not a quorum).
        debug { "onTimeoutNow: starting immediate election (skipping pre-vote)" }
        startRealElection(leadershipTransfer = true)
    }

    // ── Client-proposal forwarding (§8) ──────────────────────────────────────
    // Forwarding state (the outstanding forwards, the no-leader queue, and the correlation
    // nonce) lives in `forwarder` (ProposalForwarder), declared before `init` above (#1077).
    // onForward (the LEADER side) stays here — it is a propose-path entry point, not
    // forwarder state.

    /** Leader handles a forwarded proposal: run the normal propose path, reply with its fate. */
    private suspend fun onForward(from: NodeId, m: RaftMessage.Forward) {
        if (!serves) {
            // We are not the leader (stepped down, or stale Forward arrived). Reply NotLeader so
            // the originator's onForwardResponse fails with LeadershipLostException and the caller
            // can retry. Do NOT re-forward or queue — that would create a silent second hop and
            // leave the originator's deferred owned by two mechanisms.
            send(from, RaftMessage.ForwardResponse(m.clientRequestId, ForwardOutcome.NotLeader))
            return
        }
        if (m.needs > knows) {
            // We would write an entry that says what it needs and that we give no app of our own. Whoever leads next may know enough, but we would refuse it again.
            send(from, RaftMessage.ForwardResponse(m.clientRequestId, ForwardOutcome.Failed, knows = knows))
            return
        }
        val d = CompletableDeferred<LogEntry>()
        // Append under the proposer's own dedupKey UNCHANGED — the leader must not re-stamp it (that
        // would defeat exactly-once) and does not count it among the serials it issued itself.
        onPropose(m.command, m.dedupKey, m.needs, d)
        scope.launch {
            val outcome = try {
                val e = d.await()
                ForwardOutcome.Committed(e.index, e.term)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                when (e) {
                    is PayloadTooLarge -> ForwardOutcome.PayloadTooLarge(e.payloadBytes, e.budgetBytes, e.reservedBytes)
                    is RequestIdConflictException -> ForwardOutcome.RequestIdConflict
                    is NotLeaderException, is LeadershipLostException -> ForwardOutcome.NotLeader
                    else -> ForwardOutcome.Failed
                }
            }
            send(from, RaftMessage.ForwardResponse(m.clientRequestId, outcome))
        }
    }

    /**
     * Follower handles the leader's reply to a forward it sent.
     *
     * §8 provenance (#1911): a `ForwardResponse` carries no term and no leader identity, and its
     * correlation id is a follower-local nonce starting at `0` on every node — so [from] is the only
     * thing tying the receipt to the peer the `Forward` actually went to. The forwarder drops any
     * receipt whose sender is not that peer (and any receipt at all when no forward is outstanding);
     * without that check any admitted peer could fabricate a commit for a command no node appended,
     * and the consumer's exactly-once bookkeeping would mark that write done — a permanently lost
     * write. A dropped receipt leaves the forward outstanding, exactly as a lost reply would.
     *
     * Each refusal logs the witness it checked against and which predicate fired, never a single
     * phrasing covering all three: `NotYetSent` is a *local* bookkeeping defect (a send site that
     * failed to stamp `sentTo`), and reporting it as "no forward outstanding to that peer" would tell
     * an operator the inverse of reality in precisely the case where a forward IS outstanding to
     * exactly that peer.
     */
    private fun onForwardResponse(from: NodeId, m: RaftMessage.ForwardResponse) {
        val reqId = m.clientRequestId
        val pf = when (val r = forwarder.onResponse(reqId, from)) {
            is ProposalForwarder.ResponseResolution.Resolved -> r.pf
            ProposalForwarder.ResponseResolution.NoSuchForward -> {
                debug { "onForwardResponse: dropped reqId=$reqId from $from — no forward registered under that id" }
                return
            }
            ProposalForwarder.ResponseResolution.NotYetSent -> {
                debug {
                    "onForwardResponse: dropped reqId=$reqId from $from — that forward is parked (sentTo=null), " +
                        "sent to no peer; a genuine reply here would mean a send site failed to stamp sentTo"
                }
                return
            }
            is ProposalForwarder.ResponseResolution.WrongSender -> {
                debug { "onForwardResponse: dropped reqId=$reqId from $from — that forward was sent to ${r.sentTo}" }
                return
            }
        }
        when (val o = m.outcome) {
            // Re-wrap with the proposer's own dedupKey so the returned entry matches what the leader appended.
            is ForwardOutcome.Committed ->
                pf.deferred.complete(LogEntry(o.index, o.term, pf.command, dedupKey = pf.dedupKey, needs = pf.needs))
            // Not retryable: the leader refused it before appending, and would refuse it again (#2155).
            // The same exception, with the same numbers, as a local propose over the budget throws.
            is ForwardOutcome.PayloadTooLarge ->
                pf.deferred.completeExceptionally(PayloadTooLarge(o.payloadBytes, o.budgetBytes, o.reservedBytes))
            ForwardOutcome.NotLeader ->
                pf.deferred.completeExceptionally(LeadershipLostException("forwarded proposal was not committed; retry"))
            // Not retryable, so deliberately not a LeadershipLostException: a retry loop catching that
            // type must not resend a command the leader judged permanently failed (#2922).
            ForwardOutcome.Failed ->
                pf.deferred.completeExceptionally(
                    m.knows?.let { ForwardedProposalFailedException("the leader runs an older kuilt, which reads up to $it, and this command needs ${pf.needs}") }
                        ?: ForwardedProposalFailedException(),
                )
            // The leader-local type, not ForwardedProposalFailedException: one catch must cover a
            // caller whose node leads and one whose node forwards (#2923).
            ForwardOutcome.RequestIdConflict ->
                pf.deferred.completeExceptionally(
                    RequestIdConflictException("requestId ${pf.dedupKey?.requestId} reused with a different command"),
                )
        }
    }

    /**
     * Drain forwards queued while no leader was known. If we are now the leader, propose them
     * locally; otherwise send them to the current leader. No-op when nothing is queued or no
     * leader is known yet. The forwarder decides *which* action per parked entry; the engine
     * keeps the propose/send side-effects here.
     */
    private suspend fun flushWaitingForLeader() {
        val actions = forwarder.flush(office.leader, transport.selfId, serves)
        for (action in actions) {
            when (action) {
                is ProposalForwarder.FlushAction.ReProposeLocally -> {
                    // The forward stays in the forwarder's map across this suspendable onPropose so teardown
                    // (forwarder.failAll) still owns the deferred until it lands in `pending`; evict it only
                    // AFTER onPropose returns (deferred now in `pending`).
                    onPropose(action.pf.command, action.pf.dedupKey, action.pf.needs, action.pf.deferred)
                    forwarder.reProposed(action.id)
                }
                is ProposalForwarder.FlushAction.SendToLeader ->
                    send(action.leaderId, RaftMessage.Forward(action.id, action.command, action.dedupKey, action.needs))
            }
        }
    }

    // ── Message dispatcher ────────────────────────────────────────────────────

    private suspend fun onMessage(from: NodeId, m: RaftMessage) {
        // ── Term jump bound (#1833, made relative by #1897) ──────────────────────
        // Term adoption had no upper bound: any message carrying a higher term was adopted wholesale
        // via `stepDown(m.term, HigherTermObserved)`, and the election increment is a bare
        // `currentTerm + 1` on a `Long`, which wraps silently. One frame carrying
        // `term = Long.MAX_VALUE` is therefore adopted; the victim's own responses then carry it, so
        // every peer adopts it in turn on ordinary traffic; the next election computes
        // `Long.MAX_VALUE + 1` = `Long.MIN_VALUE`; every RequestVote/PreVote proposes a hugely
        // negative term that every recipient denies as stale — and NO LEADER CAN EVER BE ELECTED
        // AGAIN, cluster-wide, surviving restart because `currentTerm` is persisted. No exception, no
        // log line, no crashed node: the cluster silently stops making progress while every node
        // reports itself healthy.
        //
        // Honest terms increment ONCE PER ELECTION, so what makes a term implausible is not its
        // magnitude but its DISTANCE from what this node has already seen. A frame claiming a term
        // more than `maxTermJump` above ours asserts a run of elections that cannot have happened
        // while we were reachable, so it is proof of a malformed or foreign frame — and, the #1817
        // nonce reasoning, it admits no conservative in-range reading to clamp to, so the frame is
        // DROPPED. Negative terms are already nonsense: terms start at 0 and only increase.
        //
        // Placed at the dispatch boundary, before any handler and therefore before any adoption, so
        // one check covers every path on which a FRAME can raise `currentTerm`.
        //
        // Rejecting rather than throwing is required for the usual reason: this runs inside the
        // engine's actor loop, whose `try`/`finally` has no `catch`, so a `require` would convert a
        // malformed frame into permanent node death (#1818).
        //
        // `currentTerm` has exactly three writers — this one, the self-increment, and the init-restore
        // `storage.term()` — and NON-NEGATIVITY, which the subtraction below relies on, needs all three:
        // this check refuses a negative wire term, the self-increment cannot go down, and the restore is
        // bounded by [checkedRestoredTerm] (#1855). The restore was originally left out on the reading
        // that a poisoned durable term only costs that node's liveness — wrong on both halves: a
        // one-voter cluster reaches the wrap from there and PERSISTS `Long.MIN_VALUE`, and an
        // out-of-range value is an ordinary storage bug rather than a migration artefact — reachable
        // through kuilt's own DurableStoreRaftStorage, which validates no ranges, as much as through a
        // consumer's adapter. See [checkedRestoredTerm] for why that site refuses to start
        // instead of dropping (there is no frame to drop) or clamping (§5.2).
        //
        // What keeps the `currentTerm + 1` INCREMENT sites free of Long wrap is no longer this check —
        // it is [termPinnedAtCeiling], which refuses to increment at or above `MAX_PLAUSIBLE_TERM` and
        // so is now the sole carrier of that guarantee. See the note on it there.
        //
        // ── Why the bound is RELATIVE and not an absolute ceiling (#1897) ────────
        // This check used to compare against a constant, MAX_PLAUSIBLE_TERM (`2^60`), and no constant
        // can work. Any absolute ceiling `A` has a cliff AT `A`: the value it admits is the value
        // whose successor it refuses, so a single frame at `A` propagates on ordinary traffic, every
        // voter pins there, and the `currentTerm + 1` every election must propose is then dropped by
        // every recipient INCLUDING ITS AUTHOR — #1833's symptom reached through the one value the
        // filter let past. #1886 measured that moving the constant does not help: an exclusive `>=`
        // relocated the cliff to `2^60 - 1` and wedged identically. Closing it would need
        // `T <= A ==> T + 1 <= A`, true only for `A = infinity`.
        //
        // Bounding the JUMP has no such value. `currentTerm + 1` is admissible at every term, so no
        // term has an unrepresentable successor and there is no boundary left to contain. It is also
        // the stronger test — implausibility measured against this node's own progress is a local
        // witness, where a constant is a guess about the deployment — and it converts a one-frame
        // attack into an infeasible one: reaching the arithmetic danger zone now costs
        // ~`2^63 / maxTermJump` accepted frames rather than a single frame.
        //
        // Written as a SUBTRACTION rather than `wireTerm > state.currentTerm + maxTermJump` so the
        // guard against an overflowing term cannot itself overflow. `currentTerm` is no longer bounded
        // above by a constant (adoption is relative now), so the additive form could wrap negative near
        // `Long.MAX_VALUE` and then refuse everything. Both operands are non-negative — `wireTerm`
        // because the malformed-term arm below returns first on a negative one (until #1989 split
        // them that was the short-circuiting left half of one `if`), `currentTerm` by
        // [checkedRestoredTerm] and by only ever being raised from an admitted non-negative term —
        // so the difference is representable.
        //
        // ### What MAX_PLAUSIBLE_TERM still does, and the asymmetry that opens
        //
        // It is unchanged at `2^60` and keeps its other jobs: [checkedRestoredTerm],
        // [checkedRestoredSnapshotMeta] and [snapshotChunkRefusal], where a value is read back off
        // a disk or unpacked from a frame rather than compared against our own progress. It also still
        // supplies the OVERFLOW HEADROOM this comment's `currentTerm + 1` argument rests on — but now
        // via [termPinnedAtCeiling] guarding the two increment sites, not via this check.
        //
        // The consequence, stated rather than left to be rediscovered: the two constants no longer
        // agree by definition. `2^60 + 1` is now ADOPTABLE here but still not RESTORABLE, so a node
        // that adopted it would persist a term its own next boot refuses to start on. That requires
        // first reaching `2^60`, which after this change costs ~10^14 accepted frames instead of one —
        // unreachable in practice, and the price of removing a cliff that was reachable in one.
        val wireTerm = m.wireTerm
        // The bound's two arms were one `if` until #1989 split them. They refuse for different
        // reasons — malformed below us vs implausibly far above us — and a shared `return` made them
        // indistinguishable to any test, so [RefusalGate] now names which one fired. The MALFORMED arm
        // must stay FIRST: the jump arm's subtraction is only free of `Long` wrap because a negative
        // `wireTerm` has already been refused here (the "short-circuiting test to its left" the
        // overflow argument above refers to is now this `return`).
        if (wireTerm != null && wireTerm < 0L) {
            debug {
                "onMessage: dropped ${m::class.simpleName} from $from — negative term=$wireTerm " +
                    "(currentTerm=${state.currentTerm})"
            }
            refuseFrame(from, m, RefusalGate.ImplausibleNegativeTerm)
            return
        }
        if (wireTerm != null && wireTerm - state.currentTerm > raftConfig.maxTermJump) {
            debug {
                "onMessage: dropped ${m::class.simpleName} from $from — implausible term=$wireTerm " +
                    "(currentTerm=${state.currentTerm}, maxTermJump=${raftConfig.maxTermJump})"
            }
            refuseFrame(from, m, RefusalGate.ImplausibleTermJump)
            return
        }

        // ── §5.2 / §8 leader-authority gate (#1383, #1889) ───────────────────────
        // [RaftMessage.isLeaderToPeer] is the type test, and the only place that set is written: an
        // exhaustive `when` with no `else`, so a new leader→peer RPC cannot compile without deciding
        // whether this gate applies to it. Until #1973 this site re-enumerated the three types by
        // hand, and a hand-rolled list compiles perfectly well with a type missing from it — which is
        // exactly what #1889 was, a `TimeoutNow` this gate did not test.
        //
        // Only a voter can ever be leader (§5.2: a candidate must win a majority of the voter set), so
        // a leader→peer frame whose *sender* is not a current voter is a forgery — an
        // admitted-but-malicious learner/spoke that reached us over the cross-server
        // relay, which preserves the honest origin (`origin == sender` spoof-checking
        // passes) yet cannot vouch for the RPC type. Drop it BEFORE dispatch: the log
        // path does no `from` validation, so an accepted forged AppendEntries would
        // adopt m.term, set `_leader` from the payload, and truncate-then-append
        // (log corruption), and an InstallSnapshot would overwrite state — not the mere
        // term-inflation a spoof-only view suggests. `from` here is already the true
        // origin (SeamRaftTransport / RoutedRaftTransport / RaftRelayHub unwrap the relay
        // envelope), and `membershipState.voters` is the live committed voter set, so a
        // legitimate leader (always a voter) passes unchanged.
        //
        // TimeoutNow joined the type test in #1889. Its damage is not the log but *liveness*:
        // [onTimeoutNow] bypasses the election timeout AND the pre-vote round, so an ungated
        // frame is an election a non-voter can force on demand and repeat at will — exactly
        // the disruption PreVote exists to deny. Narrowing the attacker set to voters is only
        // half of the fix; the other half (a TimeoutNow ahead of our term has no authority to
        // check, so it is refused rather than adopted) lives in [onTimeoutNow].
        //
        // The gate is skipped while `voters` is empty — the pre-bootstrap learner seed
        // (`ClusterConfig(voters = emptySet(), learners = {self})`) of an appoint-the-host
        // joiner/spectator, which has not yet learned the cluster's config and MUST accept
        // the leader's AppendEntries/InstallSnapshot to catch up and be promoted (dropping
        // them here would deadlock the join). This exposes no voter: a node with no known
        // voters is by definition not a voter, and the issue is a *voter's* log integrity.
        // It exposes no leadership either: such a node has none to transfer, and [onTimeoutNow]
        // refuses to campaign as a Learner regardless.
        // Both of those hold, and neither is the whole account: this argument is about what a frame
        // admitted HERE can take, and says nothing about what one can COMMIT this node to a screen
        // later. It could — [adoptLeaderForTerm] used to pin its sender as the term's leader durably,
        // so a stranger's single frame denied the honest leader the whole term and survived a restart
        // (#2674). That is fixed where it lives, in the pin, not by narrowing this carve-out: the
        // carve-out is load-bearing for the join and both halves of the composition were separately
        // sound. If a new commitment is added downstream of this gate, it is this paragraph's job to
        // ask the same question again.
        // The instant it applies the config entry that seats voters, the gate arms and
        // every subsequent leader→peer frame is validated. For a player behind a relay this is the only such
        // check, since RoutedRaftTransport hands on whatever its server relays (#4899).
        //
        // That carve-out was reasoned about in the ARMING direction only, and the reverse direction
        // disarmed it: a wire config un-seating every voter returned an established node to the
        // pre-bootstrap state permanently, for every subsequent sender — and with this gate off the
        // log path does no `from` validation at all, so the next non-voter's AppendEntries truncated
        // the victim's committed log and replaced it (#2663, reproduced). Both routes a peer's config
        // arrives by are now bounded in [configPayloadRefusal]; what this predicate rests on is that
        // `state.membershipState.voters` cannot be emptied by a non-voter's frame. (A voter-led
        // truncation of a seeded node's config entry can return it to the seed, which is the seed's own
        // state, not a new one.) Nor by the node's own bootstrap or durable state (#2676): `raftNode`
        // admits a voterless bootstrap only with this node among its learners, and the restore never
        // lands on an empty voter set from a stored config. So the only start with this gate unarmed is
        // the learner seed itself, the accepted exposure described above — see [MembershipState.voters].
        //
        // This gate is the module's exemplar of the "defend — the recipient holds a local
        // witness" half of its trust policy; the accepted, unauthenticated exposures on the
        // other half are listed under "Trust between peers" in kuilt-raft/module.md. That
        // section also records where this same predicate has failed in BOTH directions — too
        // narrow (#1889, fixed above) and too strict (#1898) — i.e. that the witness being
        // local and the witness being possibly stale are one property, and the cost of the
        // rule. The too-strict direction is half closed. A node that was away while the voters
        // changed asks the voters that it still knows, and lets a leader through that one of them
        // follows (#4899, [askWhoLeads]). If none of them is left it still refuses the current
        // leader's frames forever. What #1898 added is the report below, so the state has a name.
        val voters = state.membershipState.voters
        if (m.isLeaderToPeer && voters.isNotEmpty() && from !in voters && !vouchedLeader.covers(from, wireTerm)) {
            debug { "onMessage: dropped ${m::class.simpleName} from non-voter $from (§5.2 leader-authority gate) membershipState=${state.membershipState}" }
            refuseFrame(from, m, RefusalGate.LeaderAuthority)
            askWhoLeads()
            return
        }
        // A leader→peer frame that clears both gates AT OR ABOVE our term ends any refusal run: whatever
        // else is being dropped alongside, a node a current leader is successfully reaching is not
        // jammed. The term condition mirrors the one in [noteRefusedLeaderFrame] and is load-bearing in
        // the same direction: a frame from BEHIND our term is a straggler from a deposed leader, which
        // neither counts toward a run nor should clear one — an ex-voter still in our stale set, still
        // heartbeating at its old term, would otherwise suppress the report for exactly the node this
        // exists to name.
        if (m.isLeaderToPeer && wireTerm != null && wireTerm >= state.currentTerm) refusedLeaderFrameRun = 0
        onValidatedMessage(from, m)
    }

    /**
     * Observe one leader→peer frame that a dispatch-boundary gate just dropped, and name the wedge if
     * this node has been doing that for a sustained run while making no progress of its own (#1898).
     *
     * **Changes no decision.** The gate has already returned the frame to the floor and that stays
     * correct either way; all this adds is the signal. That is what makes detection safe: an honest
     * long absence and a hostile peer produce the same local symptom, so a gate *relaxed* on this
     * predicate would relax for both (`docs/raft-wedge-diagnosis-and-recovery.md`).
     *
     * Reached only through [refuseFrame], for the gates whose [RefusalGate.wedgeGate] is non-null —
     * the two at [onMessage]'s dispatch boundary, which since #1989 are three [RefusalGate] values
     * (the implausible-term bound's two arms and the §5.2 gate). Every gate *past* that boundary maps
     * to `null` and never arrives here; a wedge is about frames that could not be *dispatched*, and a
     * frame that reached a handler has by definition already zeroed the run at [onMessage]'s reset
     * below.
     *
     * ### The predicate, and why each clause is there
     *
     * - **A leader→peer type.** [RaftMessage.isLeaderToPeer] — the same three types the §5.2 gate
     *   tests. The jump bound has no type test of its own, so this is where the filter lives for that
     *   gate. A refused `PreVote` or `RequestVoteResponse` says nothing about being able to make
     *   progress; a refused `AppendEntries` is exactly the frame that would have carried it.
     * - **[senderTerm] at least ours.** Tested rather than inferred: a frame from *behind* us is an
     *   ordinary stale straggler, and refusing it is the gate working, not a wedge. No gate that
     *   reaches here establishes the relation on its own. The §5.2 leader-authority gate tests the
     *   *sender* and the message *type* and says nothing about the term, so its frames arrive at any
     *   term at all; and [RefusalGate.ImplausibleNegativeTerm] is malformed and lands below us, so it
     *   is excluded here even though it is named as a `TermJump` refusal. Only
     *   [RefusalGate.ImplausibleTermJump] implies a term above ours — [RaftConfig.maxTermJump] is
     *   validated positive since #1972, so `wireTerm - currentTerm > maxTermJump` does now put
     *   `wireTerm` above `currentTerm` — and one gate out of three is not a relation this function
     *   may assume.
     * - **Our commit index standing still.** A node that is committing is making progress, whatever it
     *   is refusing — most concretely a wedged voter that campaigned and won inside its own stale set,
     *   which is a split-brain rather than the silence this reports. The run restarts whenever
     *   [RaftState.currentCommitIndex] moves. (The app's own one stops while this node is too old for its log.)
     * - **Nothing accepted in between.** [onMessage] zeroes the run on any leader→peer frame that
     *   passes both gates. Without that, a sustained forged stream arriving alongside honest traffic
     *   would report a healthy node as jammed.
     *
     * ### Latched per voter-set epoch
     *
     * The report is emitted once for as long as [MembershipState.voters] stays the same. Everything in
     * it is a function of that set, so a second emission under the same one carries no information —
     * and a finer latch would be a log-amplification lever: a peer alternating between two identities
     * would mint a fresh report per alternation, handed to the exact sender the §5.2 gate exists to
     * contain. It cannot change our voter set, so it cannot re-arm this. Contrast
     * [RaftMetric.SnapshotRejectedSizeCeiling], which is deliberately *un*latched because "is this
     * still happening?" separates its two cases; here that question is already answered by
     * [RaftNode.commitIndex], which a consumer can watch without any help from this engine.
     *
     * Never throws: reached from the actor loop on a path a remote frame controls, so a `require` here
     * would convert one hostile frame into permanent node death (#1818).
     */
    private fun noteRefusedLeaderFrame(
        from: NodeId,
        m: RaftMessage,
        senderTerm: Long?,
        gate: RaftMetric.WedgeSuspected.Gate,
    ) {
        if (!m.isLeaderToPeer) return
        if (senderTerm == null || senderTerm < state.currentTerm) return

        val commit = state.currentCommitIndex
        if (commit != refusedLeaderFrameRunCommitIndex) {
            refusedLeaderFrameRunCommitIndex = commit
            refusedLeaderFrameRun = 0
        }
        refusedLeaderFrameRun++
        if (refusedLeaderFrameRun < WEDGE_SUSPECTED_RUN) return

        val voters = state.membershipState.voters
        if (voters == wedgeReportedAtVoters) return
        wedgeReportedAtVoters = voters

        emitMetric(RaftMetric.WedgeSuspected(from, senderTerm, state.currentTerm, voters, gate))
        logger.warn { "[raft:${transport.selfId}] ${wedgeDiagnostic(from, m, senderTerm, voters, gate)}" }
    }

    /**
     * The operator-facing diagnostic for [noteRefusedLeaderFrame].
     *
     * Built by a function rather than inlined so the `warn` stays lazy, mirroring [ceilingDiagnostic]
     * and [snapshotCeilingDiagnostic].
     *
     * **Says what to do, and says the one thing not to do.** The route back is a *new identity* — a
     * fresh [NodeId] over empty storage, re-admitted by an ordinary §4 membership change. Wiping
     * storage under the same id looks like the same fix and is the opposite of it: the node returns
     * with no memory of a term it already voted in and votes again, which is two leaders in one term.
     * A reader who is told only "re-provision this node" will reach for the wipe, so the warning is
     * part of the line rather than a footnote elsewhere.
     */
    private fun wedgeDiagnostic(
        from: NodeId,
        m: RaftMessage,
        senderTerm: Long,
        voters: Set<NodeId>,
        gate: RaftMetric.WedgeSuspected.Gate,
    ): String {
        val nobodyVouches = "None of the voters that it knows follows that sender, or none of them answers. If none of them comes back, this node"
        val cause = if (gate == RaftMetric.WedgeSuspected.Gate.LeaderAuthority) nobodyVouches else "This node"
        return "WEDGE SUSPECTED — refused $refusedLeaderFrameRun leader→peer frames in a row at or above our " +
            "own term (threshold $WEDGE_SUSPECTED_RUN), accepting none and committing nothing in " +
            "between (latest: ${m::class.simpleName} from $from at term=$senderTerm; " +
            "currentTerm=${state.currentTerm}, commitIndex=${state.currentCommitIndex}, voters=$voters, " +
            "gate=$gate). $cause cannot be caught up in place. Bring it back as a NEW member — a fresh NodeId over EMPTY storage — admitted by an " +
            "ordinary single-server membership change. Do NOT wipe storage under the same NodeId: it " +
            "returns having forgotten a term it already voted in and votes again, which is a §5.2 " +
            "Election Safety violation (two leaders in one term). See " +
            "docs/raft-wedge-diagnosis-and-recovery.md (#1898)."
    }

    private suspend fun onValidatedMessage(from: NodeId, m: RaftMessage) = when (m) {
        is RaftMessage.RequestVote             -> onRequestVote(from, m)
        is RaftMessage.RequestVoteResponse     -> onRequestVoteResponse(from, m)
        is RaftMessage.AppendEntries           -> onAppendEntries(from, m)
        is RaftMessage.AppendEntriesResponse   -> onAppendEntriesResponse(from, m)
        is RaftMessage.InstallSnapshot         -> onInstallSnapshot(from, m)
        is RaftMessage.InstallSnapshotResponse -> onInstallSnapshotResponse(from, m)
        is RaftMessage.PreVote                 -> onPreVote(from, m)
        is RaftMessage.PreVoteResponse         -> onPreVoteResponse(from, m)
        is RaftMessage.TimeoutNow              -> onTimeoutNow(from, m)
        is RaftMessage.Forward                 -> onForward(from, m)
        is RaftMessage.ForwardResponse         -> onForwardResponse(from, m)
    }

    /** Never waits for [peer]: see [PeerOutboxes]. */
    private fun send(peer: NodeId, m: RaftMessage) = outboxes.send(peer, m)

    override suspend fun transferLeadership(target: NodeId) {
        val d = CompletableDeferred<Unit>()
        try {
            cmd.send(EngineCommand.TransferLeadership(target, d))
        } catch (_: ClosedSendChannelException) {
            throw NotLeaderException("node is closed")
        }
        d.await()
    }

    override fun cancelTransfer() {
        cmd.trySend(EngineCommand.CancelTransfer)
    }

    override suspend fun close() {
        try { cmd.send(EngineCommand.Close) } catch (_: ClosedSendChannelException) { /* already closed */ }
    }

    private companion object {
        /**
         * Reserve for the CBOR envelope around an opaque payload the engine puts on the wire — a
         * chunk's [RaftMessage.InstallSnapshot.data] in [chunkBytes], a proposed command inside
         * [RaftMessage.AppendEntries] in [checkProposeFitsTransport], and a whole batch of entries in
         * [boundedBatch].
         *
         * One constant serves all three because the envelopes carry the same *kind* of thing: a handful
         * of `Long`s (`term`, `prevLogIndex` / `lastIncludedIndex`, `leaderCommit` / `offset`, `round`)
         * around opaque bytes. Measured (`:kuilt-raft` commonTest, `raftCbor`, term 1 and indices at
         * 0 or 1): an entry-less `AppendEntries` encodes to 64 B and a config-free `InstallSnapshot`
         * with no data to 70 B on a fresh log, and a leading entry's own `index` / `term` /
         * `dedupKey` is another 79 B for a 23-character [ClientId]. Deliberately generous: a byte of
         * framing reserved and not needed costs a byte of payload, while one that falls short costs a
         * silently dropped frame the sender believed it had sized to fit.
         *
         * ⚠ **The `InstallSnapshot` figure is a *fresh-log* number, and `offset` is the field that
         * grows across the very transfer this reserve bounds.** The same config-free frame costs 113 B
         * at `offset = 0` once `term` / `lastIncludedIndex` / `round` are at their ceilings, 117 B at a
         * 2 GiB offset, and 121 B at [MAX_PLAUSIBLE_INDEX] — so a reader taking 70 B as the worst case
         * is reading a number that only holds before the transfer starts. Still under 256, so this
         * constant survives as a floor for the config-free case; [chunkBytes] charges
         * [snapshotChunkReserve] at the ceilings for exactly this reason.
         *
         * **It is a reserve for the envelope around an *empty* payload, header included.** A payload's
         * byte-string header steps with its length (#2160), so what a chunk's own header costs is
         * charged separately, by [snapshotSliceBytes]; it does not ride inside this number.
         *
         * **This is a published floor, not a sufficient reserve, and the difference is load-bearing
         * (#2156).** It was written as though 256 B covered every envelope it is spent on. It does
         * not for every id the API admits: the `AppendEntries` envelope holds eight `Long`s, each of
         * which CBOR widens from one byte to nine as the log grows, so the slack left for an id
         * shrinks from 106 characters on a fresh log to **42** at [MAX_PLAUSIBLE_INDEX] /
         * [MAX_PLAUSIBLE_TERM], and both a durable id and an auto id's `NodeId` are the consumer's to
         * choose. (It was 11 before #2160's short frame tags — below `ClientId.auto`'s own shortest
         * 23 — which made the argument sharper than it now is, not different.) So the number survives as the
         * conservative bound a caller may *rely* on, and [checkProposeFitsTransport] enforces against
         * [proposeEnvelopeBytes] instead, taking whichever is larger. `SeamRoom.maxPayloadBytes`
         * carries the same split for the same reason over a long `PeerId`.
         *
         * [chunkBytes] now takes the same split, for the same reason reached through a different
         * field: its envelope carries a `ConfigPayload` of consumer-supplied `NodeId`s on every chunk,
         * already past 256 B for six voters with twenty-character ids, so it enforces against
         * [snapshotChunkReserve] and keeps this as the floor (#2720).
         *
         * [boundedBatch] is the one site that still spends it flat. That sizes a *batch*, whose first
         * entry is sent whatever it costs; that entry's own fit was checked before it was appended, by
         * [checkProposeFitsTransport] or, for a membership change, [configRefusal] (#2721).
         */
        const val HEADER_BUDGET = 256

        /**
         * Upper sanity bound on a term this node **stores or unpacks** — [checkedRestoredTerm],
         * [checkedRestoredSnapshotMeta], [snapshotChunkRefusal] — and the ceiling
         * [termPinnedAtCeiling] refuses to increment past (issue #1833).
         *
         * **It is no longer the term-adoption rule.** #1897 replaced that with a relative bound on the
         * *jump* (`RaftConfig.maxTermJump`, enforced in [onMessage]), because no absolute ceiling can
         * avoid a cliff at its own value: the term it admits is the term whose successor it refuses.
         * What survives here is the job a constant is actually good for — a range check on a value read
         * back off a disk or unpacked from a frame, where there is no local progress to compare against.
         *
         * `2^60` deliberately stays where it is. The obvious tightening — a lower ceiling to catch a
         * storage adapter that loses precision — does not work: `2^60` is a power of two, so a `Double`
         * column round-trips it *exactly* and a ceiling-only test passes the very adapter the tightening
         * was meant to catch (which is why the conformance suite pins a full-mantissa value beside it
         * instead). What the constant is genuinely for is **overflow headroom**: it keeps `currentTerm + 1`
         * a factor of eight clear of the `Long` overflow that would wrap an election term to
         * `Long.MIN_VALUE` and wedge the cluster permanently.
         */
        const val MAX_PLAUSIBLE_TERM = 1L shl 60

        /**
         * Upper sanity bound on a snapshot's `lastIncludedIndex` arriving off the wire (issue #1868) —
         * see [snapshotChunkRefusal]. The index-half counterpart of [MAX_PLAUSIBLE_TERM].
         *
         * §5.4.1 orders positions by `(term, index)` lexicographically, so **tying on term and winning
         * on index dominates** just as surely as a huge term does — bounding only the term half leaves
         * the violation reachable. Unlike the AppendEntries lane, the snapshot lane has no structural
         * check to fall back on: [batchRefusal] pins each entry's index to `prevLogIndex + 1 + i`
         * and Log Matching pins `prevLogIndex` to the local log, whereas
         * `state.entryAt(lastIncludedIndex)?.term == lastIncludedTerm` **fails open** — the `null` for
         * any index past the tail falls through to discard-whole rather than rejecting.
         *
         * `2^60` mirrors [MAX_PLAUSIBLE_TERM] and is unreachable honestly: a leader only ever sends
         * `SnapshotMeta.lastIncludedIndex` for a snapshot it stored, so an honest value is bounded by
         * its own `lastLogIndex` — one per proposal. Indices advance on a much faster clock than terms
         * (per proposal, not per election), which is why the headroom matters: 2^60 is ~10^18
         * proposals, still some 36,000 years at a sustained 1M proposals/second.
         *
         * The bound is **inclusive**, matching [MAX_PLAUSIBLE_TERM]'s own `> MAX_PLAUSIBLE_TERM` test.
         * Inclusive is safe *here* because this is a pure plausibility filter with no progress
         * obligation — contrast [nextIndexAfterFailure]'s ceiling (#1829), which must be **exclusive**
         * because §5.3 backup has to strictly decrease or it livelocks. Accepting exactly `2^60`
         * creates no fixed point, and no honest frame is near either side of the boundary.
         */
        const val MAX_PLAUSIBLE_INDEX = 1L shl 60
    }
}
