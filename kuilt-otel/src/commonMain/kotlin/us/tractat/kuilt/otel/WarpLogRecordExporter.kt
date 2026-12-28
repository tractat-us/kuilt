@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package us.tractat.kuilt.otel

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.RgaOp
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.math.plusOrNull
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.time.Clock
import kotlin.uuid.Uuid

// Explicit, package-qualified name — NOT the `logger {}` lambda form. On
// Kotlin/Native the lambda form resolves to an EMPTY logger name, which would make
// this internal logger indistinguishable from an application logger and defeat the
// self-capture exclusion in :kuilt-otel-logging (`LogCapture` drops events whose
// loggerName starts with `us.tractat.kuilt`). The exporter still logs from the
// eviction path — rate-limited now (#2218) rather than per record, but under load
// that is a line arriving while records are being exported, so an unnamed log here
// would be re-captured and re-exported, feeding itself. Keep this name stable and
// under the kuilt package.
private val logger = KotlinLogging.logger("us.tractat.kuilt.otel.WarpLogRecordExporter")

/**
 * The default mint lease: how far past the next turn's mints a claim reaches
 * (`WarpLogRecordExporter.claimMintsAhead`), in seqs and lamports alike. A turn writes a new claim
 * when less than half of it is left, so in steady state that is one small index write per
 * `MINT_LEASE / 2` records, plus one before the first mint after each start.
 *
 * The cost of a larger lease is the gap a restart leaves: up to this many seqs this replica
 * never mints, which the window's floor crosses ([Rga.dropWindowPastUnheld]), and as many
 * lamports. The cost of a smaller one is more index writes, and a shorter run of records
 * covered ahead of an outage that refuses the index write too.
 */
internal const val MINT_LEASE: Long = 1L shl 16

/**
 * How many ops [segment] holds, for the roll threshold.
 *
 * Delegates to [Rga.opCount], which counts every op — Inserts, Removes and retained
 * `Compact`s alike. A `sequence.size + tombstones.size` projection is blind to `Compact`
 * (invisible to both), so it would silently undercount a segment that carries one.
 *
 * Top-level (not a class member) because it depends only on [segment], not on any
 * exporter instance state — which also lets test source call it directly ([Rga.opCount]
 * is `public`, so nothing but naming keeps `opCountOf` itself internal here).
 * Internal so `WarpLogRecordExporterSegmentTest`'s `opCountOfForTest` shim can call the
 * production function instead of duplicating its logic.
 */
internal fun opCountOf(segment: Rga<LogRecord>): Int = segment.opCount

/**
 * A CRDT-backed log-record exporter.
 *
 * Log records are stored in an [Rga]`<`[LogRecord]`>`: an ordered, append-only
 * sequence. Insertion order within a single replica is preserved; cross-replica
 * ordering is resolved by RGA's Lamport tiebreak — deterministic but not
 * wall-clock accurate under clock skew.
 *
 * ## Idempotency
 *
 * Each [LogRecord] carries a caller-assigned [LogRecord.recordId] (8 bytes).
 * [export] tracks which record ids have already been inserted: re-exporting a
 * record with the same [LogRecord.recordId] returns [ExportResult.Success]
 * without inserting a duplicate into the [Rga]. The dedup state is
 * rebuilt from the op-log on [recover], so idempotency survives process restarts.
 * A re-export is not always free: if the first attempt's write never landed (it was
 * refused, or the call was cancelled), the re-export writes the record before it
 * reports [ExportResult.Success].
 *
 * ## The id its records are written under
 *
 * A record's id in the log is a [ReplicaId] and a count, and the count is only as good as the
 * log it is read from. A device that starts without its log counts from 1 again, and a peer that
 * holds the earlier records would then have two records of one id (#4768). So the id belongs to
 * the log, not to the device: a new log gets the given `replica` value, a `~`, and 16 digits for the time
 * it began and a random number ([freshLogAuthor]). A log that loads goes on under the id it was written with.
 *
 * So a store that lasts costs one id for good, and an [InMemoryDurableStore] costs one for each run.
 * To find a device's records among a peer's, leave off the `~` and the 16 digits after it.
 *
 * The id is stored under `otel.logs.author`, with the `replica` it was made for. A store that was copied
 * to a device with another `replica` begins a new id there. **A copy that runs under the same `replica` still
 * repeats ids**: both go on from one count, and nothing here can tell them apart.
 *
 * When a [merge] overfills the buffer and it holds several logs of one device, the older log's records
 * go first ([olderLogsFirst]). Logs of different devices have no such order, and go in list order. So do
 * the records an [export] drops.
 *
 * ## Key inversion
 *
 * [export] returns [ExportResult.Success] the moment the record is **durably
 * written to the [DurableStore]** — not when it is delivered to any backend.
 * Delivery is asynchronous and eventually consistent; the CRDT merge guarantees
 * that any replica which receives the record will incorporate it correctly, even
 * if the record arrives out of order or more than once.
 *
 * ## Buffer cap
 *
 * [maxRecords] bounds how many records stay visible, and [bufferPolicy] decides which
 * record gives way. **Every drop is counted** — exactly, per record, on
 * [ExporterHealth.dropped] and [ExporterHealth.refused] — and a rate-limited `info` line
 * reports the running total so the loss is not silent for a consumer who never reads
 * [health].
 *
 * Per-record correlation was given up deliberately (#2218). This class used to log every
 * drop with the evicted record's id and body, detailed enough to line up against a backend's
 * log index — written when eviction was exceptional. At [DEFAULT_MAX_LOG_RECORDS] the buffer
 * is full permanently, so every exported record evicts one and that line became a per-record
 * narration of a ring buffer doing exactly what it is configured to do, on the export hot
 * path. A signal that fires always is not one. What is lost is *which* records went; what is
 * kept, and is what an operator actually reads, is *how many*.
 *
 * - [BufferPolicy.DROP_OLDEST] evicts visible index 0 and then inserts the arrival, so
 *   the buffer is a sliding window over the most recent [maxRecords] records.
 * - [BufferPolicy.DROP_NEWEST] refuses the **arrival**. At a full buffer the newest
 *   record is the one arriving, so "drop the newest" drops it: on the **export path** the
 *   buffer freezes at the first [maxRecords] records and appends no further op — no
 *   insert, no eviction, no tombstone.
 *
 * [merge] is the exception, and it is the intended production path, not a corner:
 * [snapshot]/[merge] exist so this exporter can participate in gossip. A merge folds a
 * remote op-log in wholesale, so it can push the visible count **past** [maxRecords] —
 * remote inserts interleaving into the visible order, remote tombstones arriving from a
 * peer running a different [bufferPolicy] — after which the gate simply keeps refusing.
 * Neither policy evicts on the merge path.
 *
 * So the claim for `DROP_NEWEST` is about what this replica *emits*, not about what its
 * buffer holds: it never authors a `Remove`, which is what makes **its own** contribution
 * to the shared op-log a downward-closed prefix (#2127). The two exporters that share
 * [BufferPolicy] resolve "newest" differently — [WarpSpanExporter] evicts the newest
 * *buffered* span and admits the arrival — and that is the reason this one does not.
 *
 * ## On-disk layout — segmented op-log
 *
 * An [Rga] *is* an op-log, and [Rga.piece] is an idempotent union of two op-logs.
 * So the exporter does not need one key holding the whole log: it keeps the log in
 * **segments** of at most [segmentOps] operations, each under its own key
 * (`otel.logs.seg.<n>`), plus a small [LogSegmentIndex] naming the live ones
 * (`otel.logs.idx`).
 *
 * [export] appends the [us.tractat.kuilt.crdt.RgaOp.Insert]s that
 * [Rga.insertAllAfter] already returns to the **active** segment and rewrites only
 * that segment **once per turn**, so the encode-and-write cost is O([segmentOps])
 * per turn — a constant, independent of how many records the log holds, and
 * amortised across however many records the turn took (#2194). The one exception is a
 * turn **while a refused merge is uncarried**: one that dedups against a record outside the
 * active segment also adopts the whole log, once, as the next merge would (#3384). The previous layout
 * re-encoded and rewrote the entire log on every single record, which is O(N) work
 * once per record: Θ(N²) time and Θ(N²) bytes to accumulate N records (#1860).
 *
 * Recovery reads the segments named by the index and unions them with [Rga.piece].
 * Set union is commutative and idempotent, so the reconstruction is exact and
 * order-independent — and the persisted [Rga] wire form derives its Lamport clock
 * from the op-set, so nothing is lost by not persisting it per segment.
 *
 * ## Windowing the in-memory op-log
 *
 * Eviction only *tombstones*: the evicted record's `Insert` op — body and all — stays
 * in the log, so the in-memory op-log grew with the number of records ever exported
 * even though [maxRecords] held visibility flat. [Rga.dropWindow] is the fix, and this
 * exporter calls it in **passes** ([windowPass]): everything outside the retained
 * window is dropped from `log`.
 *
 * **How cheaply the drop is recorded depends on who authored the dot**, and only one of
 * the two arms is a bound. This replica's own dots fold into a per-author compaction
 * **floor** — O(authors), not O(elements dropped) — so a log fed only by [export] settles
 * back to O([maxRecords]) after every pass. A *foreign* author's dot cannot: raising
 * another author's floor entry would annihilate dots it may not have minted yet, so
 * [Rga.dropWindow] records those in an explicit [RgaOp.Compact] costing one
 * `(RgaId -> RgaId)` pair each — and nothing ever prunes them, because a purge retains
 * `Compact` unconditionally and [Rga.piece] unions the positions it carries. So the
 * honest in-memory bound is **O([maxRecords]) on the export path, plus one bodiless pair
 * per foreign element ever windowed away on the [merge] path.**
 *
 * That second term is a strict improvement on what preceded it — before windowing, a
 * merged-in foreign `Insert` was retained whole, body included — but it is growth, not a
 * bound, and a replica that gossips accumulates it for as long as the process lives.
 * Bounding it needs the same causal-stability argument segment retirement does, and is
 * not attempted here. `WarpLogRecordExporterWindowingTest` measures both terms against
 * each other.
 *
 * **A third term: another author's tombstones that trail the list.** A pass cuts a leading
 * prefix of the list, once a device's older logs are put before its later ones ([olderLogsFirst]),
 * and the next export goes after the last *visible* record. A merge can
 * deliver a run that another author wrote and then tombstoned whole, sorted after every visible
 * record: appended after our newest record at a higher clock, say, or rooted at the head behind
 * our own records. Every later export lands ahead of that run, so no ordinary window pass reaches
 * it, and its `Insert`s, bodies included, stay in [log] with their tombstones. [clear] is the
 * exception: its pass retains nothing, so it cuts the run with everything else and accepts the
 * re-root below, as [dropUnheldOwn] does for its own ids.
 *
 * An ordinary pass does not cut them, on purpose. Cutting them is an [RgaOp.Compact], and a
 * replica that still holds one of those ids visible may append after it. That record re-roots
 * through the run's predecessor, and to the head of the list once that predecessor is floored,
 * which here is the usual case. Either way it sorts ahead of older records under the same parent
 * and is the one DROP_OLDEST evicts. No local rule can tell when that is safe without a
 * causal-stability witness, which this class does not have.
 *
 * Instead the run clears when the **author's own** window pass reaches it and arrives here by
 * [merge]: the author drops the ids through its floor, by its cut or by [withOlderOwn] (#3511) when
 * they trail its list too, and [Rga.piece] purges them under that floor. That is not a safe path
 * either. A floor records no positions, so a third replica's record anchored on a run id re-roots
 * to the head unconditionally when the floor merges in: the reordering [Rga.compactedBelow] already
 * accepts for every floor drop. The ruling only declines to add a second, *local* source of it for
 * the sake of a trailing run. The run stays only while its author never passes those ids. #3528 is
 * where this was ruled; `WarpLogRecordExporterForeignTombstoneResidueTest` pins both halves.
 *
 * **One local source of that reordering is accepted (#4768).** When a device has several logs here, the
 * older one can stand in the middle of the list, and a pass then cuts it from there. A record of this
 * replica's own that was appended after a record it cuts loses its place and re-roots, to the head of the list
 * if nothing before it is left. Two of them re-root the one with the higher lamport first, so a server's
 * own later lines can be listed before its earlier ones, and those then go last. It takes a server that exports between its
 * merges, and a device that began a new log. The other choice is to keep the older log and
 * drop the new records. `WarpLogRecordExporterLostLogTest` pins the case.
 *
 * **[Rga.compact] is not the mechanism, and could not be.** It is the obvious candidate — it is
 * the reclamation this codebase already had — and it reclaims *nothing at all* here, for a
 * structural reason rather than a tuning one. Its condition 4 refuses to collect a tombstone that
 * is still some live element's `after`, and this log is an append **chain**: every record is
 * inserted after the previous one, so every element except the tail is the predecessor of a live
 * successor. That holds at every [maxRecords], one included: a turn whose eviction takes the
 * whole buffer still appends after the record it tombstoned (#3522), so the one tombstone
 * condition 4 would accept is the one this exporter never produces. Condition 3 blocks
 * independently and at every cap too: a delivered frontier is a fact about peers, and this class
 * holds a [DurableStore], not a [us.tractat.kuilt.core.Seam]. Windowing exists because forgetting
 * *position* needs no barrier at all — the next paragraph is why.
 *
 * Windowing is sound without a causal-stability barrier because it deliberately forgets
 * *position*, not *identity*: a dropped dot stays suppressed, so a peer that still holds
 * the raw `Insert` cannot push the record back in through [merge] — [Rga.piece] merges
 * the suppression and re-purges under it. Which suppressor does the work follows the same
 * split as the cost: the **floor** for this replica's own dots, and the retained
 * [RgaOp.Compact]'s compacted-id set for a foreign author's. What is given up is the
 * stability of a survivor's position when its predecessor is dropped; see
 * [Rga.compactedBelow].
 *
 * ## Retiring superseded segments
 *
 * Windowing alone leaves the store growing: a windowed-away `Insert` leaves `log`, but it
 * stays in whichever *sealed* segment it landed in. A sealed segment whose every op the
 * durably written suppression state already covers contributes **nothing** to what recovery reconstructs —
 * the union re-purges those ops under the floor and the retained `Compact`s — so its key can
 * be deleted. That is what a [windowPass] does next, and **on the export path** it is what keeps
 * the number of keys recovery opens flat instead of growing with the records ever exported — the
 * gossip path's key count is not bound this way; see below.
 *
 * [clear] is the second driver, and the only one that retires the whole sealed set at once:
 * it is a pass that retains nothing, so every sealed segment a replica fed by [export] holds
 * becomes superseded in one step.
 *
 * It is not simply "delete a key", and two rules make it safe:
 *
 * - **A segment carrying an [RgaOp.Compact] is never retired.** A `Compact` is the only
 *   carrier of [Rga]'s "once compacted, always compacted" guarantee for the ids it names, and
 *   nothing prunes one; dropping it lets a peer that never received the compaction re-admit
 *   the purged record. The legacy migration's segment and any [merge]-adopted segment can
 *   carry one.
 * - **Unknown content means keep.** A segment is retired only on *positive* evidence that
 *   every op it holds is superseded — never on the absence of evidence to the contrary. A
 *   segment whose content could not be read keeps its key and its place in the index.
 *
 * The residue is the merge path's, again — and **on disk it is not the bodiless pair the
 * in-memory bound is priced in.** A foreign author's dots are covered by an explicit
 * [RgaOp.Compact], nothing prunes one, and any segment carrying one is therefore pinned — where
 * pinned means retained **entire**: every [RgaOp.Insert] it holds, bodies included, for the life
 * of the store. Three shapes reach it:
 *
 * - a sealed segment that happened to be active when a pass minted a `Compact` keeps its full
 *   [segmentOps] ops — ~123 KB at [DEFAULT_LOG_SEGMENT_OPS]; and
 * - a [merge] persists the remote op-log **verbatim** under a key of its own, so merging from a
 *   peer whose log carries a `Compact` — which any peer that has itself windowed a foreign
 *   author's dots does, i.e. any peer in a steady-state mesh — pins that peer's whole log. At
 *   [DEFAULT_MAX_LOG_RECORDS] that is megabytes per merge; and
 * - the first merge after a failed one persists this replica's **whole merged log**, not the
 *   remote's, so the stranded ops reach disk; if that log carries a `Compact` it is pinned too.
 *   While that merge is still uncarried, an [export] that dedups against one of its records
 *   can get there first and persists the same whole log, pinned on the same terms.
 *
 * So the on-disk total settles for a replica fed by [export] and grows in **whole records** for
 * one fed by gossip — a coarser split than the in-memory bound's. Consolidation — rewriting a
 * pinned segment's `Compact` forward so the segment itself can go — is the obvious escape and is
 * deliberately absent: §9 of the design declined it, and nothing implements it.
 *
 * @param replica Names this device or process, and must be unique to it (a UUID is recommended).
 *   Its records are written under an id that starts with this one; see above.
 * @param store The [DurableStore] to persist CRDT state. Use [InMemoryDurableStore]
 *   in tests; wire a platform WAL (JVM file, IndexedDB, etc.) in production.
 * @param maxRecords Maximum number of records buffered in memory before eviction.
 *   Defaults to [DEFAULT_MAX_LOG_RECORDS].
 * @param bufferPolicy What to do when [maxRecords] is exceeded. Defaults to
 *   [BufferPolicy.DROP_OLDEST].
 * @param segmentOps Operations per persisted segment — the ceiling on how many bytes
 *   one [export] rewrites, except while a refused merge is uncarried, when an export that
 *   dedups against one of its records adopts the whole log once. Pure tuning: smaller
 *   writes less per record but keeps more keys. Defaults to [DEFAULT_LOG_SEGMENT_OPS].
 * @param appliedOps Where the operations this exporter applies are published — see
 *   [AppliedOpSink] for the contract, including which paths publish and which
 *   deliberately do not. Defaults to [AppliedOpSink.Discarding]. This exporter stays
 *   ignorant of what anything does with them.
 *
 * @sample us.tractat.kuilt.otel.sampleWarpLogRecordExporter
 */
public class WarpLogRecordExporter(
    private val replica: ReplicaId,
    private val store: DurableStore,
    private val maxRecords: Int = DEFAULT_MAX_LOG_RECORDS,
    private val bufferPolicy: BufferPolicy = BufferPolicy.DROP_OLDEST,
    private val segmentOps: Int = DEFAULT_LOG_SEGMENT_OPS,
    private val appliedOps: AppliedOpSink = AppliedOpSink.Discarding,
) {
    init {
        require(segmentOps >= 1) { "segmentOps must be at least 1; got $segmentOps" }
        // A zero cap is total, silent telemetry loss from a public constructor argument:
        // under DROP_NEWEST the gate refuses every record forever, and under DROP_OLDEST
        // every record is inserted and immediately evicted.
        require(maxRecords >= 1) { "maxRecords must be at least 1; got $maxRecords" }
    }

    /**
     * The exporter with a [mintLease] other than [MINT_LEASE], so a test can drive the claim's
     * renewal across a run of a few hundred records rather than tens of thousands.
     *
     * [beforeMaterialise] runs as recovery starts to build the loaded log's entries. A test throws
     * from it to reach [adoptNumberingOnly], which nothing a store does can reach: a store failure
     * is handled where the call is made (#2181).
     *
     * [newAuthor] makes the id a new log's records are written under. A test that asserts on ids
     * passes one that returns what it is given.
     */
    internal constructor(
        replica: ReplicaId,
        store: DurableStore,
        maxRecords: Int,
        bufferPolicy: BufferPolicy,
        segmentOps: Int,
        appliedOps: AppliedOpSink,
        mintLease: Long,
        beforeMaterialise: () -> Unit,
        newAuthor: (ReplicaId) -> ReplicaId,
    ) : this(replica, store, maxRecords, bufferPolicy, segmentOps, appliedOps) {
        require(mintLease >= 2L) { "mintLease must be at least 2; got $mintLease" }
        this.mintLease = mintLease
        this.beforeMaterialise = beforeMaterialise
        this.author = newAuthor(replica)
    }

    /**
     * The id this exporter's records are written under: a new one until recovery finds a log, and
     * then that log's ([authorOf]). Never the plain [replica] unless a log written before #4768
     * loaded. Guarded by [lock].
     */
    private var author: ReplicaId = freshLogAuthor(replica, Clock.System.now(), Uuid.random())

    /** Whether the store names [author], or needs not to. [storeTurn] sees to it before any other write. Guarded by [lock]. */
    private var authorStored: Boolean = false

    /** How far a claim reaches past a turn's mints; see [MINT_LEASE]. Set once, at construction. */
    private var mintLease: Long = MINT_LEASE

    /** Does nothing outside a test; see the internal constructor. Set once, at construction. */
    private var beforeMaterialise: () -> Unit = {}

    // The lock guards 'log' and every derived field below. No suspend calls are
    // made inside the locked section — Cbor encode/decode and the CRDT mutations
    // are pure (non-suspending). The store write is performed outside the lock on
    // the encoded snapshot.
    //
    // An explicit reentrant lock is the repo policy for scope-owning types:
    // correctness must hold under a real multi-threaded dispatcher, not just the
    // test dispatcher. limitedParallelism(1) confinement is BANNED — see CLAUDE.md.
    private val lock = reentrantLock()

    /**
     * Serializes one **write turn** — build the turn's actions under [lock], then apply them to
     * [store] — so that a turn's actions reach the store in the order they were built.
     *
     * [lock] alone cannot give that. It is a thread-blocking primitive, so it is released the
     * instant the actions are built and every `store.write` in [commit] runs outside it. Two
     * overlapping turns therefore build in one order and land in another, and the CRDT's own
     * convergence does not rescue the store, because a turn's write does not *merge* into a key —
     * it **overwrites** it:
     *
     * - the **active-segment write** carries that whole segment, so a turn whose bytes were
     *   encoded first and land last silently discards the other turn's records. [export] has
     *   already returned [ExportResult.Success] for them, which is the one thing this class
     *   promises never to do (see "Key inversion"). Measured, not argued: before this mutex, 32
     *   concurrent exports on a real thread pool recovered **zero** of the eight records the
     *   exporter still held.
     * - the **index write** carries the whole layout, so a stale one drops the segment numbers a
     *   fresher one had just added. With no key-enumeration API a segment the index stops naming
     *   is unreachable and unsweepable forever.
     * - a [StoreAction.Sweep] is ordered behind its **own** turn's covering write, and nothing
     *   ordered it against another turn's. A delete could therefore land on a segment whose
     *   covering floor a stale active-segment write had just overwritten away — precisely the
     *   inversion [retireSupersededSegments] names as the unsafe order, reached without inverting
     *   anything *within* a turn.
     *
     * Building **inside** the same critical section that applies is what makes build order and
     * apply order the same order by construction rather than a property to be maintained. It also
     * closes the window the deferred retirement move opened: a turn cannot read [sealedSegments]
     * between another turn's [retireSupersededSegments] and its [applyRetirement], so a segment
     * number cannot be staged for retirement twice.
     *
     * **Do not narrow this to [commit] alone.** It looks equivalent and holds the lock for less
     * time, and it is wrong twice: two turns would still build in one order and acquire in
     * another, and a turn could still build all its actions while another turn's commit is
     * in flight — which is the double-staging window verbatim.
     *
     * The narrow form is not wrong everywhere, and the sibling makes the distinction checkable.
     * [WarpSpanExporter] holds its coroutine `Mutex` over the durable section **alone** and is
     * correct, *because* it re-encodes the latest state inside that section — its bytes are
     * derived after the mutex is held, so no write it makes can be stale (#1053). This class
     * cannot borrow that argument: [commit] is handed bytes that were encoded before it was
     * called, over field mutations ([applyTurn], [windowPass], the segment number
     * [adoptRemoteSegment] reserves) that are already applied. Re-deriving inside [commit] is not on
     * offer either — a turn is an ordered sequence of writes across several keys, and an
     * interleaved turn has already moved the fields those writes describe. So: one write, a
     * narrow mutex; several keys' writes built from mutated state, the whole turn.
     *
     * `anExportDoesNotBuildItsBatchWhileAnotherExportsCommitIsInFlight`
     * (`WarpLogRecordExporterConcurrencyTest`) is what pins the narrow form out, and the
     * observable it uses is the log rather than the store. A double-stage is idempotent at every
     * step ([applyRetirement] filters, `removeAll` and `remove` no-op, and a repeat delete of an
     * absent key is a no-op), so it leaves no trace on [store] to assert on — but the *in-memory*
     * insert a second turn performs while the first is parked in `store.write` is visible through
     * [snapshot] immediately. One property is still unasserted: the residual reorder between
     * build order and acquire order shrinks from one store write wide to a few instructions wide,
     * which a stress loop does not reach.
     *
     * A [Mutex] and not [lock] because a turn suspends — holding a thread-blocking lock across
     * `store.write` would park a dispatcher thread for the length of an I/O. It is a real
     * mutual-exclusion primitive, not `limitedParallelism(1)` confinement: this type owns no scope
     * and no dispatcher, and stays correct on a multi-threaded one. Named `writeMutex` rather than
     * the sibling's `ioMutex` deliberately: the two cover different spans, and `ioMutex` would name
     * exactly the narrower one the paragraphs above ban.
     *
     * **Acquisition order is [writeMutex] then [lock], never the reverse.** [snapshot] takes only
     * [lock], and [commit] takes [lock] briefly while holding this one.
     *
     * The cost has two halves and only one of them is free. **Export against export** was never
     * genuinely concurrent: every one of them rewrites the *same* active-segment key, so
     * overlapping only decided which of them won, and queueing them changes nothing but the word
     * for it. **Merge against export** is a real new serialization: a [merge] does an O(remote)
     * CRDT join and writes a whole adopted segment, and every [export] now waits behind that — on
     * the logging hot path, where the capture edge above this exporter (`CapturingAppender` in
     * `:kuilt-otel-logging`) is a bounded queue that drops the oldest events once it fills. A
     * gossiping replica therefore pays for this mutex in log events. It is still the right trade —
     * the alternative is a store that silently discards records [export] has already returned
     * [ExportResult.Success] for — but it is a trade, not free.
     */
    private val writeMutex = Mutex()

    private var log: Rga<LogRecord> = Rga.empty()

    // ── Derived state, threaded forward across export() calls ────────────────
    //
    // All three are functions of `log` alone and were recomputed from it on every
    // export. That is pure waste in this access pattern: `Rga` is immutable, so
    // `insertAllAfter` hands back a NEW instance whose `sequence` lazy is cold —
    // meaning a full `computeSequence()` (a groupBy plus a sortedDescending per
    // sibling group) ran once per exported record, plus two more O(N) passes for
    // the eviction gate and the tail filter. Maintaining them incrementally makes
    // the common (non-evicting) export path touch the sequence not at all.
    //
    // Every write to `log` must update these in the same locked section. The three
    // events that move them out from under the cache — a DROP_OLDEST eviction that
    // empties the log, a merge whose remote inserts sort after the local tail, and a
    // recover() that replaces the log wholesale — are pinned by
    // WarpLogRecordExporterTailCacheTest. Eviction is the *only* thing that can remove
    // an element on the export path, and it only ever removes a leading prefix of the
    // visible sequence, so no export can invalidate `tail` while the log is non-empty.
    // An eviction that empties it needs no reset either: every eviction is paired with an
    // admitted insert, and applyTurn sets `tail` to that insert after committing both.

    /**
     * Predecessor for the next append: the last visible element, or [RgaId.HEAD] when empty.
     *
     * Visible, not last: a merged run of another author's tombstones that sorts after it stays
     * behind every later export, which is the residue the class KDoc describes (#3528).
     */
    private var tail: RgaId = RgaId.HEAD

    /** Number of visible (non-tombstoned) records in [log] — the eviction gate. */
    private var visibleCount: Int = 0

    /**
     * Evictions since the last [windowPass]. One of the two things that make a pass due —
     * see [windowPassDue], and [windowPass] for why passes are grouped rather than
     * per-eviction.
     */
    private var evictionsSincePass: Int = 0

    /**
     * Which [DROP_REPORT_INTERVAL]-wide bucket of `dropped + refused` [reportDropsPeriodically]
     * has already spoken for. Guarded by [lock] — both call sites run inside the turn-building
     * `lock.withLock` block.
     *
     * **Starts at `-1`, not `0`.** At `0` the first bucket compares equal to the initial value,
     * so nothing would be logged until drop number [DROP_REPORT_INTERVAL] — an exporter that
     * drops 800 records would then log **nothing, ever**, while an operator who never polls
     * [health] sees no evidence of loss. That is exactly the silent-loss inversion (#1860) this
     * summary line exists to prevent. At `-1` the *first* drop reports, then once per bucket.
     */
    private var lastDropReport: Long = -1L

    /**
     * How many summary lines [reportDropsPeriodically] has actually emitted. Guarded by [lock].
     *
     * Exists so [lastDropReport]'s `-1` seed is *pinned* rather than merely argued for. The seed
     * is the difference between reporting the first drop and reporting nothing until drop
     * [DROP_REPORT_INTERVAL], and it is invisible to every assertion on exporter output.
     * Counting emissions is what makes a `-1` → `0` mutation go red.
     *
     * Note that observing the *seed* is not enough: `lastDropReport == 0` holds after one drop
     * under **both** seeds. The count is the discriminator.
     *
     * `internal` for test verification only, following [Rga.insertsById]'s precedent; nothing in
     * production reads it.
     *
     * **This is not the precedent to copy for a new claim about log volume.** An earlier version of
     * this KDoc said the module "cannot capture its own logger output"; that is false, and the
     * counter is weaker than what it stands in for — it witnesses the *decision to report*, so it
     * keeps reading `1` after somebody deletes the line it exists to prove was emitted. A jvmTest
     * attaching a logback `ListAppender` to this file's logger asserts the emission itself; see
     * `WarpLogRecordExporterFailureReportingTest`, and `:kuilt-otel-tap`'s `JoinCodeNotLoggedTest`
     * before it. Nothing here is JVM-specific — the code under test is `commonMain` (#2237).
     */
    internal var dropSummariesEmitted: Int = 0
        private set

    // Maps recordId → RgaId of the Insert op, so that re-export is a no-op.
    // Mutated in place on export()/eviction and rebuilt from the op-log on recover().
    private val seenIds: MutableMap<ByteString, RgaId> = mutableMapOf()

    // A MutableStateFlow owns no CoroutineScope, so the health surface adds no
    // scope ownership to this type. `update {}` is an atomic CAS loop — a real
    // thread-safe primitive, not dispatcher confinement (repo policy).
    // ── Persisted segments ───────────────────────────────────────────────────
    //
    // Guarded by `lock`, like everything above. Only the segment NUMBERS are held —
    // the ops live in `log`, and the segments are how it is persisted.
    //
    // When all merged state has been persisted, the segments' union `piece`s to `log`;
    // failed turns can leave additional live state without a durable copy. Even when all
    // writes succeed the op-sets need not be equal: a windowed-away `Insert` leaves `log`
    // but stays in whichever SEALED segment it landed in until that segment is
    // retired, so the raw union is a strict superset. What makes recovery exact is that the
    // union is taken with `Rga.piece`, which merges the floor and the retained `Compact`s the
    // active segment carries and re-purges those ops under them. Every write path preserves the
    // `piece` form: a pass's covering state rides in the active-segment write, and a segment is
    // retired only once durable coverage (including this turn's preceding writes) covers every
    // op it holds. `log` alone is not evidence of that coverage after a failed merge.
    //
    // A number leaves `sealedSegments` in exactly one way: it moves to `retiringSegments`,
    // which is the on-disk ledger's in-memory mirror, and is deleted from there. It is never
    // simply forgotten — there is no key-enumeration API, so a segment the index stops naming
    // altogether is unreachable and unsweepable forever. A segment that could not be read at
    // startup is recorded as SegmentContent.Pinned and so keeps its place here, which is what
    // keeps a transient read failure costing one segment's records for one run rather than
    // deleting them.

    /**
     * Suppression recovered from disk or carried by acknowledged segment writes. Guarded by
     * [lock]. Unlike [log], this never absorbs an unacknowledged remote merge: that adopt can
     * be abandoned and swept, so its Compact ids cannot authorize deletion of another segment.
     * Stores only the floor and ids, never a second copy of the log's records.
     */
    private var durableSuppression = Suppression()

    private class Suppression(
        val floor: VersionVector = VersionVector.EMPTY,
        val compacted: Set<RgaId> = emptySet(),
    ) {
        fun plus(other: Suppression): Suppression = Suppression(
            floor.ceilWith(other.floor),
            // Rewriting an active segment must not copy the entire durable id history again.
            if (compacted.containsAll(other.compacted)) compacted else compacted + other.compacted,
        )

        companion object {
            fun of(segment: Rga<LogRecord>): Suppression =
                Suppression(segment.compactedBelow, segment.compactedIds)
        }
    }

    private val sealedSegments: MutableList<Long> = mutableListOf()

    /**
     * What is positively known about each sealed segment's content — see [SegmentContent].
     *
     * A number **absent** from this map is a segment nothing is known about. [retirableSegments]
     * iterates *these entries*, never [sealedSegments], so an unknown segment is not a candidate
     * at all rather than a candidate whose (missing, therefore empty) content trivially passes
     * every test.
     */
    private val sealedContents: MutableMap<Long, SegmentContent> = mutableMapOf()

    /**
     * The sweep ledger — segments already retired out of [sealedSegments], or adopted segments
     * whose write failed and so never entered it ([abandonAdopt]), whose keys are not yet
     * confirmed deleted. Mirrors [LogSegmentIndex.retired]; see it for the crash argument.
     */
    private val retiringSegments: MutableList<Long> = mutableListOf()

    /**
     * Segment numbers whose refused delete has already been reported — see [sweep], which both
     * reads and writes this to decide whether a failure is news. Guarded by [lock].
     *
     * Bounded by [retiringSegments]: a number is added only while it is on the ledger and removed
     * the moment its delete succeeds, so this cannot outgrow the ledger it shadows. It is
     * deliberately **not** persisted — a restart is a change of circumstance, and re-reporting once
     * per exporter instance is the behaviour a reader of the log wants, pinned by
     * `WarpLogRecordExporterFailureReportingTest`.
     */
    private val reportedSweepFailures: MutableSet<Long> = mutableSetOf()
    private var activeSegment: Rga<LogRecord> = Rga.empty()

    /**
     * The [activeSegment] instance the store is known to hold under [activeNumber]'s key. Guarded
     * by [lock].
     *
     * [activeSegment] holds ops no key carries exactly when it is **not this instance**
     * ([activeSegmentUnwritten]). A turn admits its records into [activeSegment] before its write,
     * so a turn that ends without that write landing — refused, cancelled in [publishApplied], or
     * failed while its actions were being built — leaves records in memory alone. The next turn
     * over the same records is a dedup hit or a no-op merge, and before #3350 both returned
     * `Success` with no write.
     *
     * An identity rather than a dirty flag, because of which way a mistake fails. A flag has to be
     * set at every site that changes [activeSegment], and a site that forgets is a silent loss. Here
     * every change makes a new [Rga] instance, since `Rga` is immutable, so a forgotten site makes
     * the segment look unwritten and costs one redundant write. Only the sites that *know* the
     * store holds the segment assign this: a returned [StoreAction.CommitActive], and the four that
     * install a segment whose key reads back as the same content ([applyRoll], [install],
     * [adoptNumberingOnly], and this initializer — an absent key reads as empty).
     */
    private var durableActive: Rga<LogRecord> = activeSegment

    /**
     * This replica's highest seq the store holds, with every seq below it: the seq high-water an
     * index may claim ([LogSegmentIndex.seqHighWater]). Guarded by [lock]; it only rises.
     *
     * Raised only once a segment write has returned ([StoreAction.CommitActive],
     * [StoreAction.CommitAdopt]), to the seq that segment carries, and by recovery to what the index
     * it read already claimed. Never to [log]'s own seq, which counts what a turn has minted into
     * memory before any key holds it. What an index claims past this is [mintClaim]'s, and only a
     * claim write carries it.
     */
    private var durableSeqHighWater: Long = 0L

    /**
     * The seq and lamport an index on disk has claimed for this replica's mints, and so the
     * highest of each a restart can mint past. Guarded by [lock]; it only rises.
     *
     * **Every id this exporter mints lies at or below both, before it is minted** (#3452). A turn
     * publishes its ops to [appliedOps] before its write, and [snapshot] shows them as soon as they
     * are in [log], so a record whose write never lands can already be held elsewhere. A restart
     * that minted from what the keys hold would hand its id out again, to a different record:
     * measured, the two records then carried one identical `RgaId`, and a union kept one of them.
     * So [exportTurn] first writes an index claiming past every id it can mint ([claimMintsAhead]),
     * and recovery raises the log to the claim it reads back.
     *
     * Raised only once the write carrying it has returned, and by recovery to what it read. Every
     * index write restates it ([encodeIndex]), so a later one cannot lower the claim on disk below
     * an id already minted.
     */
    private var mintClaim: MintClaim = MintClaim.NONE

    /**
     * The highest claim any index write has carried, landed or not. Guarded by [lock]; it only
     * rises, and it is at least [mintClaim].
     *
     * Every index write restates this rather than [mintClaim] ([encodeIndex]). A claim write the
     * store reports refused may still have landed — a store's own timeout cancels the call, not the
     * write — and the turn then mints under it. Restating only the confirmed claim would let the
     * next index write lower the claim on disk below those ids. And the turn's leading index write,
     * which restates this, becomes a second attempt at a refused claim ([StoreAction.CommitClaim]).
     */
    private var claimAttempted: MintClaim = MintClaim.NONE

    private var activeNumber: Long = 0
    private var activeOpCount: Int = 0
    private var nextSegmentNumber: Long = 1

    /**
     * Whether the store holds an index matching [sealedSegments]/[activeNumber].
     *
     * Cleared on any failed turn, so the next attempt rewrites it: a partially
     * applied turn can have left the index naming segments that were never written.
     */
    private var indexPersisted: Boolean = false

    /**
     * Whether [log] may hold a merged remote's ops that no segment on disk carries. Guarded by
     * [lock]; set only inside [mergeTurn], and read and cleared there and in [exportTurn].
     *
     * A merge joins the remote into [log] before its adopted segment is written, so a merge whose
     * turn then failed leaves those ops in memory alone. A retry of that same merge, the usual
     * next step for gossip, changes nothing in memory, and without this it would be skipped as
     * a no-op and return `Success` for ops no key holds (#3317). An export's active-segment write
     * does not carry them.
     *
     * A merge turn sets it before it changes [log]. A turn that finds it set adopts the **whole**
     * merged [log] rather than its own remote, so whichever merge comes next, a retry of the failed
     * one or any other, carries the stranded ops; any successful merge turn then clears it. One
     * refused merge therefore costs one extra adopt of the whole log, which is pinned on disk if
     * the log carries an `RgaOp.Compact`. It no longer costs an adopt per merge until restart, as
     * it did when only a turn that had found the flag clear could clear it (#3349).
     *
     * **An export turn with a dedup hit outside the active segment adopts the whole log too.** The
     * stranded ops' ids are in [seenIds], so a local export of one of those records is a dedup
     * hit, and a dedup hit is a claim that the record is on disk. While this is set that claim may
     * be false, so the turn carries the whole log and its success clears the flag (#3384).
     * Dropping the ids from [seenIds] instead would re-admit the record beside the merged copy, two
     * records with one id. A hit on an insert the active segment holds is exempt: that is the
     * retry of this exporter's own unwritten turn, and the active-segment write carries it, so it
     * does not pay a whole-log write a size-limited store would refuse on every retry (see
     * [activeSegmentInsertIds]).
     */
    private var logHoldsUncarriedMerge: Boolean = false

    private val healthState = MutableStateFlow(ExporterHealth())

    /**
     * Whether a durable-write outage is currently **open** — i.e. a refused store write has already
     * been reported and the store has not taken a write since. Set by [commit]'s failure arm and
     * cleared by its success arm; nothing else touches it.
     *
     * ## Why this is not [ExporterHealth.consecutiveFailures]
     *
     * It was, and that was wrong (#2237). [failure] counts **every** export failure, but only
     * [commit] reports one: the three buffer-update sites ([exportTurn], [mergeTurn], [clearTurn])
     * fail before any store call and log their own line. So the counted population is strictly
     * larger than the reported one, and keying the report on the streak lets a member of the
     * difference *pre-empt* it. A gossiped remote whose CRDT join throws opens a streak of 1; the
     * store then starts refusing writes; every later export sees a non-zero streak and the
     * `"durable write failed"` line is never emitted **at all** for that outage, because nothing
     * succeeds to reset the streak. Not "once per outage" but zero per outage — worse than the
     * per-attempt noise the fix replaced, because the log then points at the wrong subsystem
     * while `health.lastFailure` quietly carries the store's exception.
     *
     * A latch owned by the one function that performs durable writes makes the two populations the
     * same set by construction. That is the property; nothing re-derives it from a counter whose
     * scope can drift again.
     *
     * ## Concurrency
     *
     * A [MutableStateFlow], not an `atomicfu` `atomic()`: the atomicfu **Gradle plugin** is not
     * applied in this build (the dependency is present for the multiplatform `locks` API only), so
     * an atomic *field* would be untransformed. [MutableStateFlow.compareAndSet] is a real
     * lock-free CAS on every target, and it is already this file's primitive for [healthState] —
     * never dispatcher confinement, per repo policy.
     *
     * [writeMutex] serializes whole turns, so today two [commit]s cannot overlap; the CAS is what
     * keeps this correct without depending on that. **Exactly one racing thread reports**: the
     * failure arm reports only when it wins `false → true`, and a loser is by definition looking at
     * an outage someone has already announced.
     *
     * The reset is a plain unconditional write rather than a CAS, and the asymmetry is deliberate.
     * The only interleaving it admits is a success landing between a failure's CAS and the next
     * failure's, which costs **one duplicate line** for a store that really did take a write in
     * between — a repeat is honest there. The shape that must not happen is the reverse: a latch
     * left `true` against a healthy store, which would silence the *next* outage entirely. An
     * unconditional write cannot lose, so it cannot leave the latch open.
     */
    private val durableWriteOutage = MutableStateFlow(false)

    /**
     * Out-of-band health for this exporter — see [ExporterHealth].
     *
     * `export()` reports a failed durable write in its return value, but on the
     * logging path every caller discards it, so a stalled exporter had no way to
     * say so (#1860). Read [kotlinx.coroutines.flow.StateFlow.value] for a
     * point-in-time answer to "has this accepted anything since process start?",
     * or collect the flow to alarm on a stall.
     */
    public val health: StateFlow<ExporterHealth> = healthState.asStateFlow()

    private companion object {
        /** The pre-#1860 single-blob key. Read once, migrated, then deleted forever. */
        private val LEGACY_KEY = StoreKey("otel.logs")

        /** The segment the legacy blob is adopted into, verbatim, by the migration. */
        private const val LEGACY_SEGMENT = 0L

        private val INDEX_KEY = StoreKey("otel.logs.idx")

        /** Holds a [LogAuthor]. Read only with an index that decodes; without one the log is lost, and its author with it. */
        private val AUTHOR_KEY = StoreKey("otel.logs.author")
        private const val SEGMENT_KEY_PREFIX = "otel.logs.seg."
        private val cbor = Cbor { alwaysUseByteString = true }
        private val logSerializer = Rga.wireSerializer(LogRecord.serializer())
        private val indexSerializer = LogSegmentIndex.serializer()

        private fun segmentKey(number: Long) = StoreKey("$SEGMENT_KEY_PREFIX$number")

        /**
         * The most ops one record can add to the active segment: its `Insert`, plus the
         * `Remove` of the record it evicted under [BufferPolicy.DROP_OLDEST].
         */
        private const val OPS_PER_RECORD = 2

        /**
         * How many drops-plus-refusals between summary lines — one line per buffer-worth of
         * churn at [DEFAULT_MAX_LOG_RECORDS].
         *
         * Coarse on purpose: the *number* is the signal and it lives on [health]; this line only
         * has to be frequent enough to be noticed and rare enough not to become the thing being
         * reported.
         */
        private const val DROP_REPORT_INTERVAL = 10_000L
    }

    /** A seq and a lamport this replica may mint up to; see [mintClaim]. */
    private data class MintClaim(val seq: Long, val lamport: Long) {
        fun covers(other: MintClaim): Boolean = seq >= other.seq && lamport >= other.lamport

        fun atLeast(other: MintClaim): MintClaim = MintClaim(maxOf(seq, other.seq), maxOf(lamport, other.lamport))

        /** Both counters raised by [by], stopping at [Long.MAX_VALUE] rather than wrapping. */
        fun plus(by: Long): MintClaim =
            MintClaim(seq.plusOrNull(by) ?: Long.MAX_VALUE, lamport.plusOrNull(by) ?: Long.MAX_VALUE)

        companion object {
            val NONE = MintClaim(0L, 0L)
        }
    }

    /** One durable-store mutation. */
    private sealed interface StoreAction {
        /** Write [bytes] under [key]. */
        class Put(val key: StoreKey, val bytes: ByteArray) : StoreAction

        /**
         * Write the index [bytes], which claim [claim], and only once that write has returned raise
         * [mintClaim] to it. The bytes restate the layout as it stands, so the write also leaves the
         * index current.
         */
        class CommitClaim(val bytes: ByteArray, val claim: MintClaim) : StoreAction

        /**
         * Write [segment]'s [bytes] under [key], and only once that write has returned, advance durable
         * suppression, record [segment] as what the store holds ([durableActive]), and raise
         * [durableSeqHighWater] to [seqHighWater], the seq [segment] carries for this replica.
         */
        class CommitActive(
            val key: StoreKey,
            val bytes: ByteArray,
            val suppression: Suppression,
            val segment: Rga<LogRecord>,
            val seqHighWater: Long,
        ) : StoreAction

        /**
         * The **commit point** of a retirement: write [bytes] — an index naming [numbers] under
         * [LogSegmentIndex.retired] — and, only once that write has *returned*, move [numbers]
         * out of [sealedSegments]/[sealedContents] and onto [retiringSegments].
         *
         * The in-memory move being an effect of this action rather than of building the turn is
         * what upholds the one invariant the delete path rests on: **a number appears in an
         * on-disk `retired` list only after a write carrying its covering state was confirmed
         * durable.** [retiringSegments] is what every later [encodeIndex] reads, so a move applied
         * while the turn was still being built would let the *next* turn's leading index write —
         * which is emitted **before** that turn's [activeSegmentWrite] — publish a retirement
         * whose covering write never landed. [loadPersistedState] then sweeps it with no check,
         * and records a recovery could still have read are gone.
         *
         * That is not a theoretical window. A quota-bound store fails **large** writes while small
         * ones succeed (`IndexedDbDurableStore` does): the segment blob is ~123 KB at
         * [DEFAULT_LOG_SEGMENT_OPS] and the index is tiny, so such a store refuses exactly the
         * covering write and accepts exactly the ledger write, indefinitely.
         */
        class CommitRetirement(val bytes: ByteArray, val numbers: List<Long>) : StoreAction

        /**
         * The **commit point** of a roll: write [bytes] — an index naming [sealing] under
         * [LogSegmentIndex.sealedSegments] and [opening] as [LogSegmentIndex.active] — and, only
         * once that write has *returned*, apply the same move in memory ([applyRoll]).
         *
         * Same shape and same reason as [CommitRetirement]: a layout change becomes real in
         * memory only after the write that publishes it has returned. The write it depends on is
         * this turn's [activeSegmentWrite], queued and applied earlier, and [commit] stops at
         * the first failure — so a refused segment write leaves the segment **un-sealed** and the
         * next turn rewrites the same key.
         *
         * Sealing while the turn was still being *built* was wrong twice, and both harms are
         * reachable through the same store shape [CommitRetirement] names — a quota-bound store
         * that refuses **large** writes while small ones succeed:
         *
         * - **A stranded `Compact`.** A roll fires inside a *retiring* turn only when a foreign
         *   author's dots forced the pass to mint an [RgaOp.Compact] (this replica's own dots fold
         *   into the floor and only shrink the segment). In exactly that turn, a refused
         *   [activeSegmentWrite] leaves the segment sealed in memory as [SegmentContent.Pinned]
         *   while its key on disk still holds the *pre-pass* bytes without the `Compact` — and
         *   nothing ever rewrites a sealed key. In-memory `log.compactedIds` still covered those
         *   foreign ids, and retirement then read `log`, so a later pass judged the merge-adopted
         *   segment holding their `Insert`s retirable and swept it. Neither the ops nor anything
         *   suppressing them survived the restart, and a peer re-admitted them on the next
         *   [merge] — `droppingTheSegmentCarryingACompactReAdmitsAForeignAuthorsRecord`'s harm,
         *   reached without deleting anything a rule forbids deleting. Retirement now judges only
         *   against `durableSuppression` plus this turn's queued writes, and a refused write
         *   credits neither, so that sweep is blocked a second way.
         * - **Permanently pinned phantom segments.** Under sustained segment-write refusal the
         *   small index write keeps succeeding while every segment write fails, so each
         *   [segmentOps] operations sealed a number whose key was never written. On the next start
         *   [readSegment] finds no key, the segment is recorded [SegmentContent.Pinned], and it
         *   is never retirable — **forever, on every subsequent start**. A transient condition
         *   made the bounded-key-count claim permanently false.
         */
        class CommitRoll(
            val bytes: ByteArray,
            val sealing: Long,
            val content: SegmentContent,
            val opening: Long,
        ) : StoreAction

        /**
         * The **commit point** of an adopted segment: write [bytes] — the remote's op-log, or
         * this replica's whole merged log on the first merge, or deduplicating export, after a
         * failed merge —
         * under [number]'s key and, only once that write has *returned*, seal [number] into the
         * layout in memory with [content] ([applyAdopt]).
         *
         * Same rule as [CommitRetirement] and [CommitRoll], and the store shape that breaks the
         * build-time form is the same one: a quota-bound store refuses the large segment blob and
         * accepts the small index write. Sealed at build time, the number stayed in
         * [sealedSegments] after the refusal; the failed turn leaves the index dirty, so the next
         * turn's leading index write published a key that was never written, and every later start
         * read it back as [SegmentContent.Pinned] — never retirable, forever (#2186).
         *
         * The index write naming [number] still goes **first**, as a plain [Put]: see
         * [adoptRemoteSegment] for why that order, and what a crash between the two leaves.
         *
         * A **failed** write — refused, or cancelled, whose bytes may have landed anyway — puts
         * [number] on the retirement ledger instead ([abandonAdopt]), so it is named and swept
         * rather than orphaned or read back as a phantom.
         *
         * [seqHighWater] is the seq the adopted log carries for this replica; [durableSeqHighWater]
         * rises to it once the write returns.
         */
        class CommitAdopt(
            val number: Long,
            val bytes: ByteArray,
            val content: SegmentContent,
            val suppression: Suppression,
            val seqHighWater: Long,
        ) : StoreAction

        /**
         * Best-effort delete of retired segment [number]'s key.
         *
         * Always ordered **after** the [CommitRetirement] whose index named [number] under
         * [LogSegmentIndex.retired] — earlier in this same turn, or in an earlier turn (or an
         * earlier *process*) for a number whose delete was refused and is being retried. That
         * ledger write is itself ordered after the [activeSegmentWrite] carrying the state that
         * supersedes [number], and [commit] applies a turn's actions strictly in order and stops
         * at the first failed write, so both orderings are enforced by construction rather than by
         * remembering to keep them.
         *
         * The startup counterpart in [loadPersistedState] deletes with no ordering of its own —
         * it sweeps [LogSegmentIndex.retired] before it reads anything. It is sound for a
         * different reason, one turn's ordering alone would not give it: [CommitRetirement] is the
         * only thing that can **extend** that list with a number that was ever sealed, so any such
         * number the next process finds there was already covered by a write that landed first.
         * (Every other index write *restates* the list — a leading `Put(INDEX_KEY, encodeIndex())`
         * writes those same numbers out again, which is free; it is the number appearing for the
         * first time that has to be covered.) The one exception is an abandoned adopt
         * ([abandonAdopt]), which a leading index write *does* publish for the first time — sound
         * because that number was never sealed: no record under it was ever acknowledged durable.
         */
        class Sweep(val number: Long) : StoreAction

        /**
         * Delete [LEGACY_KEY], and fail the turn if the store refuses. Only [clearTurn] emits it,
         * last, after the writes and sweeps that forget the records in the segments.
         *
         * Unlike [Sweep], this is not best-effort. A legacy blob can outlive its migration, and
         * an index that later stops decoding falls back to it ([migrateBehindUndecodableIndex]),
         * which loads it verbatim. The floor and the deletes that made this replica forget lived
         * in segments the lost index named, so a blob still there would bring back records the
         * app cleared. A clear that returns [ExportResult.Failure] here is retried by its caller,
         * as any failed clear is, until the key is gone.
         */
        data object ForgetLegacy : StoreAction
    }

    /**
     * The retirement half of one turn: the actions that carry it to disk, and the numbers those
     * actions will move onto the ledger **if** the ledger write lands.
     *
     * [staged] is deliberately not applied to any field here. It is threaded to the other index
     * write a turn can carry ([rollActiveSegment]), which has to project it — that write is
     * encoded while the turn is built, so without the projection it would name a segment the
     * [StoreAction.CommitRetirement] queued just above it has already retired, undoing the ledger.
     */
    private class PendingRetirement(val staged: List<Long>, val actions: List<StoreAction>) {
        companion object {
            val NONE = PendingRetirement(emptyList(), emptyList())
        }
    }

    /**
     * What this exporter positively knows about one sealed segment's content.
     *
     * Retirement **deletes a key**, so it may act only on positive evidence that every record
     * the segment holds is already superseded. This type exists so that "read, and it holds
     * nothing" and "never read" are *different values* rather than the same empty collection.
     * A `sealedContents[n].orEmpty().all { … }` test is vacuously `true` for a segment whose
     * content could not be read, which would turn a transient I/O error into the permanent
     * destruction of a user's telemetry — and there is no `orEmpty()` to write here, because
     * [retirableSegments] draws its candidates from this map's entries rather than looking
     * numbers up in it.
     */
    private sealed interface SegmentContent {
        /**
         * The segment was read (or authored) **in full**: [ids] is every `Insert`/`Remove` id it
         * holds, and it carries no [RgaOp.Compact]. The only case retirement can act on.
         *
         * An empty [ids] means "read, and it holds no records" — genuinely retirable, and a
         * different *value* from having no entry at all. Keeping those two apart is the whole
         * point of the type.
         */
        class Ids(val ids: Set<RgaId>) : SegmentContent

        /**
         * Positively decided **not** retirable, for the lifetime of this exporter instance.
         * Two reasons reach it, and both mean keep:
         *
         * - the segment carries an [RgaOp.Compact], which nothing prunes and whose loss would
         *   revoke [Rga]'s "once compacted, always compacted" guarantee; or
         * - its content could not be read or summarised, and unknown content must mean keep.
         *
         * Holds no ids on purpose: a segment retirement can never act on must not pin an id set
         * in memory for the life of the process.
         */
        data object Pinned : SegmentContent
    }

    /** Everything [recover] reconstructs from the store, before it is installed. */
    private class RecoveredState(
        val log: Rga<LogRecord>,
        val sealedSegments: List<Long>,
        val sealedContents: Map<Long, SegmentContent>,
        /** Ledger entries whose delete has **not** yet been confirmed; still owed. */
        val ledger: List<Long>,
        /** Whether the decoded index named any [LogSegmentIndex.retired] number at all. */
        val ledgerDirty: Boolean,
        val activeNumber: Long,
        val activeSegment: Rga<LogRecord>,
        val nextSegmentNumber: Long,
        /**
         * Where minting stands: the index's [LogSegmentIndex.lamportHighWater] and
         * [LogSegmentIndex.seqHighWater], raised to [log]'s own. [log] is not raised to them yet;
         * installing it does that, before anything can mint.
         */
        val lamportHighWater: Long,
        val seqHighWater: Long,
        /** Who writes [log] from here on. */
        val author: ReplicaId,
        /** Whether the store names [author] already, or it is the plain [replica], which needs no naming. */
        val authorStored: Boolean,
    )

    /**
     * What one read of the persisted state found. The split that matters is the last two arms: a
     * store that **refused** a call leaves what is on disk unknown, while bytes that came back and
     * did not **decode** are known to be bad.
     */
    private sealed interface Load {
        /** Nothing was ever persisted. */
        data object Absent : Load

        class Found(val state: RecoveredState) : Load

        /** Bytes came back and did not decode. Bad data, so the exporter starts fresh (#1860). */
        class Undecodable(val cause: Throwable) : Load

        /**
         * The store refused a call recovery needed, a store-minted cancellation included. The
         * index names every segment and the store cannot list keys, so nothing may be written
         * until a read succeeds: an index written now would name only what this run invents.
         */
        class Refused(val cause: Throwable) : Load
    }

    /** Whether a write turn may run, or first owes a read of the persisted state. */
    private sealed interface PersistedRead {
        /** Read, absent, or undecodable and started fresh. Turns write. */
        data object Settled : PersistedRead

        /**
         * The last read was [Load.Refused], the [refusals]-th in a row. A turn reads again first,
         * and fails while it is refused, unless it falls in the next [skipTurns] turns: those fail
         * with [cause] without touching the store (#3404).
         */
        class Owed(val cause: Throwable, val refusals: Int, val skipTurns: Int) : PersistedRead {
            /** This window with one skipped turn spent. */
            fun skipped(): Owed = Owed(cause, refusals, skipTurns - 1)

            companion object {
                /**
                 * The state after a refused read whose predecessor was [prior]: one more refusal in
                 * a row, `k`, and a window of `2^k − 1` turns. `k` stops at [SATURATED_REFUSALS],
                 * which is the window's one cap.
                 */
                fun after(prior: PersistedRead, cause: Throwable): Owed {
                    val refusals = minOf(((prior as? Owed)?.refusals ?: 0) + 1, SATURATED_REFUSALS)
                    return Owed(cause, refusals, (1 shl refusals) - 1)
                }

                /**
                 * Where `k` stops, so the longest run of turns that refuse without reading is
                 * `2^6 − 1 = 63`, reached on the sixth refusal in a row. A long outage pays one read
                 * per 64 turns, so under 2% of drained batches wait out the store's timeout. The
                 * price is on the far side of the outage: a store that heals inside a window is
                 * seen up to 63 turns late, and each of those turns drops its batch. The drain is
                 * opportunistic and one turn is about one batch, so the worst case is 63 dropped
                 * batches after the heal. It is not bounded in time: how long those 63 turns take
                 * is however often the app logs.
                 */
                private const val SATURATED_REFUSALS = 6
            }
        }
    }

    /**
     * Settled at construction, so an exporter over a fresh store that never calls [recover] writes
     * as it always has. Guarded by [lock]; [recover] sets it, and each write turn re-reads it under
     * [writeMutex].
     */
    private var persistedRead: PersistedRead = PersistedRead.Settled

    /**
     * Recover persisted log state from [store]. Call once at startup, before any call to
     * [export] **or [merge]**, and never concurrently with either.
     *
     * Rebuilds the dedup map from the op-log so that re-export of previously
     * persisted records remains a no-op after a process restart.
     *
     * If no persisted state exists, the exporter starts with an empty log, under a new id
     * (*The id its records are written under*, above).
     *
     * Deliberately **not** serialized by [writeMutex], unlike [export] and [merge]. Mutual
     * exclusion here would order the store writes while suggesting a safety it cannot deliver: an
     * un-recovered exporter's segment numbering starts at its construction defaults, so a [merge]
     * that runs before this returns allocates a segment number the persisted index already uses
     * and overwrites a live key — whichever order the two are serialized in. What makes a
     * pre-recovery call unsafe is the numbering, not the interleaving, so the fix is the contract
     * on this line rather than a lock.
     *
     * **Never throws.** The caller installs log capture *after* awaiting this, so a propagating
     * failure here means capture is never installed at all: the exporter goes silently dead for
     * the whole process lifetime, on every launch, with nothing written and nothing logged (#1860).
     * What a failure costs instead depends on its kind:
     *
     * - **An undecodable entry** is bad data. The exporter starts fresh, under a new id.
     * - **A refused store call** — a throw, or a `CancellationException` the [store] mints at this
     *   live caller from its own `withTimeout` — leaves what is on disk unknown. The exporter
     *   **fails closed**: an [export], [merge] or [clear] reads again first, or, inside the backoff
     *   window below, refuses without reading, and returns [ExportResult.Failure] and writes nothing
     *   while the read is refused. The first read that
     *   succeeds installs the persisted log and that turn runs. Starting fresh here instead wrote
     *   an index naming only segment 0 over an index this run never read, and the store cannot
     *   list keys, so every other segment was lost (#3384).
     *
     *   The re-reads back off, counted in turns: after `k` refused reads in a row the next
     *   `min(2^k − 1, 63)` turns fail the same way without touching the store, so a long outage
     *   costs one store read per 64 turns rather than one per drained batch (#3404). This call is
     *   an explicit request, so it **always reads**, window or not. A read that lands, here or in a
     *   turn, closes the window and resets `k`. One refused here counts toward `k` like any other.
     *   Always reading is not an invitation to call it again to retry: the contract above stands,
     *   once and never beside a turn, and the turns do the retrying.
     *
     * Each guard asks `currentCoroutineContext().ensureActive()` before treating a throw as a
     * refusal, so a cancellation of the caller's own job still propagates (#3384).
     */
    public suspend fun recover() {
        val read = readPersistedState()
        if (read is PersistedRead.Owed) {
            logger.error(read.cause) {
                "otel.logs: persisted state could not be read; every write turn fails until a read succeeds"
            }
            recordRecoveryFailure(read.cause)
        }
    }

    /**
     * Read the persisted state, install what it found, and record whether writes may now run.
     * Shared by [recover] and the read a write turn owes after a refusal ([afterPersistedRead]).
     */
    private suspend fun readPersistedState(): PersistedRead {
        val load = try {
            loadPersistedState()
        } catch (cause: Throwable) {
            // Every store call below is guarded where it is made and classified there, so what
            // reaches this arm threw outside the store: treated as bad data, as it always was.
            currentCoroutineContext().ensureActive()
            Load.Undecodable(cause)
        }
        when (load) {
            Load.Absent -> Unit
            is Load.Found -> installRecovered(load.state)
            is Load.Undecodable -> {
                logger.error(load.cause) { "otel.logs: persisted state could not be decoded, starting fresh" }
                recordRecoveryFailure(load.cause)
            }
            // One more refusal in a row, so a longer window; see PersistedRead.Owed.after.
            is Load.Refused -> return lock.withLock {
                PersistedRead.Owed.after(persistedRead, load.cause).also { persistedRead = it }
            }
        }
        // Any read that lands closes the window and resets the count of refusals.
        lock.withLock { persistedRead = PersistedRead.Settled }
        return PersistedRead.Settled
    }

    /**
     * Run [turn], unless the last read of the persisted state was refused: then read again first,
     * or, inside the backoff window, refuse without reading, and while that read is still refused
     * return [refused] of the turn's [ExportResult.Failure] without running the turn. Must hold
     * [writeMutex].
     *
     * The turn never starts, and a refused read returns before recovery deletes anything, so a
     * refused read writes, deletes and mutates nothing. (A refused *migration* write is the one
     * shape that writes: each retry rewrites its idempotent copy of the legacy blob.) That is what
     * lets the read that heals install the persisted log wholesale: nothing in memory is newer.
     * The refusal is logged once, by [recover]; each refused turn counts on [health] and logs at
     * debug, as a store that stays unreadable would otherwise log once per export.
     *
     * A turn inside a refusal's window ([PersistedRead.Owed.skipTurns]) skips the read and refuses
     * as a refused read does: a [ExportResult.Failure] of the last refusal's cause, counted the same
     * way, with no store call at all (#3404). With no store call it would not notice the caller's
     * own cancellation, so it asks: a cancelled caller is cancelled here as a read's `ensureActive`
     * cancels it, and spends no turn of the window.
     */
    private suspend inline fun <T> afterPersistedRead(refused: (ExportResult) -> T, turn: () -> T): T {
        val owed = lock.withLock { persistedRead } as? PersistedRead.Owed
        if (owed != null && owed.skipTurns > 0) {
            currentCoroutineContext().ensureActive()
            // A compare, not a blind store: if anything replaced the window between the read above
            // and here, this turn spends nothing of the new one.
            lock.withLock { if (persistedRead === owed) persistedRead = owed.skipped() }
            logger.debug { "otel.logs: persisted state was refused; this turn skips the read and writes nothing: ${owed.cause}" }
            return refused(failure(owed.cause))
        }
        if (owed != null) {
            val read = readPersistedState()
            if (read is PersistedRead.Owed) {
                logger.debug { "otel.logs: persisted state is still unreadable, so this turn writes nothing: ${read.cause}" }
                return refused(failure(read.cause))
            }
            logger.info { "otel.logs: persisted state read after a refusal; writes resume" }
        }
        return turn()
    }

    /** Install a [Load.Found] state, starting fresh on the records alone if that throws. */
    private fun installRecovered(recovered: RecoveredState) {
        // The in-memory swap is guarded too: walking the recovered CRDT to derive
        // tail/visibleCount/seenIds must not propagate out of recover() any more
        // than the reads or the decodes may. The walk happens BEFORE the lock is
        // taken — it is a pure function of `recovered` and touches no field — so a
        // throw cannot leave `log` swapped with stale derived state. What runs
        // under the lock is only the assignment, which cannot throw. Segmented
        // recovery does strictly more work per key than the single blob did, so
        // keeping the split matters more here, not less.
        runCatchingCancellable {
            // Raised before anything can mint, so a sealed segment recovery could not read keeps
            // its ids: the next export mints past them rather than from what was read (#3410).
            // Raising past seqs the loaded log lacks leaves a hole, which the window's floor
            // crosses (windowPass); see LogSegmentIndex.seqHighWater.
            val raised = recovered.log.advanceClock(recovered.author, recovered.lamportHighWater, recovered.seqHighWater)
            beforeMaterialise()
            val entries = raised.entries()
            val suppression = Suppression.of(raised)
            lock.withLock { install(recovered, raised, entries, suppression) }
        }.onFailure { cause ->
            logger.error(cause) { "otel.logs: recovered state could not be installed, starting fresh" }
            // Start fresh on the RECORDS, never on the numbering. Leaving the segment
            // numbers at their construction defaults would have the next export write an
            // index naming only segment 0 and overwrite it, orphaning every other segment
            // permanently — there is no key-enumeration API to find them again. Adopting
            // the index's numbering and opening a segment beyond it keeps every existing
            // segment named and untouched, so the next clean start still recovers them.
            lock.withLock { adoptNumberingOnly(recovered) }
            recordRecoveryFailure(cause)
        }
    }

    /**
     * Read the segments the index names and union them back into one op-log, or
     * migrate the legacy single-blob entry if this is the first start on the
     * segmented format. [Load.Absent] when nothing has ever been persisted.
     *
     * [Rga.piece] is set union, so the order the segments are absorbed in does not
     * matter and absorbing one twice is harmless — which is what makes a partition
     * of the op-log across keys an exact, order-independent reconstruction.
     *
     * A refused index read is [Load.Refused], and a refused **sealed** segment read is not: the
     * index names a segment it could not read, so the segment stays named and the next start
     * reads it. Nothing names the index. Its ids stay taken too. A sealed segment can hold this
     * replica's newest ids — the one just sealed, at a roll, while the new active key is still
     * unwritten — and minting from what was read would hand them out again, so the next start's
     * union kept one record of each pair (#3410). The index carries the high-water instead
     * ([LogSegmentIndex.lamportHighWater]), and the recovered log is raised to it before anything
     * mints.
     *
     * A refused **active** segment read is [Load.Refused] too. The active segment is the key the
     * next export writes, so installing it as empty wrote over its records. Sealing it and opening
     * a new one does not help either: the ids minted next come from the loaded log, and the active
     * segment holds this replica's newest, so they would reuse its ids and the next start's union
     * would show neither record of a pair (#4743). The cost is the index's: a key the store refuses forever
     * stops log writes. An **undecodable** active segment is written over, since nothing in it was
     * readable.
     *
     * Both refusals return before any delete, which is what keeps a refused turn from mutating
     * anything; see [afterPersistedRead]. The active segment is therefore read first, ahead of the
     * legacy and ledger sweeps and the sealed segments.
     *
     * Every store call here must classify its own failure where it is made. Anything that
     * reaches [readPersistedState]'s outer catch is treated as [Load.Undecodable] and starts fresh.
     */
    private suspend fun loadPersistedState(): Load {
        val indexBytes = try {
            store.read(INDEX_KEY)
        } catch (cause: Throwable) {
            // The caller's own cancellation propagates; one the store minted is a refused read (#3384).
            currentCoroutineContext().ensureActive()
            return Load.Refused(cause)
        }
        // A blob from before the segments was written under the plain replica, and all of it is here.
        if (indexBytes == null) return migrateLegacyBlob(author = replica)
        val index = runCatchingCancellable { cbor.decodeFromByteArray(indexSerializer, indexBytes) }
            .getOrElse { cause -> return migrateBehindUndecodableIndex(cause) }
        // The active segment before anything else, so a refusal returns having deleted nothing
        // and costs a refused turn two reads, not one per segment.
        val active = when (val read = readSegment(index.active)) {
            is SegmentRead.Read -> read.segment
            SegmentRead.Absent -> Rga.empty()
            // Written over by the next export, which costs nothing readable here: no record in it
            // could be read. A peer that merged those records still holds their ids.
            is SegmentRead.Undecodable -> {
                logger.warn(read.cause) { "otel.logs: active segment ${index.active} does not decode; writing over it" }
                Rga.empty()
            }
            // The next export would write over it, and a fresh active segment beside it would
            // mint the very ids it holds. So the turns wait for it, as they do for the index.
            is SegmentRead.Refused -> return Load.Refused(read.cause)
        }
        val stored = when (val read = readAuthor()) {
            is AuthorRead.Refused -> return Load.Refused(read.cause)
            is AuthorRead.Landed -> read
        }
        // Only after the index has been read; see sweepLegacyKey for what its presence proves.
        sweepLegacyKey()
        // Finish any retirement a crash interrupted between the ledger write and the delete.
        // Idempotent: a key already gone deletes again as a no-op.
        val outstanding = index.retired.filterNot { number -> sweep(number) }

        // Nothing past this point may throw. Once the index has decoded, its numbering
        // is the only thing standing between a restart and renumbering onto segments
        // that are still live — so every per-segment step is guarded individually and
        // the segment list is adopted from the index verbatim, read failures included.
        var merged = Rga.empty<LogRecord>()
        val contents = mutableMapOf<Long, SegmentContent>()
        for (number in index.sealedSegments) {
            val read = readSegment(number)
            when (read) {
                is SegmentRead.Refused ->
                    logger.warn(read.cause) { "otel.logs: segment $number is unreadable; its records are not loaded this run" }
                is SegmentRead.Undecodable ->
                    logger.warn(read.cause) { "otel.logs: segment $number does not decode, dropping its records" }
                SegmentRead.Absent, is SegmentRead.Read -> Unit
            }
            val segment = (read as? SegmentRead.Read)?.segment
            val absorbed = if (segment == null) null else absorb(merged, segment, number)
            // Unknown content must mean KEEP, so this records Pinned rather than leaving a
            // lookup miss behind: a segment that could not be read must not be retirable, and
            // it stays named by the index so the next clean start can recover it. A segment whose
            // `absorb` threw is exactly as unknown — its ops are not in the union this run's
            // suppression state will be judged against, so recording its ids would let a later
            // pass find them all "covered" and delete a segment nothing here ever read.
            contents[number] = if (segment == null || absorbed == null) {
                SegmentContent.Pinned
            } else {
                contentOf(segment, number)
            }
            if (absorbed != null) merged = absorbed
        }
        val loaded = absorb(merged, active, index.active) ?: merged
        val unstored = lock.withLock { author }
        val author = authorOf(stored, loaded) ?: unstored
        val (lamportHighWater, seqHighWater) =
            highWaterOf(loaded, active, index.lamportHighWater, index.seqHighWater, author)
        return Load.Found(
            RecoveredState(
                log = loaded,
                sealedSegments = index.sealedSegments,
                sealedContents = contents,
                ledger = outstanding,
                ledgerDirty = index.retired.isNotEmpty(),
                activeNumber = index.active,
                activeSegment = active,
                // The index type guarantees `next` lies past every number it names, and its reader
                // repairs an index written before it did (see LogSegmentIndexSerializer).
                nextSegmentNumber = index.next,
                lamportHighWater = lamportHighWater,
                seqHighWater = seqHighWater,
                author = author,
                authorStored = author != unstored,
            ),
        )
    }

    /** What the store says of the log's author. */
    private sealed interface AuthorRead {
        /** [author] is what the key held. Without one, [undecodable] says whether the key held anything. */
        class Landed(val author: LogAuthor?, val undecodable: Boolean) : AuthorRead

        class Refused(val cause: Throwable) : AuthorRead
    }

    private suspend fun readAuthor(): AuthorRead {
        val bytes = try {
            store.read(AUTHOR_KEY)
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            return AuthorRead.Refused(cause)
        } ?: return AuthorRead.Landed(author = null, undecodable = false)
        return runCatchingCancellable { cbor.decodeFromByteArray(LogAuthor.serializer(), bytes) }.fold(
            onSuccess = { AuthorRead.Landed(it, undecodable = false) },
            onFailure = { cause ->
                logger.warn(cause) { "otel.logs: the log's author does not decode; writing under a new one" }
                AuthorRead.Landed(author = null, undecodable = true)
            },
        )
    }

    /**
     * Who goes on writing [log], whose index decoded, or `null` when it has to be a new author.
     *
     * Nothing [stored] means a build before #4768 wrote the log, under the plain [replica]: a build
     * that uses another author stores it before the index.
     *
     * An author made for another replica is not used, since that device may still write under it. Nor is
     * one that [log] shows no id of. An older build may have lost this author's log and begun its own, which leaves the
     * key behind, and the index then counts from too low.
     */
    private fun authorOf(stored: AuthorRead.Landed, log: Rga<LogRecord>): ReplicaId? {
        val known = stored.author
        return when {
            stored.undecodable -> null
            known == null -> replica
            known.replica == replica && log.seqHighWater(known.author) > 0L -> known.author
            else -> null
        }
    }

    /** Store [author], unless it is the plain [replica] or stored already. Throws what the store throws. Must hold [writeMutex]. */
    private suspend fun storeAuthor() {
        val owed = lock.withLock { author.takeIf { !authorStored && it != replica } } ?: return
        store.write(AUTHOR_KEY, cbor.encodeToByteArray(LogAuthor.serializer(), LogAuthor(replica, owed)))
        lock.withLock { authorStored = true }
    }

    /**
     * The highest of a high-water [lamport]/[seq] read from an index, [log]'s own clock and seq for
     * [author], and the [active] segment's. Guarded, since it runs past the point where
     * recovery may not throw: a throw keeps the index's pair, which covers every sealed segment it
     * names.
     *
     * The index's pair is needed for a sealed segment that was not read, and the active segment's
     * for its own ids, which the index may not cover yet (see [LogSegmentIndex.seqHighWater]).
     * [active] is read on its own as well as through [log] because [log] lacks it when absorbing
     * it threw.
     */
    private fun highWaterOf(
        log: Rga<LogRecord>,
        active: Rga<LogRecord>,
        lamport: Long,
        seq: Long,
        author: ReplicaId,
    ): Pair<Long, Long> =
        runCatchingCancellable {
            maxOf(lamport, log.lamport, active.lamport) to
                maxOf(seq, log.seqHighWater(author), active.seqHighWater(author))
        }.getOrElse { lamport to seq }

    /**
     * What an index that does not decode ([cause]) leaves to load: the legacy blob, if one is still
     * there, and otherwise nothing.
     *
     * A legacy key can outlive its migration, because the delete that follows the index write is
     * best-effort, and a store whose delete keeps failing leaves the blob in place start after
     * start. Starting fresh over that key wrote a segment 0 and an index over the migration's copy,
     * and the next start, finding an index, swept the blob it never read (#3404). So the migration
     * runs again: it copies the blob to segment 0 and writes a fresh index naming it, and what it
     * finds is what this returns. A refused legacy read fails closed, as it does with no index at
     * all; a blob that does not decode starts fresh.
     *
     * The records a later index named are not recovered either way; nothing names their segments
     * any more. So the undecodable index is reported even when the blob loads.
     *
     * **The high-water goes with the index** ([LogSegmentIndex.lamportHighWater]), and so does the
     * name of the log's author. Nothing says how far the lost segments counted, and a peer may hold
     * their records. So this run writes under a new [author], even when the blob loads
     * (#4768). The blob's own records are then another author's, and dropping them costs what
     * dropping a peer's does.
     *
     * **The blob loads verbatim, and that is a trade.** What made this replica forget its records
     * since the migration — the floor, the deletes, the `Compact`s — lived in segments the lost
     * index named. A [clear] deletes the blob for that reason, so cleared records do not come back.
     * Eviction does not: under [BufferPolicy.DROP_OLDEST] the blob's records may have been evicted
     * long ago, and this brings them back. That is accepted. Old logs the app never cleared coming
     * back is a smaller harm than losing logs nothing ever evicted.
     */
    private suspend fun migrateBehindUndecodableIndex(cause: Throwable): Load =
        when (val legacy = migrateLegacyBlob(lock.withLock { author })) {
            Load.Absent -> Load.Undecodable(cause)
            is Load.Found -> {
                logger.error(cause) { "otel.logs: index does not decode; recovered the legacy entry it superseded" }
                recordRecoveryFailure(cause)
                legacy
            }
            is Load.Undecodable, is Load.Refused -> legacy
        }

    /**
     * Delete the legacy key once an index is present. An index means one of two things: the
     * migration's index write landed, so the blob is copied into segment [LEGACY_SEGMENT]; or a
     * run already read the blob, found it undecodable, and started fresh. Either way no records
     * this exporter could load are in it. A blob the store refused to read never gets here,
     * because a refused read writes no index.
     *
     * Guarded on its own: a failed delete of known garbage must never cost the log.
     * This runs on every start, so a store whose `delete` throws would otherwise fail
     * recovery forever, on every launch — the exact silent-death shape #1860 is about.
     */
    private suspend fun sweepLegacyKey() {
        try {
            store.delete(LEGACY_KEY)
        } catch (cause: Throwable) {
            // The rest of recovery follows, so only this coroutine's own cancellation may end it;
            // one the store minted is a refused delete (#3384).
            currentCoroutineContext().ensureActive()
            logger.warn(cause) { "otel.logs: superseded legacy entry could not be deleted; retrying next start" }
        }
    }

    /**
     * Union [segment] into [into], or `null` if the union threw — so the caller can tell "absorbed
     * nothing" apart from "absorbed and it added nothing", which retirement has to know.
     */
    private fun absorb(into: Rga<LogRecord>, segment: Rga<LogRecord>, number: Long): Rga<LogRecord>? =
        runCatchingCancellable { into.piece(segment) }.getOrElse { cause ->
            logger.warn(cause) { "otel.logs: segment $number could not be absorbed, dropping its records" }
            null
        }

    /**
     * What one segment read found. [Refused] and [Undecodable] are apart for the active segment,
     * where they cost different things; see [loadPersistedState].
     */
    private sealed interface SegmentRead {
        /** No key. Expected, not corruption: see [readSegment]. */
        data object Absent : SegmentRead

        class Read(val segment: Rga<LogRecord>) : SegmentRead

        /** The bytes came back and did not decode. Nothing in them is readable. */
        class Undecodable(val cause: Throwable) : SegmentRead

        /** The store refused the read, a store-minted cancellation included. The key may hold records. */
        class Refused(val cause: Throwable) : SegmentRead
    }

    /**
     * Read one segment. Logs nothing on failure: what a failure costs is the caller's to say.
     *
     * Absence is **expected**, not corruption: the index is written before the
     * segment it allocates, so a crash in that window leaves the index naming a
     * segment that was never written.
     *
     * The [DurableStore.read] is inside the guard, not outside it. Recovery now
     * performs N reads where it used to perform one, so a single transient I/O error
     * on any one of them would otherwise fail the whole recovery — and a failed
     * recovery leaves the numbering at its construction defaults, so the next export
     * would write an index naming only segment 0 and overwrite it, orphaning every
     * other segment permanently in a format with no key-enumeration API to sweep them.
     * One bad read of a sealed segment costs that segment's records for this run alone. Its ids
     * are not minted again even when it holds this replica's newest: the index's high-water covers
     * them (#3410).
     *
     * The same holds for a `CancellationException` the store mints at this live caller: the
     * remaining segments follow, so `ensureActive` lets only this coroutine's own cancellation
     * through (#3384).
     */
    private suspend fun readSegment(number: Long): SegmentRead {
        val bytes = try {
            store.read(segmentKey(number))
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            return SegmentRead.Refused(cause)
        }
        if (bytes == null) {
            logger.debug { "otel.logs: segment $number is named by the index but absent" }
            return SegmentRead.Absent
        }
        return runCatchingCancellable { cbor.decodeFromByteArray(logSerializer, bytes) }
            .fold(onSuccess = { SegmentRead.Read(it) }, onFailure = { SegmentRead.Undecodable(it) })
    }

    /**
     * One-time migration off the pre-#1860 single-blob `otel.logs` key.
     *
     * The blob is adopted **verbatim** as segment [LEGACY_SEGMENT] and sealed, and a
     * fresh active segment is opened beside it — so the very next [export] writes only
     * that small new segment instead of rewriting the inherited log. It is deliberately
     * *not* split into [segmentOps]-sized pieces: splitting needs the individual ops,
     * and re-deriving them from the visible records would mint **new** op identities,
     * which would duplicate every record the next time this replica merged with a peer.
     *
     * The inherited segment is retired like any other **unless it carries an `RgaOp.Compact`**
     * — a pre-#1860 build that ever merged a compacted peer left one in its blob — in which
     * case it is pinned on disk forever, because dropping it would revoke [Rga]'s "once
     * compacted, always compacted" guarantee for the ids it names.
     *
     * Crash-safety rests on the write order: the legacy key stays authoritative until
     * the index — the commit point — is on disk. A crash before that leaves both, and
     * the next start re-runs the whole migration idempotently; a crash after it leaves
     * a stale legacy key that [loadPersistedState] deletes.
     *
     * A refused read or write is [Load.Refused], so no turn writes until the migration has run.
     * Starting fresh instead had the next export write an index of its own: over the copy in
     * segment [LEGACY_SEGMENT], and as proof to the next start that the legacy key, which no run
     * had read, was superseded (#3384). Past the index write, the legacy delete is best-effort,
     * as on every later start.
     */
    private suspend fun migrateLegacyBlob(author: ReplicaId): Load {
        val bytes = try {
            store.read(LEGACY_KEY)
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            return Load.Refused(cause)
        }
        if (bytes == null) return Load.Absent
        val recovered = runCatchingCancellable { cbor.decodeFromByteArray(logSerializer, bytes) }
            .getOrElse { cause -> return Load.Undecodable(cause) }
        // The blob's own clock: segment LEGACY_SEGMENT is sealed from the first write that names it,
        // so the index has to cover its ids from that write on.
        val index = LogSegmentIndex(
            sealedSegments = listOf(LEGACY_SEGMENT),
            active = LEGACY_SEGMENT + 1,
            next = LEGACY_SEGMENT + 2,
            lamportHighWater = recovered.lamport,
            seqHighWater = recovered.seqHighWater(author),
        )
        // Everything that can fail outside the store, before the commit point: nothing may throw
        // once the index is on disk.
        val indexBytes = cbor.encodeToByteArray(indexSerializer, index)
        val state = RecoveredState(
            log = recovered,
            sealedSegments = listOf(LEGACY_SEGMENT),
            sealedContents = mapOf(LEGACY_SEGMENT to contentOf(recovered, LEGACY_SEGMENT)),
            ledger = emptyList(),
            ledgerDirty = false,
            activeNumber = index.active,
            activeSegment = Rga.empty(),
            nextSegmentNumber = index.next,
            lamportHighWater = index.lamportHighWater,
            seqHighWater = index.seqHighWater,
            author = author,
            authorStored = true,
        )
        try {
            // First, as in every turn; see storeTurn. The plain replica needs no naming.
            if (author != replica) storeAuthor()
            store.write(segmentKey(LEGACY_SEGMENT), bytes)
            store.write(INDEX_KEY, indexBytes)
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            return Load.Refused(cause)
        }
        sweepLegacyKey()
        logger.info {
            "otel.logs: migrated the legacy single-blob entry (${bytes.size} bytes, " +
                "${recovered.size} visible records) into segment $LEGACY_SEGMENT"
        }
        return Load.Found(state)
    }

    /**
     * Keep [recovered]'s segment numbering but none of its records, after the records
     * could not be installed. A **fresh** segment is opened past everything the index
     * named, so no existing segment is written to. Must hold [lock].
     *
     * The ids stay taken as well as the numbers: [log] is raised to the recovered high-water, so
     * no id in a segment left on disk is minted again (#3410).
     */
    private fun adoptNumberingOnly(recovered: RecoveredState) {
        author = recovered.author
        authorStored = recovered.authorStored
        log = log.advanceClock(author, recovered.lamportHighWater, recovered.seqHighWater)
        // The index on disk already claims it, so restating it claims nothing new.
        durableSeqHighWater = maxOf(durableSeqHighWater, recovered.seqHighWater)
        mintClaim = mintClaim.atLeast(MintClaim(recovered.seqHighWater, recovered.lamportHighWater))
        sealedSegments.clear()
        sealedSegments.addAll(recovered.sealedSegments)
        // Never already there: LogSegmentIndex refuses an active number that is also sealed.
        sealedSegments += recovered.activeNumber
        // Records were NOT installed, so nothing is known about any segment's content and every
        // one of them is un-retirable for this run. Said as a map full of Pinned rather than as an
        // empty one: "absence is never a candidate" is a property of how retirableSegments happens
        // to iterate, whereas an explicit Pinned per sealed number is a property of the data.
        installSealedContents(emptyMap())
        retiringSegments.clear()
        retiringSegments.addAll(recovered.ledger)
        nextSegmentNumber = recovered.nextSegmentNumber
        activeNumber = nextSegmentNumber++
        activeSegment = Rga.empty()
        durableActive = activeSegment
        activeOpCount = 0
        indexPersisted = false
    }

    /** Install a [RecoveredState] and its already-materialized entries. Must hold [lock]. */
    private fun install(
        recovered: RecoveredState,
        raised: Rga<LogRecord>,
        entries: List<Pair<RgaId, LogRecord>>,
        suppression: Suppression,
    ) {
        author = recovered.author
        authorStored = recovered.authorStored
        log = raised
        // What the index read claimed, or more where a segment read holds more: on disk either way.
        durableSeqHighWater = maxOf(durableSeqHighWater, recovered.seqHighWater)
        // Read back from the store, so already durable: the claim the next turn must stay under.
        mintClaim = mintClaim.atLeast(MintClaim(recovered.seqHighWater, recovered.lamportHighWater))
        durableSuppression = suppression
        sealedSegments.clear()
        sealedSegments.addAll(recovered.sealedSegments)
        installSealedContents(recovered.sealedContents)
        retiringSegments.clear()
        retiringSegments.addAll(recovered.ledger)
        activeSegment = recovered.activeSegment
        durableActive = activeSegment
        activeNumber = recovered.activeNumber
        activeOpCount = opCountOf(recovered.activeSegment)
        nextSegmentNumber = recovered.nextSegmentNumber
        // A ledger the recovered index named is stale the moment its sweep lands, so leave the
        // index dirty and let the next turn rewrite it without the confirmed deletions.
        indexPersisted = !recovered.ledgerDirty
        installDerivedState(entries)
    }

    /**
     * Refill [sealedContents] so its keys are **exactly** [sealedSegments], taking what [known]
     * supplies and [SegmentContent.Pinned] for the rest. Must hold [lock], after
     * [sealedSegments] is set.
     *
     * The pairing is what makes retirement's vacuity hazard unrepresentable rather than merely
     * unwritten — see [retirableSegments]. Both recovery paths run through here so neither can
     * leave a sealed segment with no entry: an absent entry is the shape a future
     * `sealedContents[n] ?: SegmentContent.Ids(emptySet())` would read as "empty, therefore
     * retirable", and that reading deletes a user's telemetry on a transient read error.
     */
    private fun installSealedContents(known: Map<Long, SegmentContent>) {
        sealedContents.clear()
        sealedSegments.forEach { number -> sealedContents[number] = known[number] ?: SegmentContent.Pinned }
    }

    /**
     * Export one log record — the degenerate one-element case of [export].
     *
     * See that overload for the full contract; nothing about durability differs.
     * A one-record call still returns after its own durable write.
     */
    public suspend fun export(record: LogRecord): ExportResult = export(listOf(record))

    /**
     * Export a **batch** of log records: append them to the [Rga] and durably flush
     * to [store] as one write turn.
     *
     * Returns [ExportResult.Success] after the durable write, exactly as the
     * single-record overload does — **the durability contract is unchanged**. This is
     * not OpenTelemetry's `BatchLogRecordProcessor`, which trades a flush window for
     * amortisation; nothing here is held back in the hope more arrives. A batch is
     * whatever the caller already has in hand, and it is written before this returns.
     * What is amortised is the *fixed* cost of a turn — one CRDT append pass, one CBOR
     * encode of the active segment, one segment write — across however many records the
     * caller supplied, instead of paying it once per record (#2194).
     *
     * Records are admitted **in order**, and dedup and the buffer cap stay per-record
     * decisions: a [LogRecord.recordId] already exported (including earlier in this
     * same batch, and including across restarts after [recover]) is skipped, and a
     * record refused by the cap under [BufferPolicy.DROP_NEWEST] is not inserted.
     * Neither counts towards [ExporterHealth.accepted], which means *records durably
     * taken*.
     *
     * ## A batch may span more than one turn
     *
     * [segmentOps] bounds how many bytes one export rewrites, so a batch that would
     * overfill the active segment is split: each turn takes as many records as still
     * fit, writes, rolls, and the next turn continues. (The bound is *approximate* by
     * exactly one op: a [windowPass] runs after the records are admitted and can `piece`
     * one [RgaOp.Compact] into the active segment outside the turn's budget, so a turn
     * can end at `segmentOps + 1` before the roll seals it. That overshoot exists on the
     * per-record path today, and is bounded at one op either way.) The bound is on the
     * active segment, and one write sits outside it: **while a refused merge is uncarried**, a
     * turn that dedups against one of its records also adopts the whole log, once (#3384).
     *
     * Splitting means the batch is **not atomic**: an earlier turn's records are durable
     * even if a later one fails.
     *
     * **Every turn is attempted, even after one fails.** A failing turn has already
     * admitted its records to the in-memory log and to [activeSegment] before its write
     * was refused, so those records are *not* lost — the next successful
     * active-segment write carries them to disk (the same property
     * [retirableSegments] relies on). Abandoning the remainder of a batch would
     * therefore lose records that looping the single-record overload keeps: a
     * quota-bound store that refuses the ~123 KB segment write while accepting small
     * ones would drop everything after the first failed turn, permanently, on every
     * batch, for as long as the condition lasts. So the loop runs to the end and the
     * **first** [ExportResult.Failure] is returned once it does.
     *
     * **The exception is a persisted state still unread.** After a refused read in [recover],
     * a turn reads again before it admits anything, or, inside the backoff window, refuses without
     * reading. While the read is still refused or skipped, the turn admits nothing, and the rest
     * of the batch returns that [ExportResult.Failure] unadmitted.
     * Those records are **not** held anywhere: a caller that drops a failed batch, as
     * `CapturingAppender.drain` does, loses them. Re-exporting them is safe, because a record
     * whose id was already taken is skipped.
     *
     * A turn also never admits more than [maxRecords] records, so the eviction it
     * computes is always a prefix of what the buffer already held.
     *
     * An empty [records] is [ExportResult.Success] and touches neither the log nor the
     * store.
     *
     * **Never throws.** Every failure — a throwing [store], and also a failure inside
     * the in-memory CRDT insert, the eviction, or the CBOR encode — is returned as
     * [ExportResult.Failure] and reflected on [health]. The store is the failure this
     * method was originally written for, but it is not the only one reachable, and a
     * caller on the logging path cannot handle a thrown exception: it would surface
     * inside an application's own logging call (#1860).
     *
     * **A turn the insert refuses changes nothing.** Past the Lamport clock ceiling, which a
     * [merge] of a peer's clock near [Long.MAX_VALUE] can bring within reach, the insert throws
     * `ArithmeticException`. The turn then evicts, counts, writes and publishes nothing, and
     * returns that exception as the [ExportResult.Failure]'s cause (#3431). The clock never moves
     * back, so once it is at the ceiling every turn that would insert is refused this way.
     *
     * @sample us.tractat.kuilt.otel.sampleBulkExport
     */
    public suspend fun export(records: List<LogRecord>): ExportResult {
        var from = 0
        var firstFailure: ExportResult.Failure? = null
        while (from < records.size) {
            val outcome = writeMutex.withLock {
                // A refused or skipped read refuses the rest of the batch: the next call reads
                // again, or skips again inside the window.
                afterPersistedRead(refused = { TurnOutcome(consumed = records.size - from, result = it) }) {
                    exportTurn(records, from)
                }
            }
            val result = outcome.result
            if (firstFailure == null && result is ExportResult.Failure) firstFailure = result
            from += outcome.consumed
        }
        return firstFailure ?: ExportResult.Success
    }

    /** How far one [exportTurn] got, and how it ended. */
    private class TurnOutcome(val consumed: Int, val result: ExportResult)

    /**
     * One write turn over `records[from until …]`: decide the run, mutate the log
     * twice, build the turn's actions, then apply them. Must hold [writeMutex].
     *
     * Always consumes **at least one** record — otherwise [export]'s loop would not
     * terminate — even when the active segment is already at or past [segmentOps],
     * which a [recover] against a store written with a larger [segmentOps] can produce.
     */
    private suspend fun exportTurn(records: List<LogRecord>, from: Int): TurnOutcome {
        // Before anything is minted, so no id this turn mints is visible ahead of a claim past it.
        claimMintsAhead(records, from)
        var consumed = 0
        var accepted = 0
        var applied: List<RgaOp<LogRecord>> = emptyList()
        var carriesMerge = false
        val actions = runCatchingCancellable {
            lock.withLock {
                val admitted = ArrayList<LogRecord>()
                // Dedup within the batch as well as against the log: `seenIds` is not
                // updated until the inserts are minted below, so two copies of one id
                // inside a single batch would otherwise both be admitted.
                val pending = HashSet<ByteString>()
                var evictions = 0
                // Counted here and committed by applyTurn, with the rest of the turn: a turn the
                // insert refuses must not have counted anything (#3431).
                var refusals = 0
                // A dedup hit on an insert the active segment holds is carried by the
                // active-segment write: a merge never puts an insert there, so only a hit outside
                // it can be on a record a refused merge left in `log` alone. Read only while the
                // flag is set, and once per turn: the segment does not change until applyTurn.
                val activeInserts by lazy { activeSegmentInsertIds() }
                var dedupedOutsideActiveSegment = false
                while (from + consumed < records.size && fitsInTurn(consumed, evictions)) {
                    val record = records[from + consumed]
                    consumed++
                    val seen = seenIds[record.recordId]
                    if (seen != null) {
                        if (logHoldsUncarriedMerge && seen !in activeInserts) dedupedOutsideActiveSegment = true
                        continue
                    }
                    if (!pending.add(record.recordId)) continue
                    if (visibleCount + admitted.size - evictions < maxRecords) {
                        admitted += record
                        continue
                    }
                    // The `when` is exhaustive on purpose — a new [BufferPolicy] constant
                    // must not fall through to eviction on a public enum shared with
                    // [WarpSpanExporter].
                    when (bufferPolicy) {
                        // DROP_NEWEST refuses the incoming record, which is what "drop the
                        // newest" means here: at a full buffer the newest record is the one
                        // arriving. So this replica never authors a `Remove`, and the ops it
                        // contributes to the shared op-log are a downward-closed prefix — the
                        // property #2127's bound relies on for this policy. It bounds what is
                        // *emitted*, not what the buffer holds: [merge] can still push
                        // [visibleCount] past [maxRecords], after which this gate simply keeps
                        // refusing.
                        BufferPolicy.DROP_NEWEST -> {
                            refusals++
                            pending.remove(record.recordId)
                        }
                        BufferPolicy.DROP_OLDEST -> {
                            evictions++
                            admitted += record
                        }
                    }
                }
                accepted = admitted.size
                applied = applyTurn(admitted, evictions, refusals)
                // A dedup hit outside the active segment may be on an id a refused merge left in
                // `log` alone, so the turn carries the whole log, as the next merge would (#3384).
                // Built before the pass, in the order [mergeTurn] builds its own adopt.
                carriesMerge = logHoldsUncarriedMerge && dedupedOutsideActiveSegment
                val adopting = if (carriesMerge) adoptRemoteSegment(log) else null
                // Before pendingWrites(), never after: a pass rewrites `activeSegment`,
                // and the active-segment write pendingWrites() already owes is what
                // carries the resulting floor to disk.
                val windowed = windowPassDue() && windowPass()
                // A turn that changed nothing owes nothing. The single-record path
                // returns EARLY on a dedup hit and on a DROP_NEWEST refusal, so both
                // cost ZERO store writes — a property export()'s KDoc states outright,
                // and one a batched turn silently drops unless it is restored here.
                // Without this guard a DROP_NEWEST exporter at a full buffer rewrites
                // the whole ~123 KB active segment on every drain cycle while accepting
                // nothing, forever; and an anti-entropy caller re-exporting an
                // already-exported page pays a segment rewrite per turn for a no-op.
                //
                // "Changed nothing" is about the store, not this turn, though. A dedup hit is
                // usually the retry of a turn whose write never landed, and its record is then in
                // `activeSegment` alone; returning Success without writing it is #3350.
                when {
                    // The adopt's leading writes stand in for pendingWrites()' index write, and for
                    // its active-segment write unless the pass has moved the segment since.
                    adopting != null -> adopting.actions + flushActiveSegment(retire = windowed, adopting = adopting)
                    admitted.isEmpty() && evictions == 0 && !windowed && !activeSegmentUnwritten() -> emptyList()
                    else -> pendingWrites(retire = windowed)
                }
            }
        }.getOrElse { cause ->
            logger.error(cause) {
                "WarpLogRecordExporter: buffer update failed for a batch of ${records.size - from} record(s) " +
                    "starting at ${records.getOrNull(from)?.recordId}"
            }
            return TurnOutcome(consumed = maxOf(consumed, 1), result = failure(cause))
        }
        // BEFORE the durable write, deliberately — see [AppliedOpSink]. If the write never lands,
        // the sink still holds the record. If it lands but reports failure, both may hold it;
        // publishing here makes no claim about the store's eventual outcome.
        publishApplied(applied)
        // Nothing to write, so nothing to report: an all-dedup or all-refused turn is
        // Success with no durable write and no movement on `accepted`, exactly as the
        // single-record path's two early returns were.
        if (actions.isEmpty()) return TurnOutcome(consumed = consumed, result = ExportResult.Success)
        val result = commit(actions) { cause ->
            logger.error(cause) {
                "WarpLogRecordExporter: durable write failed for a batch of $accepted record(s)"
            }
        }
        // The whole log landed, so every op a merge put in it is on disk.
        if (carriesMerge && result is ExportResult.Success) lock.withLock { logHoldsUncarriedMerge = false }
        return TurnOutcome(
            consumed = consumed,
            result = if (result is ExportResult.Success) success(accepted) else result,
        )
    }

    /**
     * Make sure an index on disk claims past every id the turn over `records[from …]` can mint
     * before it mints them, so none of them is in [log], in [snapshot] or on its way to
     * [appliedOps] ahead of a claim a restart is bound to mint past (#3452). Must hold
     * [writeMutex], and runs before the turn takes [lock] to mint.
     *
     * The turn mints at most one id per record [seenIds] does not already hold, and at most
     * [maxRecords] ([fitsInTurn]), each one seq and one lamport past the last. While the claim
     * reaches half a [MINT_LEASE] past that, this writes nothing, and a turn that can mint
     * nothing never writes. Otherwise it writes the index with the claim raised a whole lease past
     * it. A turn the insert will refuse at the clock ceiling writes nothing either (#3431).
     *
     * **Best effort, and that is the residual.** A refused claim does not refuse the turn: the turn
     * mints, publishes and attempts its write as before, so a store that refuses every write still
     * hands each record to [appliedOps] before refusing it, as [AppliedOpSink] promises. The ids
     * such a turn mints are covered by the next claim that lands: the turn's own leading index
     * write tries again ([claimAttempted]), and the next turn to mint claims from [log]'s counters.
     *
     * **What stays open is deterministic, not a coincidence.** Recovery leaves no headroom: the log
     * is raised to the claim it read, so the first turn of every incarnation must write a claim
     * before its mints are covered. A process that restarts inside an outage that refuses the index
     * write too, as a full disk crash-looping the app does, therefore mints `claim + 1` on every
     * incarnation without a claim behind it. Each such record that escapes, to a sink or a peer,
     * shares its dot with the next incarnation's (#3521). `WarpLogRecordExporterEscapedDotTest` pins that
     * behaviour as it stands.
     */
    private suspend fun claimMintsAhead(records: List<LogRecord>, from: Int) {
        val claim = lock.withLock {
            val mints = records.subList(from, records.size).asSequence()
                .filter { it.recordId !in seenIds }
                .take(maxRecords)
                .count()
                .toLong()
            if (mints == 0L) return
            // Past the ceiling the insert refuses the turn, which must then have written nothing.
            val seq = log.seqHighWater(author).plusOrNull(mints) ?: return
            val lamport = log.lamport.plusOrNull(mints) ?: return
            val needed = MintClaim(seq, lamport)
            if (mintClaim.covers(needed.plus(mintLease / 2))) return
            claimAttempted = claimAttempted.atLeast(mintClaim).atLeast(needed.plus(mintLease))
            StoreAction.CommitClaim(encodeIndex(), claimAttempted)
        }
        // Not through [commit]: a refused claim is not a refused export, so it neither counts on
        // [health] nor opens the outage latch. The turn's own write reports the outage.
        val swept = mutableListOf<Long>()
        val outcome = attemptStoreTurn(listOf(claim), swept)
        // A refused index write may have landed in part, so the next turn rewrites it.
        lock.withLock { ledgerSwept(swept, turnFailed = outcome.isFailure) }
        outcome.onFailure { cause ->
            logger.debug { "WarpLogRecordExporter: the index write claiming the next ids was refused; minting anyway: $cause" }
        }
    }

    /**
     * Whether a turn that has already taken [consumed] records and owes [evictions]
     * tombstones may take one more without breaching [segmentOps]. Must hold [lock].
     *
     * A record costs at most two ops in the active segment — its `Insert`, plus the
     * `Remove` of whatever it evicted — so the bound is checked against the worst case
     * rather than the actual eviction count, which is not known until the record has
     * been admitted. That makes the turn slightly conservative while the buffer is
     * still filling (no evictions yet, so the segment ends half-full and the next turn
     * continues into it); it never makes it wrong.
     *
     * Also caps a turn at [maxRecords] records, which is what lets [applyTurn] evict a
     * *prefix* of the existing buffer rather than having to evict records the same turn
     * just inserted. That cap is what makes [Rga.removeFirst]'s `require` unreachable
     * from here: the last eviction a turn can owe needs `admitted >= maxRecords - 1`
     * while `consumed < maxRecords`, which forces the eviction count to stop exactly at
     * the pre-turn [visibleCount].
     *
     * **The bound is on the record-driven ops only.** A [windowPass] runs *after* the
     * records are admitted and `piece`s its delta into [activeSegment], which can mint
     * one [RgaOp.Compact] outside this budget — so a turn can end at `segmentOps + 1`
     * before [flushActiveSegment] rolls it. That overshoot is bounded at one op and
     * exists identically on the per-record path today; it is named here so the
     * "[segmentOps] is a ceiling" claim is not read as exact.
     */
    private fun fitsInTurn(consumed: Int, evictions: Int): Boolean {
        if (consumed >= maxRecords) return false
        if (consumed == 0) return true
        return activeOpCount + consumed + evictions + OPS_PER_RECORD <= segmentOps
    }

    /**
     * Apply one turn's decisions to [log] in **two** CRDT mutations — the whole point
     * of the batch. Must hold [lock].
     *
     * ## Build both, then commit both
     *
     * Both mutations are built on locals ([planEviction], then [Rga.insertAllAfter] over its
     * result), and **no field is written until both have returned**. That is what makes a turn the
     * insert refuses change nothing. Since #3429 the insert throws `ArithmeticException` rather
     * than carry the Lamport clock or seq past [Long.MAX_VALUE], and a log reaches the ceiling
     * through [merge], whose join takes the larger clock, so one peer op near it is enough. In the
     * old order (evict, commit, insert) a refused `DROP_OLDEST` turn had already dropped records in
     * memory, counted them on [health], put their tombstones in [activeSegment] and freed their
     * [seenIds], then returned [ExportResult.Failure] without publishing any of it (#3431). The
     * order is the guarantee, rather than a ceiling check ahead of the eviction, because a check
     * covers only the failure it names.
     *
     * The active segment's next value is built on a local as well, since folding the turn's ops
     * into it is [Rga.apply]. So everything after the three builds is assignment and counting, and
     * a refused turn mutates nothing by construction: no call into [Rga] follows the first field
     * write. Keep it that way. The counts go last, after every field the turn moves.
     *
     * Eviction always removes a prefix of what the buffer already held, so nothing this turn
     * inserts can be evicted by it ([fitsInTurn] caps the turn at [maxRecords]). Both halves go
     * through [Rga]'s bulk mutators, so each pays one `ops + newOps` copy and one cache build for
     * the run instead of one per record, and the RGA sequence is materialised once rather than
     * once per eviction.
     *
     * [refusals] is the turn's `DROP_NEWEST` cap refusals, counted here with the rest for the same
     * reason: a refused turn counts nothing, and its retry counts them once.
     *
     * ## One way this is not *bit*-identical to the per-record loop
     *
     * It is unreachable at the production [DEFAULT_MAX_LOG_RECORDS] and does not change
     * the visible sequence, but "indistinguishable from the loop" is exact at the [Rga]
     * level and only *observationally* exact here, so it is written down.
     *
     * - **A record re-arriving in the same turn that evicts it is skipped.** [seenIds]
     *   is read at admission time, before this function runs, so a batch containing a
     *   record whose id the same turn is about to evict finds it still present and skips
     *   it; the loop would evict first and then re-admit. Contrived, and arguably the
     *   better answer.
     *
     * Returns the operations it applied — the evictions' tombstones first, then the inserts, in
     * the order they were applied — for [publishApplied] to hand to the [AppliedOpSink]. The
     * concatenation is per *turn*, not per record, and is noise beside the CBOR encode of the
     * active segment the same turn performs.
     */
    private fun applyTurn(admitted: List<LogRecord>, evictions: Int, refusals: Int): List<RgaOp<LogRecord>> {
        val eviction = planEviction(evictions)
        // After `tail` even when this turn's eviction tombstones it, which it does whenever the
        // eviction takes the whole buffer. A tombstone is still a position, and appending after
        // it keeps the log one chain in arrival order, which is the order [idsOutsideWindow]
        // cuts in. After HEAD instead, the run sorted AHEAD of every older tombstone, the cut
        // never reached them, and an export-only log at `maxRecords = 1` grew without bound (#3522).
        val after = tail
        // The one call that can refuse, with nothing committed yet.
        val (newLog, inserts) = (eviction?.log ?: log).insertAllAfter(replica = author, after = after, values = admitted)
        val applied = (eviction?.removes ?: emptyList()) + inserts
        // The tombstones and inserts ride in the active segment, and folding them in is a CRDT
        // mutation too, so it is built here, on a local, with the other two.
        val newActiveSegment = withOps(activeSegment, applied)
        // ── Commit: assignments and counts only. Nothing below calls into Rga or can refuse. ──
        // With no eviction and no insert, newLog is `log` and newActiveSegment is `activeSegment`.
        log = newLog
        activeSegment = newActiveSegment
        activeOpCount += applied.size
        if (eviction != null) commitEviction(eviction)
        if (inserts.isNotEmpty()) {
            tail = inserts.last().id
            visibleCount += inserts.size
            inserts.forEach { insert -> seenIds[insert.value.recordId] = insert.id }
        }
        // Counted last, once every field the turn moves has moved.
        if (eviction != null) recordDrops(eviction.count)
        if (refusals > 0) recordRefusals(refusals)
        return applied
    }

    /** The oldest visible records tombstoned on a copy of [log], with nothing committed. */
    private class Eviction(
        val log: Rga<LogRecord>,
        val removes: List<RgaOp<LogRecord>>,
        val evicted: List<LogRecord>,
    ) {
        val count: Int get() = evicted.size
    }

    /**
     * Tombstone the [count] oldest visible records on a copy of [log], writing no field. `null`
     * when [count] is zero. Must hold [lock]; [commitEviction] applies the result.
     *
     * The ids are read **before** the removal, off the instance whose [Rga.sequence]
     * `removeFirst` is about to walk, so the lazy is computed once for both.
     */
    private fun planEviction(count: Int): Eviction? {
        if (count <= 0) return null
        // The leading `count` VISIBLE ids, taken off `sequence` LAZILY. [Rga.entries] would
        // build two eager Θ(N) lists here and then discard all but `count` of them — ≈0.18 ms
        // per record at [DEFAULT_MAX_LOG_RECORDS], measured on an iPhone XS (#2219). `sequence`
        // is already warm on this instance: `removeFirst` below walks the same lazy.
        //
        // This is Θ(leading tombstones + count), NOT Θ(count): eviction tombstones accumulate
        // at the HEAD of `sequence`, and [windowPassDue] only clears them once per [maxRecords]
        // evictions, so the walk skips up to that many before it finds the first visible id.
        // Still strictly less than the full pass it replaces, and one Θ(N) list allocation
        // rather than three — `removeFirst` retains the third (its `visibleSequence()`), which
        // is why this cuts the term rather than removing it.
        val tombstoned = log.tombstones
        val evicted = log.sequence.asSequence()
            .filter { id -> id !in tombstoned }
            .take(count)
            .map { id -> log.valueAt(id) }
            .toList()
        val (newLog, removes) = log.removeFirst(count)
        return Eviction(newLog, removes, evicted)
    }

    /**
     * Commit a [planEviction]'s bookkeeping. Must hold [lock]. It writes fields and throws nothing,
     * and [applyTurn] calls it only once the insert it pairs with, and the active segment carrying
     * both, have been built and assigned. [recordDrops] counts the drops after it.
     *
     * Every drop is **counted** on [ExporterHealth.dropped] — exactly, per record, with a
     * rate-limited summary line for a reader who never polls health ([reportDropsPeriodically]).
     * It is no longer logged individually, and the per-record `recordId`/`body` correlation
     * against a backend's log index is deliberately gone with it: at [DEFAULT_MAX_LOG_RECORDS]
     * the buffer is full permanently, so *every* exported record evicts one and that line was a
     * per-record narration of a ring buffer doing what it is configured to do — on the export
     * hot path, where it was measured (#2218).
     *
     * [applyTurn] publishes the tombstones. A tombstone is content — a record of a record having
     * been *removed*, which any consumer replaying the operation stream needs to see the same
     * removal the live replica saw. It is a compaction record, which this never mints, that says
     * something was *forgotten*.
     */
    private fun commitEviction(eviction: Eviction) {
        // The log and the active segment are [applyTurn]'s to assign: the tombstones are ops like
        // any other, so they ride in the active segment it built. They hide the records; they
        // reclaim nothing by themselves. Each evicted record's own `Insert` — body and all — stays
        // in whichever segment it landed in until a window pass suppresses it and that segment is
        // retired.
        val count = eviction.count
        eviction.evicted.forEach { record -> seenIds.remove(record.recordId) }
        visibleCount -= count
        evictionsSincePass += count
    }

    /** Count [count] [BufferPolicy.DROP_OLDEST] evictions. Must hold [lock]; see [commitEviction]. */
    private fun recordDrops(count: Int) {
        healthState.update { it.copy(dropped = it.dropped + count) }
        reportDropsPeriodically()
    }

    /**
     * Hand [ops] to [appliedOps], and swallow whatever it does about it.
     *
     * A sink is a side channel: it must not be able to fail an export, because a caller on the
     * logging path cannot handle one and the record really was applied. Called with neither [lock]
     * nor a store write in flight, and **before** the turn's durable write — see [AppliedOpSink].
     *
     * **Whose cancellation is it?** The durable write follows this call, so a sink's failure must
     * not skip it. A sink can throw a `CancellationException` at a caller whose job is alive — its
     * own `withTimeout` expiring, say — and `runCatchingCancellable`, which this used until #3350,
     * rethrew that one too: the export then escaped as a cancellation, wrote nothing, and its
     * caller completed as cancelled with no trace. `ensureActive` tells the two apart. It throws
     * only when this coroutine really is cancelled, and that cancellation propagates, leaving the
     * turn's records in [activeSegment] alone; [activeSegmentUnwritten] is what makes the next turn
     * write them.
     */
    private suspend fun publishApplied(ops: List<RgaOp<LogRecord>>) {
        if (ops.isEmpty()) return
        try {
            appliedOps.published(ops)
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(cause) { "WarpLogRecordExporter: the applied-op sink threw; the export is unaffected" }
        }
    }

    /**
     * Count [count] [BufferPolicy.DROP_NEWEST] refusals. Must hold [lock].
     *
     * Named for what it *does* rather than for the decision it records: it no longer logs, and a
     * name like `refuse` reads as the refusal itself and invites a log line back onto the path
     * this exists to keep quiet. The count lands on [ExporterHealth.refused]; the periodic
     * summary is shared with eviction because both are the same cap doing the same job.
     */
    private fun recordRefusals(count: Int) {
        healthState.update { it.copy(refused = it.refused + count) }
        reportDropsPeriodically()
    }

    /**
     * Say out loud, at most once per [DROP_REPORT_INTERVAL] drops, that the buffer is
     * recycling — so the loss is not silent for a consumer who never reads [health].
     * Must hold [lock].
     *
     * Counted rather than timed: this type owns no [kotlin.time.Clock], and a wall-clock
     * read per eviction is exactly the kind of per-record cost this change exists to remove
     * (the same argument [ExporterHealth]'s KDoc already makes about `lastFailure`). The
     * interval is deliberately coarse — the *number* is the signal and it is on [health];
     * this line only has to be frequent enough to be noticed and rare enough not to be the
     * thing being reported.
     *
     * Level is `info`, not `warn`: a cap behaving exactly as configured is not a warning.
     */
    private fun reportDropsPeriodically() {
        // ONE read of the flow — both fields off one snapshot, so the bucket cannot straddle
        // a concurrent update and report a total neither value ever had.
        val health = healthState.value
        val total = health.dropped + health.refused
        val bucket = total / DROP_REPORT_INTERVAL
        if (bucket == lastDropReport) return
        lastDropReport = bucket
        dropSummariesEmitted++
        logger.info {
            "WarpLogRecordExporter: buffer cap ($maxRecords) recycling under $bufferPolicy — " +
                "$total record(s) dropped or refused so far. This is the cap doing its job; read " +
                "ExporterHealth.dropped / .refused for the running totals."
        }
    }

    /**
     * Read a snapshot of the current in-memory [Rga] for gossip / anti-entropy.
     *
     * The returned [Rga] reflects all records exported since the last [recover]
     * or process start, minus any the buffer cap evicted ([BufferPolicy.DROP_OLDEST])
     * or refused ([BufferPolicy.DROP_NEWEST]).
     */
    public fun snapshot(): Rga<LogRecord> = lock.withLock { log }

    /**
     * Merge an [Rga] received from another replica (via anti-entropy / gossip)
     * into this exporter's state, then flush the merged result to [store].
     *
     * Idempotent: merging the same [Rga] twice produces the same result. A merge that adds
     * nothing to this exporter's log writes no segment and spends no segment number. The one
     * exception is the first merge after a failed one, which persists the whole log so the failed
     * merge's records reach the store. An [export] that dedups against one of those records
     * before any merge does persists the same whole log, and the next merge then owes nothing.
     *
     * **[remote]'s whole operation log is published to [AppliedOpSink]** — see that type, and
     * `publishApplied`'s call site below, for why the merge path publishes at all and why it
     * publishes everything rather than only what was new here.
     *
     * **Never throws**, on the same terms as [export]: a failure in the CRDT
     * join, the dedup rebuild, the encode, or the [store] is returned as
     * [ExportResult.Failure] and reflected on [health].
     */
    public suspend fun merge(remote: Rga<LogRecord>): ExportResult =
        writeMutex.withLock { afterPersistedRead(refused = { it }) { mergeTurn(remote) } }

    /** [merge]'s write turn: build the actions, then apply them. Must hold [writeMutex]. */
    private suspend fun mergeTurn(remote: Rga<LogRecord>): ExportResult {
        val actions = runCatchingCancellable {
            lock.withLock {
                val merged = log.piece(remote)
                // The flag first: while it is set the turn adopts whatever the comparison says, so
                // the O(log) equality is worth paying only when it decides something.
                if (!logHoldsUncarriedMerge && merged == log) return@withLock noOpMergeWrites()
                // An earlier merge's ops may be in memory alone, and this remote need not carry
                // them. The whole log does, so this turn's success covers everything and may clear
                // the flag (#3349). Adopting only `remote` here is what made the flag sticky.
                val persisting = if (logHoldsUncarriedMerge) merged else remote
                logHoldsUncarriedMerge = true
                log = merged
                // A remote insert can land anywhere, including after the local tail.
                rebuildDerivedState()
                val adopted = adoptRemoteSegment(persisting)
                // A merge is the only path that can push the buffer past the cap without
                // evicting (see [exportTurn]), and under DROP_NEWEST it is the ONLY path that can
                // grow the log at all — that policy never evicts, so the eviction counter
                // alone would leave a gossiping DROP_NEWEST exporter unwindowed forever.
                // Unlike export(), nothing here writes the active segment, so a pass has to
                // add that write itself or its floor never reaches disk — and retirement has to
                // follow it, never precede it. The whole tail is shared with [pendingWrites]
                // rather than restated, because the ROLL belongs to it too and this path once
                // omitted it: a pass grows the active segment on both paths (it mints an
                // `RgaOp.Compact` for the foreign dots it took), so a merge-fed replica that
                // never rolled rewrote one ever-growing key on every merge — Θ(merges²) bytes,
                // the exact defect the segmented layout exists to prevent.
                if (windowPassDue() && windowPass()) {
                    adopted.actions + flushActiveSegment(retire = true, adopting = adopted)
                } else {
                    adopted.actions
                }
            }
        }.getOrElse { cause ->
            logger.error(cause) { "WarpLogRecordExporter: buffer update failed during merge" }
            return failure(cause)
        }
        // The whole remote log, not the part of it that was new here — see [AppliedOpSink].
        //
        // A merge produces NO operation stream of its own: it is a state join, so there is
        // nothing to tee. Enumerating the remote replica's operations is therefore the only way a
        // sink ever sees history that arrived by gossip — and gossip is how another device's
        // records reach this one. A sink fed only by [export] holds this replica's own telemetry
        // and none of anybody else's, which would leave the one capability an archive exists for
        // exactly as impossible as it was before.
        //
        // Duplicates are the consumer's to suppress. It is the side that knows what it has kept,
        // and this exporter deliberately does not track what any sink has seen.
        publishApplied(remote.operations().toList())
        // A no-op merge over a clean store owes nothing, so it writes nothing and reports Success,
        // as an all-dedup export turn does. Not through commit: that would mark the index current
        // and close a durable-write outage on the strength of zero writes.
        if (actions.isEmpty()) return ExportResult.Success
        val result = commit(actions) { cause ->
            logger.error(cause) { "WarpLogRecordExporter: durable write failed during merge" }
        }
        // Every op `log` got from a merge is now on disk: this turn adopted either the remote, when
        // nothing earlier was uncarried, or the whole log.
        if (result is ExportResult.Success) lock.withLock { logHoldsUncarriedMerge = false }
        return if (result is ExportResult.Success) storeSucceeded() else result
    }

    /**
     * What a merge that changed nothing in [log] still owes. Must hold [lock].
     *
     * Not a segment: every op the remote carries is already in [log], and [logHoldsUncarriedMerge]
     * being clear says every op [log] got from a merge is already on disk. So the merge spends no
     * segment number (#3317). Before, it adopted the remote anyway, so a consumer merging a peer's
     * unchanged log ten times a second spent a number ten times a second.
     *
     * What it can still owe is this exporter's **own** pending writes. An export whose write never
     * landed leaves its ops in [activeSegment], and reporting `Success` here would claim the remote
     * is durable when part of it may be those very ops, echoed back by a peer. So when
     * [activeSegmentUnwritten] this writes what an export turn would.
     *
     * The test is the segment, not [indexPersisted], which is what this checked until #3350. A
     * refused write does leave the index stale, but a turn cancelled in [publishApplied], or one
     * that failed while its actions were being built, never reaches the store and leaves the index
     * current, so the stale index missed both. A stale index with the segment written, as a turn
     * that swept a retired key leaves it, owes nothing a restart would miss.
     */
    private fun noOpMergeWrites(): List<StoreAction> =
        if (activeSegmentUnwritten()) pendingWrites(retire = false) else emptyList()

    /**
     * Drop every record this exporter holds and delete the segments that held them —
     * a supported reset the same live instance keeps exporting into (#2208).
     *
     * The forgetting goes through a window pass ([Rga.dropWindowPastUnheld]) and then
     * [Rga.dropAllOwn], not [Rga.empty], and the difference is the whole design. A reset to empty re-mints `RgaId`s this replica has already used —
     * `maxSeqByReplica` and the Lamport clock both restart — so a later [merge] with a peer
     * holding the pre-clear ops resolves two different records onto one id by map-put order.
     * A window pass instead raises the compaction **floor**, which carries the seq high-water
     * forward and *suppresses* the dropped dots, so a peer holding the raw `Insert`s cannot
     * push the records back either: [Rga.piece] merges the floor and re-purges beneath it.
     * The floor is raised to this replica's seq high-water, not only past what it holds, so this
     * replica's **own** records in a sealed segment recovery could not read are forgotten as well
     * (#3513). The floor is this replica's alone: another author's records in an unread
     * [merge]-adopted segment are covered by neither it nor the pass's `Compact`, and they return
     * when that segment is read.
     *
     * **The store settles to two small keys, not zero.** The index and one active segment
     * remain, the latter carrying the floor. That floor is what buys the paragraph above;
     * deleting it would leave a literally empty store and an open resurrection hole. The
     * sealed segments — which is where the bytes are — are deleted through the ordinary
     * retirement ledger, so a refused delete is retried at the next start rather than leaked.
     *
     * **The legacy single-blob key is deleted too, and that delete is not best-effort.** A blob can
     * outlive its migration, and an index that later stops decoding falls back to it verbatim, so
     * a blob left behind would bring back records this call forgot. A refused delete of it returns
     * [ExportResult.Failure], and the retry deletes it again.
     *
     * **Reclamation is total only on the export path.** A segment carrying an
     * [RgaOp.Compact] is never retired and a [merge]-adopted segment is pinned entire, so a
     * gossip-fed replica keeps residue after a clear. A replica fed only by [export] mints
     * only its own dots, which fold into the floor, so every sealed segment it has read becomes
     * retirable. One recovery could not read stays pinned for the run: the floor purges its records
     * once a later start reads it.
     *
     * Not a CRDT delete: this replica forgets, and so does any peer that merges from it
     * afterwards, but the clear does not travel to a peer that never does.
     *
     * **And it does not travel to an [AppliedOpSink] either.** Nothing is published here and no
     * sink is asked to forget anything — a consumer that kept the records is *supposed* to still
     * have them once this returns. A clear that reached through to an archive would make the
     * archive a mirror of this buffer, which is the one thing an archive must not be: its whole
     * value is outliving this replica's forgetting.
     *
     * **Never throws**, on the same terms as [export]. A failed durable write returns
     * [ExportResult.Failure] and moves [ExporterHealth.failed] — the store really did reject
     * a write — while a successful clear never moves [ExporterHealth.accepted], which keeps
     * meaning "records durably taken". Retrying a failed clear re-converges: raising the floor
     * is idempotent and a repeat delete is a no-op.
     *
     * **On failure, [snapshot] already reads empty while the store still holds the records.**
     * A turn builds its actions from already-mutated state — that is how all three write paths
     * here work — so the drop is not undone. A caller that uses the record count as a baseline
     * must treat any non-[ExportResult.Success] as *count unknown* rather than as zero. On
     * success the count reads zero synchronously, because the drop precedes the write.
     */
    public suspend fun clear(): ExportResult =
        writeMutex.withLock { afterPersistedRead(refused = { it }) { clearTurn() } }

    /** [clear]'s write turn: build the actions, then apply them. Must hold [writeMutex]. */
    private suspend fun clearTurn(): ExportResult {
        val actions = runCatchingCancellable {
            lock.withLock {
                windowPass(retain = 0)
                // The pass's floor stops at the highest own seq it held; ids recovery could not
                // read may lie above it (#3513).
                dropUnheldOwn()
                // Unconditional, and NOT gated on whether the pass moved anything. Gating is
                // the obvious optimisation and it silently breaks the retry: a clear whose
                // commit failed has already dropped everything in memory, so the retry's pass
                // finds nothing left to drop, returns false, and a gated turn would write
                // NOTHING and report Success while the store still holds every sealed segment.
                //
                // Unconditional costs one index write and one small active-segment write when
                // clearing an already-empty exporter. That is the whole price, and it buys
                // convergence by construction rather than by a flag tracking whether an
                // earlier pass's covering write ever landed.
                //
                // retire = true is sound for the same reason it is on the other two paths: the
                // pass has put its suppression delta into `activeSegment`, and pendingWrites
                // combines that write's coverage with acknowledged suppression for retirement. On a retry
                // the pass is a no-op but `activeSegment` still carries the suppression (floor
                // and Compact ids) from the first attempt, so the write is still covering and the
                // sealed segments are still retirable against the suppression that write carries.
                //
                // The legacy delete goes last, and unconditionally for the same reason: a retry
                // after a refused one must delete again. See StoreAction.ForgetLegacy.
                //
                // The index write is unconditional too. The pass leaves no op of this replica's
                // carrying a lamport: the floor keeps the seqs used, not the clock, and a merge can
                // have lifted the clock above them. So the index is the one place a restart after
                // a clear can read the clock back from, and without it the next export would mint a
                // lamport this replica already used (#3410). Dots are never un-used.
                pendingWrites(retire = true, writeIndex = true) + StoreAction.ForgetLegacy
            }
        }.getOrElse { cause ->
            logger.error(cause) { "WarpLogRecordExporter: buffer update failed during clear" }
            return failure(cause)
        }
        val result = commit(actions) { cause ->
            logger.error(cause) { "WarpLogRecordExporter: durable write failed during clear" }
        }
        return if (result is ExportResult.Success) storeSucceeded() else result
    }

    // ── Segmented persistence ──────────────────────────────────────────────────

    /**
     * Apply one turn's store mutations **in order**, and report a *failure* through
     * [health].
     *
     * **Success is the caller's to report, not this function's.** A turn touches
     * several keys and takes an arbitrary number of records through admission, and
     * [ExporterHealth.accepted] counts *records*, not store calls — a count only the
     * caller has ([exportTurn] reports it with the count; [mergeTurn] reports through
     * [storeSucceeded], because a merge takes no records through admission at all). A
     * failure needs no such count: a refused write is a store fact regardless of who
     * called, so [failure] stays here.
     *
     * The order is load-bearing, not incidental: a [StoreAction.Sweep] deletes a segment's
     * records, and it is safe only after the state that supersedes them is durable. Stopping at
     * the first failed write is what enforces that — a turn whose active-segment write or ledger
     * write did not land never reaches its sweeps.
     *
     * **This is also where a layout change becomes real in memory**, and that is what carries the
     * ordering *between* turns — which stopping at the first failure does not, because a failed
     * turn does not stop the process. Every write that moves the layout is an effect applied here
     * rather than while the turn was built:
     *
     * - [StoreAction.CommitRetirement] moves its numbers onto [retiringSegments] only after
     *   `store.write` has returned, so a turn that failed at or before its active-segment write
     *   leaves that field exactly as it found it, and the next turn's **leading** index write —
     *   emitted before its own active-segment write — has nothing uncovered to publish. It is that
     *   invariant, not any within-turn order, that lets [loadPersistedState] sweep
     *   [LogSegmentIndex.retired] before it reads a thing.
     * - [StoreAction.CommitRoll] seals the active segment only after its own write has returned,
     *   so a refused [activeSegmentWrite] leaves the segment un-sealed and the next turn rewrites
     *   the same key — rather than sealing, in memory, a key that on disk lacks the very
     *   [RgaOp.Compact] the pass just minted into it.
     * - [StoreAction.CommitAdopt] seals a merge's adopted segment only after that segment's own
     *   write has returned, so a refused write leaves the number unsealed and the next turn's
     *   index write stops naming it — rather than publishing a key that was never written.
     *
     * A failed **sweep**, by contrast, must not fail the export: the record was durably written,
     * and reporting [ExportResult.Failure] because a delete of superseded garbage was refused
     * would make [ExporterHealth.failed] stop meaning "a durable write threw, or a turn was
     * refused over a persisted state the store would not let it read". So sweeps
     * are best-effort ([sweep]) and an unswept number simply stays in the ledger.
     *
     * **[logFailure] runs once per outage, not once per refused write** (#2237): a refused write is
     * retried by the next turn, so a store that stays broken would otherwise report one unchanging
     * condition once per export — 300 lines over a 300-export outage, measured, each carrying a
     * throwable. The latch is [durableWriteOutage] and it belongs to this function, because this
     * function is the whole population the line is about; see its KDoc for what went wrong when the
     * key was shared with [failure]'s streak. The throwable is **kept**: unlike a refused sweep of
     * superseded garbage, a refused durable write is the store rejecting the application's own
     * data, and at one line per outage the trace is affordable.
     */
    private suspend fun commit(actions: List<StoreAction>, logFailure: (Throwable) -> Unit): ExportResult {
        val swept = mutableListOf<Long>()
        // This coroutine's own cancellation is rethrown by `attemptStoreTurn`, past the `fold`
        // below, so without this the index would keep whatever `indexPersisted` the previous turn
        // left — `true`, usually — although this turn's leading index write may have landed and the
        // rest did not. The `finally` marks it dirty on that one path, so the next turn rewrites
        // the index from the fields (#2186). It does no I/O, so cancellation has nothing to
        // interrupt.
        var escaped = true
        val outcome = try {
            attemptStoreTurn(actions, swept).also { escaped = false }
        } finally {
            if (escaped) lock.withLock { ledgerSwept(swept, turnFailed = true) }
        }
        return outcome.fold(
            onSuccess = {
                lock.withLock { ledgerSwept(swept, turnFailed = false) }
                // The store took what it was given, so the next refusal is a new outage.
                durableWriteOutage.value = false
                ExportResult.Success
            },
            onFailure = { cause ->
                // A half-applied turn can have left the index naming segments that
                // were never written. Rewriting it on the next attempt re-converges.
                lock.withLock { ledgerSwept(swept, turnFailed = true) }
                val result = failure(cause)
                // Latched HERE rather than inside `failure` — see [durableWriteOutage] for why the
                // streak `failure` maintains is the wrong key for this decision.
                if (durableWriteOutage.compareAndSet(expect = false, update = true)) logFailure(cause)
                result
            },
        )
    }

    /**
     * [storeTurn], with every failure it throws returned as a value — **except this coroutine's
     * own cancellation**, which propagates.
     *
     * **Whose cancellation is it?** A [DurableStore] may run its own `withTimeout`, and when that
     * expires it throws a `CancellationException` at a caller whose job is alive.
     * `runCatchingCancellable`, which this used until #3384, rethrew that one too: [export], which
     * never throws, threw, or its caller completed as cancelled with no trace. Work follows this
     * call — [commit]'s failure arm, which counts the refusal and marks the index dirty — so
     * `ensureActive` decides. It throws only when this coroutine really is cancelled. A cancellation
     * the store minted reads as a refused write, so a segment it interrupted stays unwritten
     * ([activeSegmentUnwritten]) and the next turn writes it.
     */
    private suspend fun attemptStoreTurn(actions: List<StoreAction>, swept: MutableList<Long>): Result<Unit> =
        try {
            storeTurn(actions, swept)
            Result.success(Unit)
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(cause)
        }

    /**
     * Apply one turn's [actions] to [store] in order, stopping at the first that throws; record
     * every key [StoreAction.Sweep] confirmed gone in [swept]. [commit]'s body — see it for the
     * ordering argument.
     *
     * [author] is stored before anything else, once. An index without it reads as an older build's,
     * whose author is the plain [replica], so none may land before it: a refused write here fails
     * the turn.
     */
    private suspend fun storeTurn(actions: List<StoreAction>, swept: MutableList<Long>) {
        storeAuthor()
        actions.forEach { action ->
            when (action) {
                is StoreAction.Put -> store.write(action.key, action.bytes)
                is StoreAction.CommitClaim -> {
                    store.write(INDEX_KEY, action.bytes)
                    lock.withLock { mintClaim = mintClaim.atLeast(action.claim) }
                }
                is StoreAction.CommitActive -> {
                    store.write(action.key, action.bytes)
                    lock.withLock {
                        durableSuppression = durableSuppression.plus(action.suppression)
                        durableActive = action.segment
                        durableSeqHighWater = maxOf(durableSeqHighWater, action.seqHighWater)
                    }
                }
                is StoreAction.CommitRetirement -> {
                    store.write(INDEX_KEY, action.bytes)
                    lock.withLock { applyRetirement(action.numbers) }
                }
                is StoreAction.CommitRoll -> {
                    store.write(INDEX_KEY, action.bytes)
                    lock.withLock { applyRoll(action) }
                }
                is StoreAction.CommitAdopt -> try {
                    store.write(segmentKey(action.number), action.bytes)
                    lock.withLock { applyAdopt(action) }
                } catch (failure: Throwable) {
                    // Every failure, cancellation included — a cancelled write's bytes may have
                    // landed anyway — and the original is rethrown untouched, so this is
                    // bookkeeping, not a guard. It does not suspend, so a plain call is enough: a
                    // `NonCancellable` shield would protect nothing here. See [abandonAdopt].
                    lock.withLock { abandonAdopt(action.number) }
                    throw failure
                }
                is StoreAction.Sweep -> if (sweep(action.number)) swept += action.number
                StoreAction.ForgetLegacy -> store.delete(LEGACY_KEY)
            }
        }
    }

    /**
     * Retire [swept] from the ledger and decide whether the index is still current.
     * Must hold [lock].
     *
     * A confirmed deletion can only leave [LogSegmentIndex.retired] on a **later** index write,
     * so a turn that swept anything leaves the index dirty even though it succeeded. Numbers
     * whose sweep failed stay in [retiringSegments], and therefore stay named on disk, so the
     * next turn — or the next process start — re-attempts them.
     */
    private fun ledgerSwept(swept: List<Long>, turnFailed: Boolean) {
        retiringSegments.removeAll(swept.toSet())
        indexPersisted = !turnFailed && swept.isEmpty()
    }

    /**
     * Apply a retirement whose ledger write has **returned**: move [numbers] off the sealed
     * layout and onto the in-memory ledger. Must hold [lock].
     *
     * The only writer of [retiringSegments] outside recovery for a number that was ever sealed,
     * and it runs only from [StoreAction.CommitRetirement] — which is why every such number this
     * field holds is already named under [LogSegmentIndex.retired] on disk, and why every such
     * number a later [encodeIndex] publishes there was covered by a write that landed first. The
     * other writer, [abandonAdopt], adds only numbers that were never sealed; see it for why those
     * need no covering write.
     */
    private fun applyRetirement(numbers: List<Long>) {
        sealedSegments.removeAll(numbers.toSet())
        numbers.forEach { number -> sealedContents.remove(number) }
        retiringSegments += numbers.filter { it !in retiringSegments }
    }

    /**
     * Best-effort delete of one retired segment's key; returns whether the key is gone.
     *
     * Guarded on its own, for the same reason [sweepLegacyKey] is: a store whose `delete` throws
     * (`IndexedDbDurableStore` can) must not turn every export after the first retirement into a
     * failure. The number stays in [retiringSegments] and so stays named by
     * [LogSegmentIndex.retired], which is the only record that the key exists at all.
     *
     * **Reported once per number, not once per attempt** (#2237). Every outstanding ledger entry is
     * re-swept on every window pass — see [retireSupersededSegments], where that is deliberate — so
     * a store that stays broken would otherwise report one unchanging condition Θ(passes × ledger)
     * times. Measured on `WarpLogRecordExporterRetirementTest`: 841 lines over 57 segments.
     *
     * The cause is interpolated rather than attached, which is the narrow case CLAUDE.md permits:
     * the failure is routine (the KDoc above names the store that does it), it is retried, and the
     * throwable's type and message are the whole diagnosis. The trace is what it cost — on Apple
     * targets each one materialises a symbolicated stack, which is how a `runTest` body doing no
     * real I/O at all came to burn 11 s of wall clock. On wasm it pushed the test run past the 1 MB
     * ceiling a whole run then shared, which silently dropped the class's results (#2185).
     *
     * ## What "once" is scoped to, and what that leaves unpinned
     *
     * Once per number **per exporter instance**. A restart re-reports every outstanding entry, which
     * is the behaviour a reader of the log wants and is what
     * `WarpLogRecordExporterFailureReportingTest` pins as the control arm — it is also the *only*
     * reachable re-arm. Forgetting a number whose delete succeeded cannot re-arm a report, because a
     * number leaves [LogSegmentIndex.retired] the moment its delete lands and no number ever
     * re-enters it; what that forgetting buys is a bound on [reportedSweepFailures], and **that** is
     * unpinned by any test — a leak of one `Int` per ever-failed-then-succeeded segment would be
     * silent. It is bounded by the ledger either way, so the cost of the gap is small.
     *
     * ## A cancellation the store mints is a refused delete
     *
     * Work follows every sweep: the rest of the turn in [storeTurn], the rest of recovery in
     * [loadPersistedState]. So a `CancellationException` a store's own `withTimeout` throws at a
     * live caller is a refused delete, not an escape, and `ensureActive` lets only this coroutine's
     * own cancellation through (#3384).
     */
    private suspend fun sweep(number: Long): Boolean {
        val cause = try {
            store.delete(segmentKey(number))
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            failure
        }
        if (cause == null) {
            // Keeps the memory bounded by the LEDGER rather than by "every segment whose delete ever
            // failed" — not a re-arm; see the KDoc for why one is unreachable here.
            lock.withLock { reportedSweepFailures.remove(number) }
            return true
        }
        if (lock.withLock { reportedSweepFailures.add(number) }) {
            logger.warn { "otel.logs: retired segment $number could not be deleted; retrying: $cause" }
        }
        return false
    }

    /**
     * The store mutations one [export] owes: a leading index write when the layout has moved,
     * then [flushActiveSegment]. **This is the whole cost of an export** — one segment's worth
     * of CBOR, never the whole log — except while a refused merge is uncarried, when a turn that
     * dedups against one of its records adopts the whole log instead of calling this; see
     * [logHoldsUncarriedMerge]. Must hold [lock].
     *
     * [writeIndex] defaults to "the layout has moved". [clear] forces it: see [clearTurn].
     */
    private fun pendingWrites(retire: Boolean, writeIndex: Boolean = !indexPersisted): List<StoreAction> {
        val actions = mutableListOf<StoreAction>()
        // The index names the active segment, so it has to exist on disk before any content is
        // written into a segment it announces. It can never be the write that COMMITS a
        // retirement, and not because of where it sits in this list: it is `encodeIndex()` over
        // the live fields, and the only once-sealed numbers `retiringSegments` holds are ones a
        // StoreAction.CommitRetirement already put on disk (see applyRetirement). So for those
        // this write restates the ledger; it cannot extend it. It does extend it with an abandoned
        // adopt's number (see abandonAdopt), which was never sealed and needs no covering write.
        //
        // It lands before this turn's segment write, so it claims what is already on disk, and
        // the mint claim, which a claim write put there before this turn minted (see encodeIndex).
        // A claim write too: it restates the highest claim attempted, so when the turn's own claim
        // was refused, this is its second attempt, and it confirms the claim if it lands.
        if (writeIndex) actions += StoreAction.CommitClaim(encodeIndex(), restatedClaim())
        actions += flushActiveSegment(retire = retire, adopting = null)
        return actions
    }

    /**
     * Put the active segment on disk, retire what that write supersedes, and roll the segment
     * when it is full — the tail **both** write paths owe, in the one order that is safe. Must
     * hold [lock].
     *
     * [retire] is the caller's answer to "did a [windowPass] just run?", and it gates retirement
     * because a pass puts its suppression delta into [activeSegment]. Coverage combines that
     * write with [durableSuppression] and this turn's adopted write, never with [log]: a failed
     * earlier merge can leave Compact ids in the live log with no durable carrier.
     *
     * Shared rather than restated **because the roll is the part a second call site forgets**.
     * [merge] once emitted the segment write and the retirement without it, and the omission was
     * invisible to every export-driven test: a pass *grows* the active segment on the merge path,
     * where a foreign author's dots cannot fold into the floor and are recorded as an
     * [RgaOp.Compact] instead, so a replica fed only by gossip appended one op per merge to a
     * segment nothing ever sealed and rewrote that key **in full** every time — Θ(merges²) bytes
     * written and one key growing without bound, which is what [segmentOps] exists to rule out.
     * A key count stays flat throughout, so only a byte measurement sees it.
     *
     * [adopting] describes the segment an adopt earlier in this same turn has staged but not yet
     * sealed ([StoreAction.CommitAdopt]); every index write emitted here projects it as sealed.
     * Null on an export turn that adopts nothing, which is almost every one. When the adopt led
     * with the active-segment write and no window pass has moved the segment since, that write is
     * this one, already queued ahead of the adopt, so it is not queued twice.
     */
    private fun flushActiveSegment(retire: Boolean, adopting: PendingAdopt?): List<StoreAction> {
        val actions = mutableListOf<StoreAction>()
        val leading = adopting?.activeWrite?.takeIf { it.segment === activeSegment }
        val activeWrite = leading ?: activeSegmentWrite()
        if (leading == null) actions += activeWrite
        val adoptedNumbers = adopting?.let { listOf(it.number) } ?: emptyList()
        // Projections, not durable-state updates. Every write supplying this coverage, and this
        // seq, precedes the retirement and the roll; storeTurn stops if any of them is
        // unacknowledged, so an index write below lands only once both are on disk.
        val seqHighWater = maxOf(durableSeqHighWater, activeWrite.seqHighWater, adopting?.seqHighWater ?: 0L)
        val retirement = if (retire) {
            val coverage = durableSuppression.plus(activeWrite.suppression)
                .plus(adopting?.suppression ?: Suppression())
            retireSupersededSegments(adoptedNumbers, coverage, seqHighWater)
        } else {
            PendingRetirement.NONE
        }
        actions += retirement.actions
        if (activeOpCount >= segmentOps) actions += rollActiveSegment(retirement.staged, adoptedNumbers, seqHighWater)
        return actions
    }

    /** The write that puts the current [activeSegment] on disk under its own key. Must hold [lock]. */
    private fun activeSegmentWrite(): StoreAction.CommitActive = StoreAction.CommitActive(
        segmentKey(activeNumber),
        cbor.encodeToByteArray(logSerializer, activeSegment),
        Suppression.of(activeSegment),
        activeSegment,
        // Every seq this replica minted since the last roll is in the active segment, and the
        // floor a window pass raised is pieced into it, so this is what the write puts on disk.
        activeSegment.seqHighWater(author),
    )

    /**
     * Whether [activeSegment] holds ops no key carries — see [durableActive]. Must hold [lock].
     *
     * Every turn that would otherwise write nothing asks this first: a dedup-only export turn and a
     * merge that adds nothing to [log]. Either may be the retry of a turn whose write never landed,
     * and `Success` is a claim that the record is on disk.
     */
    private fun activeSegmentUnwritten(): Boolean = activeSegment !== durableActive

    /**
     * The ids of the inserts [activeSegment] holds. Must hold [lock]. Θ([segmentOps]).
     *
     * A dedup hit on one of these needs no adopt: the insert is on disk already, or the turn owes
     * the active-segment write that carries it, which [activeSegmentUnwritten] decides. That holds
     * whoever authored the insert. In practice every one is this exporter's own, because an insert
     * reaches the segment only through [applyTurn], or from the store
     * on [recover]. A merge adds none, and a [windowPass] pieces in a floor and an
     * [RgaOp.Compact], neither an insert. So a merged record is always outside the segment, and a
     * hit on one is what [logHoldsUncarriedMerge] makes a turn adopt the whole log for.
     */
    private fun activeSegmentInsertIds(): Set<RgaId> =
        activeSegment.operations().filterIsInstance<RgaOp.Insert<LogRecord>>().mapTo(HashSet()) { it.id }

    /**
     * **Stage** the seal of a full active segment and the opening of a fresh one, and emit the
     * index write that commits it. Must hold [lock].
     *
     * The index is rewritten here — once per [segmentOps] operations — because this is one of
     * the two points at which the set of segments changes; the other is
     * [retireSupersededSegments].
     *
     * The sealing point is also where the segment's content is summarised, from the segment
     * itself while it is still in hand. Recording it here rather than re-reading the key later
     * is what makes retirability decidable without opening every sealed segment on every pass.
     * The summary rides on the action and is installed by [applyRoll]; computing it is pure.
     *
     * **Nothing here touches [sealedSegments], [sealedContents], [activeSegment], [activeNumber]
     * or [nextSegmentNumber]** — the same discipline, and for the same reason, as
     * [retireSupersededSegments]. A seal applied while the turn was still being built survives a
     * turn whose [activeSegmentWrite] was refused, which strands the pass's `RgaOp.Compact` on a
     * key nothing will ever rewrite and, under sustained refusal, seals segment numbers that were
     * never written at all. See [StoreAction.CommitRoll], which is where the move is applied.
     *
     * [staged] is this turn's retirement, which has **not** been applied to any field yet either
     * — it lands in [commit], after its ledger write returns. The index encoded here has to
     * project it anyway, because on disk this write follows that ledger write: without the
     * projection it would re-name a retired segment as sealed and drop it from
     * [LogSegmentIndex.retired], leaving a swept key named as live forever in a format with no key
     * enumeration. [adopting] is projected for the same reason, the other way round: a merge's
     * adopted segment is sealed only once its write returns, and this index lands after that.
     * [seqHighWater] is projected the same way: the seq this turn's segment writes will have put on
     * disk, which covers the segment being sealed ([flushActiveSegment]).
     */
    private fun rollActiveSegment(staged: List<Long>, adopting: List<Long>, seqHighWater: Long): List<StoreAction> {
        val sealing = activeNumber
        val opening = nextSegmentNumber
        return listOf(
            StoreAction.CommitRoll(
                bytes = encodeIndex(
                    sealed = (sealedSegments + adopting - staged.toSet()) + sealing,
                    retired = ledgerWith(staged),
                    active = opening,
                    next = opening + 1,
                    seqHighWater = seqHighWater,
                ),
                sealing = sealing,
                content = contentOf(activeSegment, sealing),
                opening = opening,
            ),
        )
    }

    /**
     * Apply a roll whose index write has **returned**: seal [StoreAction.CommitRoll.sealing] into
     * the layout and open [StoreAction.CommitRoll.opening] as the active segment. Must hold
     * [lock].
     *
     * The post-durable counterpart of [applyRetirement] for the roll: both move their fields only
     * after the write that publishes the move has returned. It is not the only writer of the six
     * fields it touches outside recovery — see [retirableSegments]'s KDoc for the full
     * enumeration of mutation sites; [applyAdopt] is the third post-durable one. [writeMutex]
     * serializes whole turns, so nothing can have allocated a segment number between this action
     * being built and being applied; [maxOf] states that rather than relying on it. The one
     * number a turn *does* allocate at build time is a merge's adopted segment, and that
     * reservation is made on [nextSegmentNumber] before the roll reads it — see
     * [adoptRemoteSegment].
     */
    private fun applyRoll(roll: StoreAction.CommitRoll) {
        sealedSegments += roll.sealing
        sealedContents[roll.sealing] = roll.content
        activeNumber = roll.opening
        nextSegmentNumber = maxOf(nextSegmentNumber, roll.opening + 1)
        activeSegment = Rga.empty()
        // The opened key has never been written, and an absent key reads back as empty.
        durableActive = activeSegment
        activeOpCount = 0
    }

    /**
     * Persist [remote]'s op-log as a sealed segment of its own. Must hold [lock].
     *
     * [remote] is the peer's log, or this exporter's whole log when an earlier merge left ops in
     * memory alone and a merge or a deduplicating export now carries them; see [logHoldsUncarriedMerge].
     *
     * A merge is the one path that cannot append incrementally — remote ops land
     * anywhere in the sequence — so it pays O(remote) once, which is what it already
     * cost. Ops this replica already held are re-persisted in the new segment;
     * [Rga.piece] is idempotent, so the duplication costs bytes and nothing else.
     *
     * **The layout move is staged, not applied** — [StoreAction.CommitAdopt] seals the number
     * only once the segment write has returned ([applyAdopt]), on the same rule as the roll and
     * retirement. Every index write this turn emits therefore has to *project* the adopted number
     * into [LogSegmentIndex.sealedSegments] itself: the leading one here, and any a window pass
     * later in the same turn adds ([retireSupersededSegments], [rollActiveSegment]), which is why
     * the number is returned on [PendingAdopt] and threaded through [flushActiveSegment]. Without
     * the projection the turn's last index write drops the number while the turn succeeds, and
     * its key is named by nothing — unreachable in a format with no key enumeration.
     *
     * **The number reservation alone stays eager.** [nextSegmentNumber] is advanced here, at
     * build time, because the roll that can follow in the same turn opens its segment at
     * [nextSegmentNumber]; deferring the reservation would hand both the same number, and the
     * roll's `maxOf` in [applyRoll] cannot repair a collision it was never shown. A turn that
     * fails therefore burns the number, and [abandonAdopt] puts it on the retirement ledger —
     * whether or not the write landed, which a *cancelled* write cannot tell — so the next index
     * write names it as retired and a sweep removes whatever is there. Numbers are never reused,
     * so nothing else can ever claim it.
     *
     * The index is written **first** here: a crash before the segment lands leaves the
     * index naming a segment the store lacks, which recovery tolerates (it is read back as
     * [SegmentContent.Pinned]), whereas the reverse order would leak an unreferenced segment blob
     * forever. A failed write in that window, unlike a crash, is repaired, and the repair does not
     * depend on how the turn failed: the number is on the ledger, and [commit] marks the index
     * dirty on a refusal (its failure fold) and on a cancellation (its `finally`, since a
     * cancellation is rethrown past the fold), so the next turn's index write names it as
     * retired. **What is still open is a crash, or a restart, between the failure and that next
     * index write** — the leading write's "sealed" claim is then what the next start reads.
     *
     * **The leading write claims [remote]'s seq before any key holds it.** It names the segment
     * sealed, so it has to cover the ids in it (see [LogSegmentIndex.seqHighWater]), and the
     * segment is written after it. The adopt is the turn's largest write, so it is the one a
     * quota-bound store refuses, and a refused adopt followed by a restart before the next index
     * write leaves that claim on disk, in the same window as the "sealed" claim above. Whatever it
     * claims past the seqs the keys hold is then a hole the restarted floor cannot fold past.
     *
     * **So when [activeSegment] holds ops no key carries, the turn writes it first**, behind the
     * index write it owes. Every seq of this replica's that is in memory alone is in that segment,
     * as an op or under its floor: a turn mints into it, a window pass pieces its floor into it,
     * and only a roll, whose index lands after the segment's own write, empties it. A
     * refused active write then stops the turn before the claim lands, and a landed one puts
     * those seqs on disk. What the claim can still pass is a seq of this replica's that [remote]
     * alone carries: an id a peer holds and this store has lost, which that peer can hand back, so
     * the hole can heal.
     */
    private fun adoptRemoteSegment(remote: Rga<LogRecord>): PendingAdopt {
        // Built before the number is reserved, so the index it owes describes the layout as it
        // stands; the adopt's own index write follows and names the reservation.
        val activeWrite = if (activeSegmentUnwritten()) activeSegmentWrite() else null
        val leading = buildList {
            if (activeWrite != null) {
                if (!indexPersisted) add(StoreAction.Put(INDEX_KEY, encodeIndex()))
                add(activeWrite)
            }
        }
        val number = nextSegmentNumber++
        val suppression = Suppression.of(remote)
        val seqHighWater = remote.seqHighWater(author)
        return PendingAdopt(
            number = number,
            suppression = suppression,
            seqHighWater = seqHighWater,
            activeWrite = activeWrite,
            actions = leading + listOf(
                StoreAction.Put(
                    INDEX_KEY,
                    encodeIndex(sealed = sealedSegments + number, seqHighWater = maxOf(durableSeqHighWater, seqHighWater)),
                ),
                StoreAction.CommitAdopt(
                    number = number,
                    bytes = cbor.encodeToByteArray(logSerializer, remote),
                    // Summarised from `remote`, which is exactly what is being persisted under this
                    // key — so a remote log carrying an `RgaOp.Compact` pins its segment from the
                    // moment it lands.
                    content = contentOf(remote, number),
                    suppression = suppression,
                    seqHighWater = seqHighWater,
                ),
            ),
        )
    }

    /**
     * A merge's adopted segment: the number it reserved, the seq it carries for this replica, the
     * active-segment write it leads with when one is owed ([activeWrite], see
     * [adoptRemoteSegment]), and the actions that carry it all to disk.
     */
    private class PendingAdopt(
        val number: Long,
        val suppression: Suppression,
        val seqHighWater: Long,
        val activeWrite: StoreAction.CommitActive?,
        val actions: List<StoreAction>,
    )

    /**
     * Apply an adopt whose segment write has **returned**: seal [StoreAction.CommitAdopt.number]
     * with its content. Must hold [lock]. The post-durable counterpart of [applyRoll] and
     * [applyRetirement] for the merge path.
     */
    private fun applyAdopt(adopt: StoreAction.CommitAdopt) {
        // Numbers are never reused and an adopt is applied once, so a number already sealed here
        // is a broken invariant, not a repeat to be absorbed.
        check(adopt.number !in sealedSegments) { "otel.logs: adopted segment ${adopt.number} is already sealed" }
        sealedSegments += adopt.number
        sealedContents[adopt.number] = adopt.content
        durableSuppression = durableSuppression.plus(adopt.suppression)
        durableSeqHighWater = maxOf(durableSeqHighWater, adopt.seqHighWater)
    }

    /**
     * An adopt whose segment write **failed** — refused, or cancelled — puts its number on the
     * retirement ledger instead of the layout. Must hold [lock].
     *
     * The write's outcome is unknown, and the ledger is the one place that is safe for both:
     *
     * - **It landed.** `IndexedDbDurableStore.write` suspends on a cancellable await for
     *   `oncomplete`, and cancelling the caller does not abort the transaction, so a merge
     *   cancelled there can leave the whole blob on disk. Held by no field, the next index write —
     *   a roll's, a retirement's — is encoded without it, and the key is named by nothing in a
     *   format with no key enumeration. On the ledger it is named under
     *   [LogSegmentIndex.retired] and swept: by the next window pass, or by the next start.
     * - **It did not.** The turn's leading index write already named the number as sealed, and a
     *   restart before anything rewrote the index would read it back as [SegmentContent.Pinned].
     *   On the ledger the next index write names it as retired instead, and the sweep deletes an
     *   absent key, which is a no-op.
     *
     * Retiring it loses nothing that was promised: the merge did not return
     * [ExportResult.Success], so the peer's log was never acknowledged as durable here. This is
     * the one writer of [retiringSegments] besides [applyRetirement], and the one that does not
     * rest on a covering write — it does not need one, because the number was never sealed, so
     * there is no suppression state it could carry.
     *
     * A number already sealed is left alone: deleting a live segment's key is the one outcome
     * this path must never reach, and [applyAdopt]'s `check` is the only way here with it sealed.
     */
    private fun abandonAdopt(number: Long) {
        if (number !in sealedSegments && number !in retiringSegments) retiringSegments += number
    }

    /**
     * [segment] with a run of ops absorbed, writing no field. [applyTurn] builds the active
     * segment's next value with it, before it assigns anything.
     *
     * The per-op `apply` loop stays: the active segment is bounded at [segmentOps] ops,
     * so it is Θ(segmentOps) not Θ(N), and `apply` handles `Insert` and `Remove`
     * uniformly where [Rga]'s bulk mutators do not.
     */
    private fun withOps(segment: Rga<LogRecord>, ops: List<RgaOp<LogRecord>>): Rga<LogRecord> =
        ops.fold(segment) { absorbed, op -> absorbed.apply(op) }

    /**
     * Encode the index over [sealed] and [retired], defaulting to the layout as it stands.
     * Must hold [lock].
     *
     * The parameters exist for the writes that have to describe a layout no field holds yet — a
     * [StoreAction.CommitRetirement]'s, the [StoreAction.CommitRoll] that can follow it in the
     * same turn, and every index write of a merge turn, which projects the adopted segment
     * [StoreAction.CommitAdopt] has not sealed yet — because each move is applied only once its
     * own write returns. Every other
     * caller passes the fields, and so can only ever restate a ledger that is already on disk.
     *
     * **The two high-waters are bounded on opposite sides** ([LogSegmentIndex.seqHighWater]).
     *
     * - The **lamport** is [log]'s clock as it stands, and no caller can pass another. It only has
     *   to be high enough: lamports are not dense, so claiming one no id carries costs a gap in the
     *   clock and nothing else.
     * - The **seq** is the larger of [mintClaim]'s and [seqHighWater], by default
     *   [durableSeqHighWater]: what a segment write has already put on disk. The mint claim runs
     *   ahead of the keys on purpose, and the hole a restart then has is one the window's floor
     *   crosses (#3447). Two writes may claim more than that, each only what it names sealed: a roll's and a
     *   retirement's, which land after this turn's segment writes and project them
     *   ([flushActiveSegment]), and an adopt's leading write ([adoptRemoteSegment]), which lands
     *   ahead of its segment but behind any active-segment write the turn owes, so if the adopt is
     *   refused it passes the keys only by seqs a peer handed back.
     *
     * A segment becomes sealed on disk only through a roll's index, an adopt's leading one or the
     * migration's, and each claims the seqs of what it seals, so the write that first names a
     * segment sealed covers its ids. [durableSeqHighWater] only rises, so every later write does
     * too.
     */
    private fun encodeIndex(
        sealed: List<Long> = sealedSegments,
        retired: List<Long> = retiringSegments,
        active: Long = activeNumber,
        next: Long = nextSegmentNumber,
        seqHighWater: Long = durableSeqHighWater,
        claim: MintClaim = restatedClaim(),
    ): ByteArray = cbor.encodeToByteArray(
        indexSerializer,
        LogSegmentIndex(
            sealedSegments = sealed.sorted(),
            active = active,
            next = next,
            retired = retired.sorted(),
            lamportHighWater = maxOf(log.lamport, claim.lamport),
            seqHighWater = maxOf(seqHighWater, claim.seq),
        ),
    )

    /** The claim every index write carries: the highest attempted, never lower. Must hold [lock]. */
    private fun restatedClaim(): MintClaim = claimAttempted.atLeast(mintClaim)

    /** The ledger this turn would leave behind if [staged] commits. Must hold [lock]. */
    private fun ledgerWith(staged: List<Long>): List<Long> =
        retiringSegments + staged.filter { it !in retiringSegments }

    // ── Retiring superseded segments ───────────────────────────────────────────

    /**
     * Summarise [segment]'s content for retirement purposes — see [SegmentContent].
     * [number] is for the log line only.
     *
     * Fails **closed**: a segment whose summary could not be computed is [SegmentContent.Pinned],
     * never a missing entry that a later change could read as "empty, therefore retirable". This
     * also honours [loadPersistedState]'s "nothing past this point may throw".
     */
    private fun contentOf(segment: Rga<LogRecord>, number: Long): SegmentContent =
        runCatchingCancellable {
            if (segment.compactOpCount > 0) {
                SegmentContent.Pinned
            } else {
                // Every op in a Compact-free log is an Insert or a Remove, and `sequence` holds
                // every Insert's id while `tombstones` holds every Remove's, so the union is
                // exactly the ids this segment could contribute to a recovered log.
                SegmentContent.Ids(segment.sequence.toSet() + segment.tombstones)
            }
        }.getOrElse { cause ->
            logger.warn(cause) { "otel.logs: segment $number could not be summarised; it will not be retired" }
            SegmentContent.Pinned
        }

    /**
     * Sealed segments whose every op [coverage] covers, and which carry no [RgaOp.Compact] of
     * their own. Coverage comes only from recovered or acknowledged suppression plus writes
     * queued before this retirement in the same turn. Must hold [lock].
     *
     * Candidates come from [sealedContents]' **entries**, not from [sealedSegments]. That is the
     * whole defence against the vacuity this file's hazard is: with a lookup, a segment that
     * failed to read would produce an absent (hence empty) id set, `all {}` would return `true`,
     * and it would be deleted. Iterating the evidence means an unknown segment is not a candidate
     * at all — see [SegmentContent].
     *
     * The `check` makes that defence **total** rather than a property of this one function's
     * shape. [sealedContents] holds an entry for *exactly* the sealed segments — [SegmentContent.Pinned]
     * wherever nothing is known — so there is no absent entry for a future `sealedContents[n] ?:`
     * to invent a meaning for, and the hazard is unrepresentable rather than merely unwritten
     * here. Every mutation site pairs the two ([applyRetirement], [applyRoll],
     * [applyAdopt], [installSealedContents]); this is the point at which a break would
     * cost a user's telemetry, so it is where it is caught.
     *
     * **It fails the export, and that is the intended trade.** The `check` throws, and this runs
     * inside the turn-building block of [export]/[merge], so a break is caught there and returned
     * as [ExportResult.Failure] — the record is not durably written and [ExporterHealth.failed]
     * counts it. A silent `continue` past the broken segment would be the alternative, and on a
     * path that deletes a user's telemetry an inconsistency of exactly this kind is the one thing
     * that must not be stepped over. The blast radius is bounded twice over. Only a turn that
     * just ran a [windowPass] reaches here at all, and a pass comes due about once per
     * [maxRecords] evictions — so at most one export in [maxRecords] can be refused by it. And the
     * refused record is not lost: the throw happens *after* the insert, so it is already in [log]
     * and in [activeSegment], and the next turn's active-segment write carries it to disk.
     *
     * Coverage has two sources and both must be read: the O(authors) [Rga.compactedBelow] floor,
     * which absorbs this replica's own windowed-away dots, and [Rga.compactedIds], which is where
     * a *foreign* author's land because [Rga.dropWindow] can never raise a foreign floor entry.
     */
    private fun retirableSegments(coverage: Suppression): List<Long> {
        check(sealedContents.keys == sealedSegments.toSet()) {
            "otel.logs: sealedContents must describe exactly the sealed segments — a sealed segment " +
                "nothing is known about is Pinned, never absent; got ${sealedContents.keys} for $sealedSegments"
        }
        val floor = coverage.floor
        val compacted = coverage.compacted
        val retirable = mutableListOf<Long>()
        for ((number, content) in sealedContents) {
            if (content !is SegmentContent.Ids) continue
            if (content.ids.all { id -> floor.contains(id.dot) || id in compacted }) retirable += number
        }
        return retirable
    }

    /**
     * **Stage** every retirable segment and emit the actions that carry the retirement to disk.
     * Must hold [lock], and must be appended **after** the active-segment write of a turn that
     * has just run a [windowPass].
     *
     * The order, extending this file's own precedent that the index is the commit point:
     *
     * 1. the covering state — the raised floor, and any `RgaOp.Compact` the pass minted — rides
     *    in the active-segment write the caller has already queued ahead of this. Other coverage
     *    comes from acknowledged writes or this turn's preceding adopted-segment write;
     * 2. an index write moves the numbers out of `sealedSegments` and into
     *    [LogSegmentIndex.retired]: **the commit point**, and the point at which the same move is
     *    applied in memory ([StoreAction.CommitRetirement]);
     * 3. the keys are swept;
     * 4. a later index write drops the confirmed deletions from the ledger ([ledgerSwept]).
     *
     * **Nothing here touches [sealedSegments], [sealedContents] or [retiringSegments].** That is
     * the load-bearing part, not a stylistic one. Those fields are what [encodeIndex] reads, so
     * moving a number onto the ledger while the turn was still being *built* would publish it on
     * the **next** turn's leading index write — which is emitted before that turn's
     * active-segment write, and so before anything covers it. [loadPersistedState] sweeps
     * [LogSegmentIndex.retired] unconditionally and before it reads a thing, so the next start
     * would then delete a segment whose covering write never landed: not suppression lost, but
     * records a recovery could still have read, gone. Staging the move and applying it in [commit]
     * after the ledger write returns makes that state unrepresentable — which is also what lets
     * that unconditional startup sweep be correct.
     *
     * Both crash windows are safe, and for different reasons. A crash between 1 and 2 leaves the
     * segment named as sealed and present, so recovery simply reads it and the floor re-purges
     * its ops — no loss, and the retirement re-runs on the next pass. A crash between 2 and 3
     * leaves the key present but named only by [LogSegmentIndex.retired]; the segment's records
     * are superseded, so nothing is lost, and the ledger is the only thing that keeps the key
     * reachable in a format with no key enumeration — the next start sweeps it.
     *
     * Inverting 1 and 2 would be the unsafe order, and not because records would vanish: they are
     * already invisible. It is *suppression* that would be lost. Delete a segment whose covering
     * floor never reached disk and the restarted replica holds neither the `Insert`, nor its
     * `Remove`, nor anything that refuses them — so a peer that still holds the raw ops re-admits
     * the records as live on the next [merge]. Sweeps are queued behind the writes they depend on
     * and [commit] stops at the first failed write, which is what makes the order hold rather than
     * merely be documented.
     *
     * Every outstanding ledger entry is re-swept, not just this turn's, so a delete that failed
     * once is retried without waiting for a restart. That is also why an empty [retirableSegments]
     * still emits a ledger write when the ledger is non-empty: it restates a ledger already on
     * disk, and stages nothing.
     */
    private fun retireSupersededSegments(adopting: List<Long>, coverage: Suppression, seqHighWater: Long): PendingRetirement {
        val retirable = retirableSegments(coverage)
        if (retirable.isEmpty() && retiringSegments.isEmpty()) return PendingRetirement.NONE
        val ledger = ledgerWith(retirable)
        logger.debug { "otel.logs: retiring superseded segments $retirable; ledger would be $ledger" }
        return PendingRetirement(
            staged = retirable,
            actions = buildList {
                add(
                    StoreAction.CommitRetirement(
                        // `adopting` is never a candidate — it has no `sealedContents` entry until
                        // its write returns — but the index has to keep naming it; see
                        // [adoptRemoteSegment].
                        // `seqHighWater` is [flushActiveSegment]'s projection: this write lands only
                        // after the segment writes queued above it.
                        bytes = encodeIndex(
                            sealed = sealedSegments + adopting - retirable.toSet(),
                            retired = ledger,
                            seqHighWater = seqHighWater,
                        ),
                        numbers = retirable,
                    ),
                )
                ledger.forEach { number -> add(StoreAction.Sweep(number)) }
            },
        )
    }

    // ── Health bookkeeping ─────────────────────────────────────────────────────
    //
    // MutableStateFlow.update is an atomic compare-and-set loop, so these are
    // correct under a real multi-threaded dispatcher without taking `lock` —
    // and without extending `lock`'s hold time across the durable write.

    /** Record a successful durable write of [records] records and return [ExportResult.Success]. */
    private fun success(records: Int): ExportResult {
        healthState.update { it.copy(accepted = it.accepted + records, consecutiveFailures = 0) }
        return ExportResult.Success
    }

    /**
     * Record that the store accepted a write that carried **no admitted records** — the
     * [merge] and [clear] paths. Clears [ExporterHealth.consecutiveFailures] without touching
     * [ExporterHealth.accepted].
     *
     * The split is what keeps `accepted` answering "is this device's own telemetry
     * landing?" on a gossiping replica. A merge writes a whole adopted segment and is
     * real evidence the store is up, so it must clear the failure streak; it takes
     * nothing through admission, so counting it would let a replica that has exported
     * nothing at all report a healthy climbing count.
     */
    private fun storeSucceeded(): ExportResult {
        healthState.update { it.copy(consecutiveFailures = 0) }
        return ExportResult.Success
    }

    /**
     * Record a failed export turn and return [ExportResult.Failure].
     *
     * **Bookkeeping only — this function reports nothing.** All four call sites reach it: the
     * three buffer-update failures ([exportTurn], [mergeTurn], [clearTurn]), which log their own
     * line unconditionally because each is a distinct, non-retried event, and [commit], whose
     * refused durable write *is* retried and is therefore deduplicated — against
     * [durableWriteOutage], at the call site, over exactly the population that path reports on.
     *
     * It used to dedup here, keyed on [ExporterHealth.consecutiveFailures], which this function
     * still maintains. That was wrong and is the subject of #2237: the streak counts every failure
     * above, so an unrelated buffer-update failure opened it and silenced the store's report for
     * a whole outage. [durableWriteOutage] carries the argument in full; do not merge the two back
     * together.
     *
     * [ExporterHealth.consecutiveFailures] remains what its own KDoc says — the count of turns
     * failed back-to-back, reset by `success`/[storeSucceeded]. It is a health signal for a
     * programmatic reader, not a log-dedup key.
     *
     * [update] rather than a read-then-write, so the three fields move as one CAS and two threads
     * failing at once cannot lose an increment.
     */
    private fun failure(cause: Throwable): ExportResult {
        healthState.update {
            it.copy(
                failed = it.failed + 1,
                consecutiveFailures = it.consecutiveFailures + 1,
                lastFailure = cause,
            )
        }
        return ExportResult.Failure(cause)
    }

    /**
     * Record that [recover] could not restore the persisted state.
     *
     * Deliberately does **not** touch [ExporterHealth.failed]. A failed recovery is not a failed
     * turn, and `failed` counts turns: a durable write that threw, or a turn refused because the
     * persisted state was still unreadable when it ran. Each turn refused that way counts there,
     * through [failure], and the recovery itself counts once, here.
     */
    private fun recordRecoveryFailure(cause: Throwable) {
        healthState.update { it.copy(recoveryFailed = true, lastFailure = cause) }
    }

    // ── Windowing the in-memory op-log ─────────────────────────────────────────

    /**
     * Whether the in-memory log has drifted far enough from the retained window to owe a
     * [windowPass]. Must hold [lock].
     *
     * Two arms, because the two policies drift in different ways and neither arm covers the
     * other. [BufferPolicy.DROP_OLDEST] evicts one record per arrival, so [visibleCount] is
     * pinned *at* the cap and never exceeds it — only the eviction count grows. A [merge] can
     * push [visibleCount] past the cap outright, and under [BufferPolicy.DROP_NEWEST] that is
     * the only way the log grows at all: that policy refuses arrivals rather than evicting, so
     * its eviction count is permanently zero.
     */
    private fun windowPassDue(): Boolean =
        evictionsSincePass >= maxRecords || visibleCount > maxRecords

    /**
     * Drop everything outside the retained window from the in-memory log, and absorb the
     * resulting compaction record into the active segment. Returns whether anything moved.
     * Must hold [lock].
     *
     * **Grouped, not per-eviction**, and the reason is the derived-state caches: a pass reads
     * [Rga.sequence], which is a cold lazy on every new [Rga] instance, so it costs a full
     * `computeSequence()` plus the [rebuildDerivedState] walk afterwards. Those O(N) walks are
     * exactly what the incremental `tail`/[visibleCount]/[seenIds] caches exist to keep off the
     * export path (#1860). Running once per [maxRecords] evictions amortises them back to O(1)
     * per record; running per eviction would put an O(N) walk back on every single export.
     *
     * The drop reaches disk through [activeSegment]: [Rga.piece] merges the delta — a raised
     * floor, plus an [RgaOp.Compact] for any foreign author's dots the pass took — into it and
     * purges the segment's own ops beneath it, so the segment write that follows carries the
     * drop forward. Recovery unions the segments — the *sealed* ones still hold the dropped
     * `Insert`s — and the merged floor and `Compact` purge them there too. That is also what
     * makes a sealed segment retirable: once every op it holds is purged out of the union it
     * contributes nothing, so the caller follows the active-segment write with
     * [retireSupersededSegments] and the bytes leave the store as well as the log.
     */
    private fun windowPass(retain: Int = maxRecords): Boolean {
        evictionsSincePass = 0
        val dropped = withOlderOwn(idsOutsideWindow(retain) ?: return false)
        // PastUnheld, not dropWindow: a recovery that raised the seq past an unread segment left
        // a hole in this replica's seqs, and dropWindow's floor stops at it, turning every later
        // own drop into a Compact that pins its segment for good (#3447). withOlderOwn is what
        // makes crossing it right: the pass drops every own record that arrived before one it
        // drops, so the hole's records, which arrived earlier still, are dropped with them.
        val (newLog, delta) = log.dropWindowPastUnheld(author, dropped) ?: return false
        // dropWindow returns null only for an EMPTY drop set; a set that changes nothing —
        // ids already under the floor, or never delivered here — comes back as this very
        // state with an inert delta. Persisting that would rewrite the segment for nothing.
        if (newLog === log) return false
        installDrop(newLog, delta)
        return true
    }

    /**
     * Raise this replica's floor to its seq high-water, past ids it does not hold. [clear]'s second
     * step, after a pass at `retain = 0` has dropped everything held. Must hold [lock].
     *
     * The pass's floor walk ends at the highest own seq it drops. A recovery that could not read a
     * sealed segment raised the seq past that segment's ids, and when the segment holds this
     * replica's newest ids no dropped seq lies above them, so the walk leaves them open
     * ([Rga.dropWindowPastUnheld]). Their records would then come back when a later start reads
     * the segment, or when a peer that holds them merges (#3513). Here the clear forgets them too.
     *
     * The high-water can run past seqs never minted (the index's mint claim), which costs nothing:
     * this replica mints only past it. A peer's record anchored on one of these ids re-roots to
     * HEAD, as one anchored on a held id the pass dropped already does.
     */
    private fun dropUnheldOwn() {
        val (newLog, delta) = log.dropAllOwn(author) ?: return
        installDrop(newLog, delta)
    }

    /** Install a drop's new [log] and put its [delta] into [activeSegment]. Must hold [lock]. */
    private fun installDrop(newLog: Rga<LogRecord>, delta: Patch<Rga<LogRecord>>) {
        log = newLog
        activeSegment = activeSegment.piece(delta)
        activeOpCount = opCountOf(activeSegment)
        rebuildDerivedState()
    }

    /**
     * [outside], plus every id of this replica's that arrived before the newest of its own in
     * [outside]: the records the window means to drop, in **arrival** order. Must hold [lock].
     *
     * The window is cut in list order ([idsOutsideWindow]), and for this replica's records list
     * order is arrival order until something reorders the list. A restart past an unread segment
     * does: the next records are inserted after the loaded log's tail, and when the segment is read
     * back its records are siblings with a lower lamport, so they sort **after** everything minted
     * since. The cut then reaches newer records first, and the returned ones, visible or already
     * tombstoned, sit inside the window behind them. Each held own record the pass keeps blocks the
     * floor ([Rga.dropWindowPastUnheld]), so every later own drop became an `RgaOp.Compact` and
     * pinned its segment; trailing tombstones blocked it for good (#3447).
     *
     * Seq order is this replica's arrival order, so the ids added here are exactly the own records
     * that arrived before one the window drops. Dropping them makes the cut the one a list in
     * arrival order would have had. A foreign author's ids carry no such order and are left to
     * the list.
     *
     * Visible records dropped here are not counted on [ExporterHealth.dropped], as the visible
     * records a pass over a merged log drops are not: they are older than records already dropped.
     */
    private fun withOlderOwn(outside: Set<RgaId>): Set<RgaId> {
        val newestDropped = outside.maxOfOrNull { if (it.replicaId == author) it.seq else 0L } ?: return outside
        if (newestDropped == 0L) return outside
        val older = log.sequence.filter { it.replicaId == author && it.seq < newestDropped && it !in outside }
        return if (older.isEmpty()) outside else outside + older
    }

    /**
     * Every id in [log] that falls outside a retained window of [retain] visible records
     * — the leading prefix of [Rga.sequence], once [olderLogsFirst] has put each device's logs in
     * order, found by walking back from the end and counting visible ids. `null` when nothing falls
     * outside. Must hold [lock].
     *
     * Tombstones inside the window are retained along with it and counted against nothing;
     * tombstones in the prefix are dropped with it, which is the point — an evicted record's
     * `Insert` *and* its `Remove` both leave the log. A run of another author's tombstones that
     * trails every visible record is never in the prefix while `retain > 0`, and no other rule
     * here cuts it; its author's own pass clears it (#3528, and the class KDoc). At `retain = 0`
     * ([clear]) it is cut with everything else, below.
     *
     * At `retain = 0` the loop breaks on its first iteration with `cut` still at
     * `sequence.size`, so every id comes back — which is what makes [clear] the same pass
     * as an ordinary window pass rather than a second code path. An empty log still
     * returns `null` (`cut == 0`), so clearing one owes no write.
     */
    private fun idsOutsideWindow(retain: Int): Set<RgaId>? {
        val sequence = olderLogsFirst(log.sequence)
        val tombstones = log.tombstones
        var visibleSeen = 0
        var cut = sequence.size
        for (i in sequence.indices.reversed()) {
            if (visibleSeen == retain) break
            if (sequence[i] !in tombstones) visibleSeen++
            cut = i
        }
        if (cut == 0) return null
        return sequence.subList(0, cut).toSet()
    }

    /**
     * Recompute [tail], [visibleCount] and [seenIds] from [log] in one pass.
     *
     * The entry point for the events that change the log in ways nothing can thread forward:
     * a [merge], and a drop installed by [installDrop], which a [windowPass] and [clear]'s
     * [dropUnheldOwn] both reach. [recover] does not call it: it walks the entries outside the
     * lock and assigns them through [installDerivedState]. Tombstoned entries are
     * excluded by [Rga.entries], so an evicted record's dedup slot is freed for re-use.
     *
     * Must be called with [lock] held.
     */
    private fun rebuildDerivedState(): Unit = installDerivedState(log.entries())

    /**
     * Assign [tail], [visibleCount] and [seenIds] from an already-materialized
     * [Rga.entries] list.
     *
     * Split out from [rebuildDerivedState] so [recover] can do the O(N) walk
     * *outside* the lock and leave only this assignment inside it: the walk can
     * throw, the assignment cannot, so a failure there cannot leave [log] swapped
     * with stale derived state (#1860).
     *
     * Must be called with [lock] held.
     */
    private fun installDerivedState(entries: List<Pair<RgaId, LogRecord>>) {
        tail = entries.lastOrNull()?.first ?: RgaId.HEAD
        visibleCount = entries.size
        seenIds.clear()
        entries.forEach { (rgaId, record) -> seenIds[record.recordId] = rgaId }
    }
}

/** Maximum number of [LogRecord]s buffered in memory before eviction. */
public const val DEFAULT_MAX_LOG_RECORDS: Int = 10_000

/**
 * Default operations per persisted log segment — the ceiling on how many bytes one
 * [WarpLogRecordExporter.export] rewrites, outside the one whole-log adopt an export owes after
 * a refused merge.
 *
 * At the ~491 bytes/record measured against a real device's accumulated store, a
 * segment is ~123 KB: small enough that a per-record rewrite is cheap on a phone's
 * flash, large enough that the default 10,000-record buffer needs only ~40 keys,
 * which recovery reads once at startup. It is a pure tuning knob — correctness does
 * not depend on it, and two replicas need not agree on it.
 */
public const val DEFAULT_LOG_SEGMENT_OPS: Int = 256
