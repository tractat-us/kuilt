@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalVersionOverloading::class)

package us.tractat.kuilt.quilter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.ScopedCloseable
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.checkNoRealTimeUnderTestDispatcher
import us.tractat.kuilt.core.checkNotUnderTestDispatcher
import us.tractat.kuilt.core.describeForLog
import us.tractat.kuilt.core.flushFromThisDevice
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.crdt.piece
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("us.tractat.kuilt.crdt.Quilter")

/**
 * How many of its own recent state roots a [Quilter] keeps, so that a dominated
 * [QuiltMessage.VectorDigest] carrying one of them ends the run toward
 * [QuilterConfig.dominatedDigestBackstop] (#3629).
 *
 * A root is recorded each time one is computed for a state not already in the ring, which is at
 * most once per digest sent or received. So the ring turns over once per distinct state that lived
 * through a digest, not once per tick, and on a busy hub digesting several peers while the state
 * churns that can be faster than once a second. 16 covers the lag of a link a whole state should
 * cross on a quiet replica, and less on a busy one, where the ring then misses and the backstop
 * asks as it did before #3629, never worse. Each dominated digest compares against all of them,
 * 16 longs, cheaper than the root it is checked beside.
 */
internal const val RECENT_ROOTS: Int = 16

/**
 * How long one delta is not replayed again, whoever asks for it ([QuiltMessage.Resend]), or half of
 * [QuilterConfig.resendRetryInterval] if that is less. A replay goes to the whole room, so one is
 * enough for all who lack the delta, and no peer can buy more of them with small frames. A requester
 * whose replay was lost asks again after a whole interval, and that is always answered.
 */
internal val REPLAY_PAUSE: Duration = 5.seconds

/**
 * The most that writes held back are joined to, however much a frame may carry. Everything behind a frame
 * waits for the whole of it. One write alone may be larger, and so may a whole state.
 */
internal const val LARGEST_JOINED_BYTES: Int = 256 * 1024

/** For how many authors a [Quilter] remembers a place that its digests do not carry: about 25 kB, or more where a peer's digest names more. */
internal const val REMEMBERED_CURSORS: Int = 256

/**
 * Configuration for [Quilter].
 *
 * @param evictionAfter how long a peer can be absent from [Seam.peers] before it
 *   is evicted from the known peers. Absent-and-silent peers pin the pending-delta
 *   buffer; eviction releases that pin. A peer that reappears after eviction
 *   will receive a fresh [QuiltMessage.FullState].
 * @param antiEntropyInterval how often the background eviction check runs.
 * @param resendRetryInterval how long to wait before re-emitting a [QuiltMessage.Resend]
 *   when the first Resend is itself dropped and no further inbound traffic triggers
 *   re-detection. The timer is cancelled when the gap closes. In a low-traffic system
 *   this is the only mechanism that heals a gap whose first Resend was lost.
 * @param fullStateRetryInterval how long to wait before re-sending a [QuiltMessage.FullState]
 *   to a peer when the initial snapshot may have been dropped. The timer is cancelled
 *   when any message from that peer is received, confirming it is alive and reachable.
 * @param fullStateRetryLimit maximum number of FullState retry attempts per peer before giving up.
 *   A value of 10 means up to 10 retries (11 total send attempts) before the timer is abandoned.
 * @param strictTestGuard When `true`, throw [IllegalStateException] at construction
 *   time if the owning [kotlinx.coroutines.CoroutineScope] contains a
 *   `kotlinx.coroutines.test.TestDispatcher`. When `false` (the default), emit a
 *   warning to stdout instead. Set to `true` in tests that want to assert the guard
 *   fires. Leave `false` in production — the guard is informational there. It does not govern
 *   the real-time check, which always throws: under a `TestDispatcher`, a [Quilter] whose clock or
 *   random is still its real-time default fails at construction whatever this and
 *   [expectVirtualTime] say.
 */
public data class QuilterConfig(
    val evictionAfter: Duration = 5.minutes,
    val antiEntropyInterval: Duration = 1.minutes,
    val resendRetryInterval: Duration = 30.seconds,
    val fullStateRetryInterval: Duration = 30.seconds,
    val fullStateRetryLimit: Int = 10,
    val strictTestGuard: Boolean = false,
    /**
     * Suppresses the TestDispatcher warning for tests that intentionally run a real
     * [Quilter] under `UnconfinedTestDispatcher`. Has no effect in production.
     * Default `false`: warn as usual. See [strictTestGuard].
     *
     * It does not silence the real-time check: a [Quilter] that expects virtual time but still
     * reads [MonotonicMillis.System] or [kotlin.random.Random.Default] throws at construction
     * regardless.
     */
    val expectVirtualTime: Boolean = false,
    /**
     * How long this replica waits for the answer to its one outstanding
     * [QuiltMessage.FullStateRequest] before it may ask again (#3617).
     *
     * A replica keeps **at most one** whole-state request in flight, across all its peers, not one
     * per peer: while one is outstanding, a mismatched [QuiltMessage.VectorDigest] from any peer asks
     * for no whole state. The request clears when a [QuiltMessage.FullState] from the asked peer arrives,
     * when that peer leaves or is evicted, or when this timeout runs out. The timeout is what heals a
     * lost request or a lost reply.
     *
     * **A timeout shorter than the link's lag makes this a rate limiter, not an in-flight bound.**
     * If the reply takes longer than this to arrive, the request expires while the reply is still
     * queued, the next mismatched digest asks again, and a second whole state is in flight. The
     * bound then caps requests at one per timeout rather than at one outstanding. Set it above the
     * worst lag you expect a whole state to take to cross the link.
     *
     * A large timeout costs nothing per join: the first digest a peer sends on a new link is
     * normally its first-contact announcement, which the peer will not answer a request for, so a
     * request it prompts does not hold the bound.
     */
    @IntroducedAt("0.7.7") val fullStateRequestTimeout: Duration = 30.seconds,
    /**
     * How many mismatched [QuiltMessage.VectorDigest]s in a row from one peer this replica ignores
     * while that peer has not yet acknowledged all of this replica's own deltas (#3617).
     *
     * A digest compares the sender's state against ours. When the sender has not acked our latest
     * delta and that delta is younger than [antiEntropyInterval], the mismatch is most likely our
     * own write still on its way to it, and asking for its whole state would ship a state that is
     * about to converge anyway. So the request is skipped. An unacked delta older than that is
     * presumed lost, as after a partition, and is never a reason to skip. The skip is capped too,
     * because a replica writing more often than the interval always has a young delta and the
     * digest exchange is the only backstop for a relayed delta that was lost: after this many
     * consecutive skips from one peer the next mismatch requests anyway, and the count starts
     * again. A matched digest or a sent request resets it. `0` never skips.
     *
     * Applies only to peers in the delta-target set, the peers this replica pushes deltas to: a
     * peer outside it never receives our deltas, so it never acks them, and the skip would only
     * slow its backstop down.
     */
    @IntroducedAt("0.7.7") val staleDigestSkipLimit: Int = 3,
    /**
     * How long this replica goes on asking nothing of one peer whose
     * [QuiltMessage.VectorDigest]s mismatch while showing nothing we lack (#3622).
     *
     * A digest whose vector is at or below ours on every replica is stale or behind: the sender
     * has not yet seen our latest, and it will ask us, so its whole state is not worth asking for.
     * But a vector cannot see everything a state holds. Two replicas that started from different
     * `initial` states differ in a way no vector records, and then the one whose vector dominates
     * would never ask. So once a run of such digests from one peer has lasted this long, the next
     * one asks for the whole state anyway, through the same bounds as any other request. A matched
     * digest, a request sent, or a digest that shows something we lack ends the run. So does a
     * digest whose root is one of this replica's own last few roots (#3629): the sender then holds
     * a state we once held, which has nothing we lack, so a lagging reader of a writer is no
     * longer asked once per backstop period. A sender whose root matches none of them still
     * reaches the backstop.
     * Only roots this replica computed, for a digest it sent or received, are remembered, and
     * under churn from more than one writer the sender's state is rarely one we held. `0` asks
     * every time.
     */
    @IntroducedAt("0.7.7") val dominatedDigestBackstop: Duration = 30.seconds,
) {
    init {
        require(fullStateRequestTimeout.isPositive()) {
            "fullStateRequestTimeout must be positive, was $fullStateRequestTimeout"
        }
        require(staleDigestSkipLimit >= 0) { "staleDigestSkipLimit must not be negative, was $staleDigestSkipLimit" }
        require(!dominatedDigestBackstop.isNegative()) {
            "dominatedDigestBackstop must not be negative, was $dominatedDigestBackstop"
        }
    }
}

/**
 * A provider of monotonic time in milliseconds. [Quilter]'s default is [System]; tests pass a
 * controlled counter.
 */
public fun interface MonotonicMillis {
    public fun now(): Long

    /**
     * The clock [Quilter] uses when none is given: the platform's monotonic source
     * (`kotlin.time.TimeSource.Monotonic`), as milliseconds elapsed from an arbitrary fixed origin.
     *
     * A type that wraps a [Quilter] and takes a clock of its own should default that clock to this
     * object and pass it on, rather than build another from `TimeSource.Monotonic`. It is the very
     * object [Quilter]'s own defaults name, so a check that recognises the default clock by
     * identity sees through the wrapper too.
     *
     * It reads real time, so under a `kotlinx.coroutines.test.TestDispatcher` it disagrees with
     * everything else in the test, which runs on virtual time. A test injects
     * `MonotonicMillis { testScheduler.currentTime }` instead.
     *
     * @sample us.tractat.kuilt.quilter.sampleForwardDefaultClock
     */
    public object System : MonotonicMillis {
        private val origin = kotlin.time.TimeSource.Monotonic.markNow()
        override fun now(): Long = origin.elapsedNow().inWholeMilliseconds
    }
}

/**
 * Runs any [Quilted] CRDT live over a [Seam], providing eventually-consistent
 * multi-peer replication via a simple delta-propagation protocol.
 *
 * **Precondition — one instance per `(replica, CRDT type)` pair.** Running two
 * `Quilter<S>` instances with the same [replica] concurrently in the
 * same process breaks the delta GC protocol: both will mint deltas starting at
 * `seq = 1`, colliding on sequence numbers. The recipient cannot distinguish
 * them and will silently drop or misorder deltas, leaving replicas permanently
 * diverged. This is the same class of collision that the `BoundedCounter`
 * single-dimension fix addressed in a prior release. Create exactly **one**
 * `Quilter<S>` per `(replica, CRDT type)` per process.
 *
 * ## Protocol
 * - **[apply]** applies a local mutation, updates [state], and broadcasts a [QuiltMessage.Delta]
 *   to all current peers. Each delta is tagged with a monotonic [seq].
 * - While the broadcasts of earlier writes are still waiting in the seam and together weigh more
 *   than the encoded state, new writes are held back, joined into one delta, and numbered when it
 *   is sent (#4452). [Seam.broadcast] is one call for every peer, so while one peer has stopped
 *   reading, the others wait for those writes too.
 * - On receiving a [QuiltMessage.Delta], the state is joined and an [QuiltMessage.Ack]
 *   is sent back to the original sender.
 * - On receiving an [QuiltMessage.Ack], the acker's progress is recorded; once every
 *   known peer has acked through a seq, all deltas at or below that seq are GC'd.
 * - On first contact with a new peer, a [QuiltMessage.FullState] is sent so the
 *   late joiner converges immediately without waiting for a delta replay, plus a
 *   [QuiltMessage.VectorDigest] of what this side has seen.
 * - On the anti-entropy tick, a [QuiltMessage.VectorDigest] — a hash of the state, not the
 *   state — goes to one random peer. When that peer's own root differs and the digest shows
 *   something it lacks, it asks: for a missing range with a [QuiltMessage.Resend], or for the
 *   whole state with a [QuiltMessage.FullStateRequest], answered with a [QuiltMessage.FullState].
 * - A [QuiltMessage.FullState] nobody asked for that lands strictly behind this replica's state,
 *   such as a rejoining peer's first contact, is answered with this replica's whole state at once
 *   (#828), as a [QuiltMessage.StateReply]. A [QuiltMessage.StateReply], or a requested
 *   [QuiltMessage.FullState], that lands behind draws a digest instead, so two lagged peers that
 *   both write do not bounce whole states (#3629).
 * - A [QuiltMessage.Delivered] gossips this replica's contiguous delivered version vector,
 *   the matrix-clock row that drives causal-stability GC for dot-carrying CRDTs.
 *
 * ## Gap detection (Rung 12b)
 * Per-sender receive-sequence tracking detects dropped or reordered deltas:
 * - Out-of-order deltas are buffered and applied in order once the gap is filled.
 * - Missing ranges trigger a [QuiltMessage.Resend] to the original sender.
 * - Duplicate or stale deltas are re-acked and silently dropped. One that holds something the state
 *   lacks is neither: its sender has started numbering again, so its receive cursor does too (#3692).
 * - [QuiltMessage.Resend] causes this replica to re-broadcast the buffered pending
 *   deltas for the requested range. It sends the requester one [QuiltMessage.FullState]
 *   instead when part of the range has been GC'd, or when the deltas together weigh more
 *   than the encoded state (#4452): a peer that far behind catches up faster from a snapshot.
 *   A state over [Seam.maxPayloadBytes] could not be sent, so there the deltas are replayed, and
 *   so they are for a requester that could not read our last whole state.
 *
 * ## A write that is too large
 * A write goes to the peers as one message, and a connection has a limit for those ([Seam.maxPayloadBytes]).
 * A write over it throws [WriteTooLarge], and nothing has changed then. Its message has this class's own
 * header in it, so a value a little under the limit can be too large as well.
 *
 * **The limit can fall when somebody joins**, since the newcomer's link may carry less. A write just before that
 * may be accepted and then not reach them, or not reach anybody. Every later write of this replica waits
 * behind it at each peer that did not get it. The same goes for a whole state that has grown over the limit: a peer that needs
 * it to catch up stays behind. Both are logged as warnings, with the size and the limit (#3144).
 *
 * The limit used is the last one read: as peers come and go, with each send, and after a refusal.
 * **With nobody connected the last limit stays.** A connection with no link has none to tell, and the peer that comes
 * back most likely brings the old one. So an app hears of a write that is too large while it is offline, and not when it is
 * too late to change. A new `Quilter` that has not met anybody has no limit yet.
 *
 * **The last limit also stays when the peers left have none to tell.** Say the guest with the smallest limit goes, and the
 * links to the others name none, as a WebSocket does. Writes over the old limit are then still refused, until a link tells
 * a new one or you make a new `Quilter`. The seam says the same, `null`, while a member of a room is reconnecting, and
 * a write that was accepted then could hold up every later one (#4864).
 *
 * ## Peers on another build
 * Members of a room need not run the same version. A field or a kind of message this build does not
 * know is skipped. A *state* it cannot take is another matter: it is dropped and not acked, and
 * nothing its author writes afterwards is taken either, since a delta after a gap is never applied
 * out of order. A later whole state from that peer that this build can take ends it.
 *
 * There are three causes, and each logs one warning for each peer:
 * - A newer kuilt says that its state needs a newer reader. The peer is then in [peersAhead], and
 *   only an update of this app helps.
 * - The app's own serializer refuses the bytes, as when a newer version of the app writes a value
 *   this one does not know.
 * - [Quilted.piece] throws, as for two [us.tractat.kuilt.crdt.BloomFilter]s of different sizes. The
 *   warning then carries what it threw. An [Error] is not caught, and neither is a cancellation.
 *
 * ## Peer eviction
 * Peers absent from [Seam.peers] beyond [QuilterConfig.evictionAfter] are
 * evicted from the known-peer set, releasing their buffer pin. They receive a fresh
 * [QuiltMessage.FullState] if they rejoin.
 *
 * ## Closing
 * **[close] loses a write that has not left yet.** [apply] returns once [state] holds the write, with
 * the frame still queued on this replica's own scope, and [close] cancels that scope. So the natural
 * teardown is the one that fails:
 *
 * ```kotlin
 * quilter.apply(departingPresence)   // queues the broadcast on the replica's scope
 * quilter.close()                    // cancels that scope, and the queued broadcast with it
 * ```
 *
 * A peer that left cleanly then lingers as present on the others until something else times it out.
 * A `yield()` between the two calls does not fix it: it carries the send as far as its first
 * suspension inside the seam, and [close] cancels it there instead.
 *
 * Use [drainAndClose] when the last write matters. [close] stays as it is for everything else, since
 * it is non-suspending and required by [AutoCloseable], and it is inherited from [ScopedCloseable],
 * which is why this warning lives here rather than on [close] itself.
 *
 * @param replica this peer's [ReplicaId], which names its stream of deltas.
 *   **Prefer a new one for each `Quilter`**, from [freshReplicaId]. Every new `Quilter` numbers its deltas from 1 again.
 *   A peer that still holds an earlier `Quilter`'s receive cursor for this id starts counting again
 *   when a new delta carries something it lacks, which costs at most a [QuiltMessage.Resend] round
 *   trip while the link loses nothing. If it does lose a delta, that one can wait for anti-entropy.
 *   So does every new delta at a peer whose build predates this (#3692), since it drops them as
 *   duplicates. The CRDT ids the state mints under follow the looser rule on [ReplicaId].
 * @param seam the [Seam] to ride. Collect [Seam.incoming] exactly once — this class
 *   takes sole ownership of the incoming stream.
 * @param initial the starting state (typically the CRDT's zero/empty value).
 * @param stateSerializer the [KSerializer] for [S], which writes and reads the state in each frame.
 *   Equal states must encode to equal bytes, or no two replicas' digests ever match.
 * @param scope the [CoroutineScope] whose [Job] becomes the parent of the replicator's
 *   owned child job. In tests, pass `backgroundScope` from [kotlinx.coroutines.test.TestScope]
 *   so infinite-running collectors are cancelled cleanly at test end without raising
 *   [kotlinx.coroutines.test.UncompletedCoroutinesError].
 * @param config replication behaviour tuning (eviction TTL, anti-entropy interval).
 * @param clock monotonic time source; defaults to [MonotonicMillis.System]. Under a
 *   `kotlinx.coroutines.test.TestDispatcher` construction throws while it is the default; see the
 *   test-dispatcher guard below.
 *
 * **Test-dispatcher guard.** If the scope contains a `kotlinx.coroutines.test.TestDispatcher`,
 * a diagnostic is emitted because [runAntiEntropy] uses real-clock [kotlinx.coroutines.delay] —
 * under virtual time those delays never advance automatically, causing tests to deadlock silently.
 * Either use `UnconfinedTestDispatcher` (delays execute eagerly) or advance virtual time via
 * `testScheduler.advanceTimeBy(…)` if you must use `StandardTestDispatcher`.
 * [QuilterConfig.expectVirtualTime] silences that diagnostic, and [QuilterConfig.strictTestGuard]
 * turns it into a throw. A second check neither of them touches, and which always throws: under a
 * `TestDispatcher`, a [clock] still at [MonotonicMillis.System] reads real time, and a [random]
 * still at [Random.Default] draws differently on every run, while the test runs on virtual time.
 * Construction fails with [IllegalStateException] naming each one, so a test injects both:
 * `clock = MonotonicMillis { testScheduler.currentTime }` and `random = Random(seed)`. Outside a
 * `TestDispatcher` neither default is checked, so production keeps them.
 */
public class Quilter<S : Quilted<S>>(
    public val replica: ReplicaId,
    private val seam: Seam,
    initial: S,
    stateSerializer: KSerializer<S>,
    scope: CoroutineScope,
    private val config: QuilterConfig = QuilterConfig(),
    private val clock: MonotonicMillis = MonotonicMillis.System,
    /**
     * Binary format used to encode and decode the **state** in each [QuiltMessage]. The message
     * around it is always kuilt's own CBOR.
     *
     * Defaults to `Cbor { alwaysUseByteString = true }`, which writes a [ByteArray] in the state as a byte string.
     * Give a [Cbor] of your own the same setting. Without it such an array is a list of numbers, at up to twice the size, and
     * a [us.tractat.kuilt.crdt.HyperLogLog] holds one. Any [Cbor] given here reads behind [us.tractat.kuilt.core.BoundedCbor],
     * which refuses a peer's false lengths; another format is used as it is. Override in tests or for
     * CRDTs whose serializer requires a custom [kotlinx.serialization.modules.SerializersModule]
     * (e.g. [us.tractat.kuilt.crdt.Rga] with a generic value type).
     *
     * Every member has to use the same settings: other settings write other bytes, and then no
     * digest matches. Leave unknown fields refused, as [Cbor] does. A format that skips them lets two
     * replicas hold the same write with different values, and they never agree again.
     */
    binaryFormat: BinaryFormat = STATE_FORMAT,
    /**
     * Narrows the peers this replica pushes deltas *to* and GCs *against*, out of the
     * full membership. The default — identity, i.e. all of `knownPeers` — preserves
     * existing behaviour for a `MeshSeam` or `LinkSeam`.
     *
     * Supply a sparse selector (e.g. the ~k active neighbours from a `GossipSeam`) to
     * reduce the GC watermark from `min over N` to `min over k`. Peers excluded from this
     * set never pin the pending-delta buffer; they still converge because the anti-entropy
     * backstop ([reconcileWithRandomPeer]) sends a [QuiltMessage.VectorDigest] to a peer drawn
     * from the **full** membership every round, and a peer that is behind necessarily has a
     * different root, so it asks for and merges the full state. State ships only when it is
     * needed, but the backstop still reaches every peer in full membership. Convergence no
     * longer depends on every peer acking every delta.
     */
    private val deltaTargets: (Set<PeerId>) -> Set<PeerId> = { it },
    /**
     * RNG for anti-entropy peer selection. Each reconcile round picks one random peer from
     * the full membership and sends it a [QuiltMessage.VectorDigest]; the current post-merge full
     * state follows only if that peer's root differs and it asks. The merge is idempotent
     * (join-semilattice), so the order or frequency of reconcile rounds does not affect the
     * final converged value.
     *
     * Defaults to [kotlin.random.Random.Default] in production. A test under a
     * `kotlinx.coroutines.test.TestDispatcher` must inject a **seeded** [kotlin.random.Random]:
     * construction throws while this is still the default, since the peer-selection sequence
     * would differ on every run.
     */
    private val random: kotlin.random.Random = kotlin.random.Random.Default,
) : ScopedCloseable(scope) {
    private val codec = QuiltCodec(stateSerializer, binaryFormat)

    /**
     * The replicator's truth (#4128): its state and the views published with it. Read and
     * written only under [lock]. A section reads these, never the public flows: those show what
     * was last published, which another thread's section can have moved past, and which the
     * opt-in [writeWithoutPublishing] leaves behind on purpose.
     */
    private val truth = Truth(initial)

    /**
     * Guards every mutation of the plain replicator state (`nextSeq`, `pendingDeltas`,
     * `knownPeers`, `ackedThrough`, `expectedReceiveSeq`, `pendingInbound`, `frontiers`,
     * `monotonicStableCut`, `lastSeenAt`, `stoppedAt`, the retry-job maps) and [truth].
     *
     * Four contexts read-modify-write that state — public [apply] (any caller thread) plus the
     * three `launchIn(scope)` collectors ([dispatch] over `seam.incoming`, [onPeersChanged] over
     * `seam.peers`, and [runAntiEntropy]) — and a consumer may run them under a multithreaded
     * dispatcher. This coarse **reentrant** lock serialises them (ADR-003 §4.6 W2). Reentrant ⇒ the
     * rule is uniformly "touch state only under `lock`", composable as helpers call one another.
     *
     * **No collector is resumed and no coroutine is started under it** (#4128). A section changes
     * [truth] and the private maps and leaves its effects with the lock: every send and timer is
     * created unstarted and started by [launchAfterRelease] once the outermost section on the stack
     * lets go, and the view the section changed is published then too, by the lock itself, which
     * alone holds the flow. So a collector of [state] that calls back into a type whose own lock is
     * taken before this one, as a heddle node's is, cannot close a cycle through it, on any
     * dispatcher. What still runs under it: [deltaTargets], `transform`, the state's serializer and
     * its [Quilted.piece], and [clock], all pure by contract.
     */
    private val lock: ReplicatorLock<S> = ReplicatorLock(
        initial = truth.view(),
        snapshot = truth::snapshot,
        checkPublish = if (runsOnATestDispatcher(scope)) ::checkPublishIsTheJoin else null,
    )

    /**
     * Whether the calling thread is inside one of this replicator's locked sections: a local
     * [apply] or [mutate], a merge of a peer's delta or whole state, or any of the bookkeeping the
     * replicator does under its lock.
     *
     * Since #4128 no consumer code runs there but the pure callbacks named on the lock, such as a
     * `transform` passed to [mutate]: a collector of [state] is resumed once the section has let
     * go, on every dispatcher, so it reads `false`.
     *
     * Another thread's section never makes it `true`: the answer is read under the lock, which that
     * section holds throughout, so a caller on another thread waits it out (a synchronous critical
     * section, never a suspension) and then reads `false`. That wait can be long, since a full-state
     * encode and the decode and merge of each incoming frame run under the lock, so ask holding no
     * lock of your own. A test's witness, here and in `:kuilt-heddle`.
     */
    @QuilterInternalApi
    public fun isLockHeldByThisThread(): Boolean = lock.isHeldByThisThread()

    /**
     * Runs [block], which writes this replicator through [apply], [mutate] or [mutateOrSkip], under
     * its lock, and publishes **nothing** when it returns (#4128). The views it changed, and the
     * frames and timers it started, wait for [publish], or for the next write or merge on any
     * thread, whichever comes first.
     *
     * For a type that wraps this replicator under a lock of its own, taken before this one: it
     * writes through here while it holds its lock, reads [current] rather than [state] there, and
     * calls [publish] once it has let go, so no collector of [state] is resumed under its lock
     * either. [block] runs under this replicator's lock, so it should do nothing but write.
     */
    @QuilterInternalApi
    public fun <T> writeWithoutPublishing(block: () -> T): T = lock.deferred(block)

    /**
     * Publishes whatever [writeWithoutPublishing] left unpublished before it returns, and starts the
     * sends it left unless another thread's section has already started them. Call it holding no
     * lock: collectors of [state] may run inline here. Does nothing when nothing is waiting.
     */
    @QuilterInternalApi
    public fun publish(): Unit = lock.section {}

    /**
     * The state as this replicator holds it now, including writes [writeWithoutPublishing] has not
     * published yet. [state] can lag it; this cannot. Read without taking this replicator's lock, so
     * a caller holding a lock of its own never waits here behind another thread's long section (a
     * full-state encode, or the decode and merge of a frame): it reads the last state any section
     * wrote, which is the join of everything merged so far, its own writes included.
     */
    @QuilterInternalApi
    public val current: S get() = truth.latestState

    /**
     * The state as last published. A write publishes before it returns, so a caller reads its own
     * write here; another thread's write that has let the lock go may not have landed yet (#4128).
     */
    public val state: StateFlow<S> = ViewField(lock.published) { it.state }

    /**
     * The causal-stability watermark: the highest sequence number that every current delta
     * target has acknowledged. The delta targets are what the `deltaTargets` selector picks
     * out of the known peers; with the default selector that is every known peer. Advances
     * monotonically — it never decreases.
     *
     * With no delta target, nobody can acknowledge a write, so the flow does not move. The
     * buffered deltas are collected without it: a peer that arrives later gets a
     * [QuiltMessage.FullState] on first contact instead.
     *
     * A newly-joined peer receives a [QuiltMessage.FullState] that already reflects
     * any compacted history, so it does not need to acknowledge old deltas before the
     * watermark can advance. Consequently a late-joiner's absence from [ackedThrough]
     * does not drag the watermark backward: the flow stays at its last value until the
     * peer actually acks (or is evicted). Eviction of a lagging peer may legitimately
     * raise the watermark.
     *
     * **An app cannot count its own writes against this.** Behind a slow link several writes are
     * joined into one delta with one sequence number (#4452), so after ten writes the flow may never
     * reach 10. It says how far the numbered deltas have been acknowledged, and not which writes.
     *
     * Emits `0L` until at least one delta has been universally acknowledged.
     */
    public val universalAckFlow: StateFlow<Long> = ViewField(lock.published) { it.universalAck }

    /**
     * The peers that run a **newer kuilt** than this one can follow: each has sent a state that says a
     * reader must know something this build does not. Nothing in such a state was applied, so from
     * then on this replica may lack what that peer writes, and [state] can fall behind for good. The
     * app should ask its user to update.
     *
     * A peer stays here until it is evicted ([QuilterConfig.evictionAfter]), also if a later state of
     * its can be read again. A state that the app's own serializer refuses adds nobody here: that is
     * the app's own version, and it is logged as a warning. What an app does about that is in
     * [`docs/usage.md`](https://github.com/tractat-us/kuilt/blob/main/docs/usage.md#when-people-in-a-room-run-different-versions-of-your-app).
     *
     * @sample us.tractat.kuilt.quilter.sampleQuilterPeersAhead
     */
    public val peersAhead: StateFlow<Set<PeerId>> = ViewField(lock.published) { it.peersAhead }

    /**
     * This replica's **delivered** version vector: `author → highest contiguous
     * (gap-free) seq this replica has applied`, derived from the current merged
     * [state]'s [Quilted.causalDots]. Recomputed on every state change (local apply
     * and inbound delta), so it never carries an incremental-contiguity bug — a gap
     * in an author's dots truncates that author's high-water at the gap.
     *
     * This is the per-replica matrix-clock row of the causal-stability barrier
     * (ADR-003 addendum v3, #262): it is gossiped via [QuiltMessage.Delivered]
     * and folded into peers' matrices. Empty for CRDTs that expose no dots (the whole
     * delta-state zoo); populated for [us.tractat.kuilt.crdt.Rga].
     */
    public val deliveredLocal: StateFlow<VersionVector> = ViewField(lock.published) { it.delivered }

    /**
     * The matrix clock: `peer → that peer's last-gossiped delivered VV`. Populated by
     * inbound [QuiltMessage.Delivered]; consumed by [recomputeCut] to derive the
     * stable cut and frontier. Mutated only under [lock] (ADR §4.6 W2 — see [recomputeCut] /
     * [evictStalePeers]).
     */
    private val frontiers: MutableMap<PeerId, VersionVector> = mutableMapOf()

    /** The replica id that each row in [frontiers] came under, which tells a peer that started again from a word that is late. Under [lock]. */
    private val frontierWriters: MutableMap<PeerId, ReplicaId> = mutableMapOf()

    /** Exposed internally so tests can observe the matrix clock. */
    internal val frontiersForTest: Map<PeerId, VersionVector> get() = frontiers

    /** The monotonic stable cut `S` — never decreases (ADR §4.2; a FullState-synced joiner must not lower it). */
    private var monotonicStableCut: VersionVector = VersionVector.EMPTY

    /**
     * The causal-stability cut + frontier, recomputed on every matrix change (local
     * apply, inbound delta, inbound [QuiltMessage.Delivered], join, eviction) and
     * published as a single [CutFrontier], in one view with the
     * [state] and [deliveredLocal] it was computed from (#4128). The GC coordinators
     * ([RgaGcCoordinator], [FugueGcCoordinator], [MovableTreeGcCoordinator]) read it.
     * For CRDTs that expose no dots (the delta-state zoo) it stays at [CutFrontier.EMPTY].
     */
    public val cutFrontier: StateFlow<CutFrontier> = ViewField(lock.published) { it.cut }

    private var nextSeq: Long = 0L

    /** Whether a transform is running, so that a write to this replicator would come from inside it. Under [lock]. */
    private var transforming = false
    private val pendingDeltas: MutableMap<Long, PendingDelta<S>> = mutableMapOf()

    /** What the frames of local writes that are in [Seam.broadcast], or about to be, weigh together (#4452). Under [lock]. */
    private var waitingBytes: Long = 0L

    /**
     * Local writes in the state that have no seq yet, joined into as few deltas as [Seam.maxPayloadBytes]
     * allows (#4452). Nearly always none or one. Not empty only while [waitingBytes] is above zero, so
     * a send in [writeSends] is always there to release them ([releaseHeld]). Under [lock].
     */
    private val held: ArrayDeque<HeldDelta<S>> = ArrayDeque()

    /** Exposed internally so tests can verify what is held, and that nothing stays held. */
    internal val heldForTest: List<S> get() = lock.section { held.map { it.delta } }

    /**
     * [Seam.maxPayloadBytes] as last read, or `null` before the first read. A write never reads it under [lock],
     * because a mesh takes its own lock to answer ([sendFullStateOrReplay]). It is read here, as [Seam.peers]
     * changes, with each send, and after a refusal ([notePayloadLimit]). On a dispatcher that runs at once, the last
     * two are on the writer's thread, after it has let go of [lock].
     */
    private val payloadLimit = atomic(seam.maxPayloadBytes?.let(::PayloadLimit))
    private val knownPeers: MutableSet<PeerId> = mutableSetOf()

    /** Per-peer acked-through-seq for MY deltas: ackedThrough[peer] = highest seq B has acked. */
    private val ackedThrough: MutableMap<PeerId, Long> = mutableMapOf()

    /** Per-sender expected receive seq: expectedReceiveSeq[sender] = next seq we expect. */
    private val expectedReceiveSeq: MutableMap<ReplicaId, Long> = mutableMapOf()

    /**
     * The place of each author we forgot ([forgetReplicaOf]), or know only from a peer whose state equals
     * ours ([confirmPlaceOf]). Our vector does not carry it. It is asked when a peer's digest names the
     * author ([forgottenOf]), and when the author itself is heard: then the confirmed place is its cursor
     * ([takeUpPlaceOf]). How far we heard it ourselves is asked only where its whole state cannot be taken
     * and its first deltas are gone, since any other state brings its own cursor ([refuseWholeState]).
     * The oldest of [REMEMBERED_CURSORS] goes first. Under [lock].
     */
    private val rememberedCursors: LinkedHashMap<ReplicaId, RememberedCursor> = LinkedHashMap()

    /** Exposed internally so tests can count what is remembered. */
    internal val rememberedCursorsForTest: Map<ReplicaId, Long>
        get() = lock.section { rememberedCursors.mapValues { (_, place) -> place.next } }

    /** Buffered out-of-order inbound deltas: pendingInbound[sender][seq] = delta. */
    private val pendingInbound: MutableMap<ReplicaId, MutableMap<Long, S>> = mutableMapOf()

    /**
     * Per author, the first of its deltas that this build could not take, at or after its receive
     * cursor: it could not be read or merged, or the author no longer has it and its whole state
     * could not be ([refuseWholeState]). The cursor can never pass that seq by deltas,
     * so later ones are dropped rather than buffered, and nothing asks for them again. Dropped when a
     * whole state or a matching digest moves the cursor past it, or when that very delta comes and
     * can be read. Under [lock].
     */
    private val stoppedAt: MutableMap<ReplicaId, Long> = mutableMapOf()

    /**
     * The root of the last whole state from each peer that this build could not read or merge. A
     * digest with the same root offers the same bytes, so it asks for nothing. Dropped on eviction
     * and when a whole state from the peer is taken. Under [lock].
     */
    private val unreadableRoots: MutableMap<PeerId, Long> = mutableMapOf()

    /**
     * Per peer, the last whole state we asked for that landed behind ours and drew our digest, with
     * our own state then ([onFullState]). Dropped with the peer's link. Under [lock].
     */
    private val answeredByDigest: MutableMap<PeerId, StatePair> = mutableMapOf()

    /** Peers already warned about for a state the app's serializer refused. Dropped on eviction. Under [lock]. */
    private val warnedUnreadable: MutableSet<PeerId> = mutableSetOf()

    /** Peers already warned about for a state that could not be merged. Dropped on eviction. Under [lock]. */
    private val warnedUnmergeable: MutableSet<PeerId> = mutableSetOf()

    /** The peers whose link refused our whole state for its size, and for whom that is logged. Cleared when one is sent. Under [lock]. */
    private val warnedStateTooLarge: MutableSet<PeerId> = mutableSetOf()

    /** Last-seen time (ms from clock) per peer for eviction tracking. */
    private val lastSeenAt: MutableMap<PeerId, Long> = mutableMapOf()

    /**
     * Pending retry jobs per sender: when a Resend is emitted, a [Job] is scheduled
     * to re-fire after [QuilterConfig.resendRetryInterval]. The job is cancelled
     * when the gap closes or a new Resend supersedes it for the same sender.
     */
    private val pendingResends: MutableMap<ReplicaId, OpenResend> = mutableMapOf()

    /**
     * Pending FullState retry jobs per peer: when a [QuiltMessage.FullState] is sent
     * to a new peer, a [Job] is scheduled to re-send it after
     * [QuilterConfig.fullStateRetryInterval] in case the initial snapshot was dropped.
     * The job is cancelled when any message from that peer arrives, confirming reachability.
     */
    private val pendingFullStateJobs: MutableMap<PeerId, Job> = mutableMapOf()

    /**
     * Peers we have sent a [QuiltMessage.VectorDigest] to on the tick and not yet answered a
     * [QuiltMessage.FullStateRequest] for. Gates the amplification lever: an unsolicited request
     * finds no entry and is dropped.
     */
    private val digestOutstanding: MutableSet<PeerId> = mutableSetOf()

    /**
     * Since when, per peer, every mismatched [QuiltMessage.VectorDigest] has shown nothing we lack,
     * read from [clock]. Bounds that run by [QuilterConfig.dominatedDigestBackstop]. Cleared by a
     * match, by a request sent, by a digest that shows a gap, and by [forgetLink]. Under [lock].
     */
    private val dominatedSince: MutableMap<PeerId, Long> = mutableMapOf()

    /**
     * The [ReplicaId] each peer has named as its own, in a digest or a whole state (#3622). It is
     * what lets eviction drop the receive cursor of the replica behind an evicted [PeerId], so the
     * vector a [QuiltMessage.VectorDigest] carries does not grow with every replica that ever
     * joined. Dropped on eviction, and replaced when the peer names another ([learnReplicaOf]).
     * Under [lock].
     */
    private val replicaOf: MutableMap<PeerId, ReplicaId> = mutableMapOf()

    /**
     * The last [stateRoot] and the state value it was computed from, compared by **identity**
     * (#3617). Every digest sent and every digest received asks for the root, and computing it
     * encodes the whole state: on an 8.5 MB board that was 5 GB of a four-minute allocation
     * profile, for a value that changes only when the state does. Every write replaces [truth]'s
     * value with what [Quilted.piece] returned, so an identical reference is an unchanged state.
     * That leans on `S` being a value, never mutated in place, which this class already needs:
     * [onFullState]'s `merged != current` and the [state] flow's conflation both compare an old
     * value against a new one. An equal state reached through a different reference recomputes,
     * which is the old cost and never a wrong root. Guarded by [lock], like [stateRoot] itself.
     */
    private var rootCache: Pair<S, Long>? = null

    /**
     * The last [RECENT_ROOTS] distinct roots [stateRoot] computed, oldest first (#3629). A root is
     * a hash of the state, so a peer's digest carrying one of these says the peer holds a state
     * this replica once held, and has nothing we lack. [onVectorDigest] ends a dominated run on
     * one. Only computed roots are kept, which means a state held between two digests, sent or
     * received, is never in it; computing every state's root would encode the whole state on every
     * write, the cost [rootCache] exists to avoid. Under [lock].
     */
    private val recentRoots: ArrayDeque<Long> = ArrayDeque(RECENT_ROOTS)

    /** How many dominated digests [recentRoots] matched, ending their run. Under [lock]. */
    private var recentRootHits: Long = 0L

    /** Exposed internally so a test can prove a dominated digest matched a past root. */
    internal val recentRootHitsForTest: Long get() = lock.section { recentRootHits }

    /**
     * The one [QuiltMessage.FullStateRequest] this replica has in flight, or `null` when it has
     * none (#3617). One per replica, not one per peer: a per-peer cap still lets every lagging peer
     * ship its whole state at once. See [QuilterConfig.fullStateRequestTimeout]. Under [lock].
     */
    private var outstandingRequest: OutstandingFullStateRequest? = null

    /**
     * Consecutive mismatched digests per peer that [onVectorDigest] has skipped because the peer had
     * not acked our own deltas. Capped by [QuilterConfig.staleDigestSkipLimit]. Under [lock].
     */
    private val staleDigestSkips: MutableMap<PeerId, Int> = mutableMapOf()

    /**
     * Per-peer whole-state send slots (#3617). A peer with no entry is idle. An entry means one
     * sender coroutine is shipping that peer a whole state ([QuiltMessage.FullState] or
     * [QuiltMessage.StateReply]), and [FullStateSlot.dirty] means another was asked for meanwhile,
     * so exactly one more send follows with the state as it is *then*. The sender frees its entry in
     * the same locked section as its decision to stop, so a request never marks an entry that is
     * about to be freed ([runFullStateSlot]). Every whole-state send goes
     * through [requestWholeStateSend], so a peer has at most one whole state in flight from this
     * replica and one owed, however many times it was asked. Under [lock].
     */
    private val fullStateSlots: MutableMap<PeerId, FullStateSlot> = mutableMapOf()

    /**
     * The send slots of the messages of which only the newest matters (#4452): the
     * [QuiltMessage.Delivered] broadcast, and the [QuiltMessage.Ack]s to each peer for each author.
     * An entry means one coroutine is sending, and holds at most one message owed after it
     * ([sendNewest]). Under [lock].
     */
    private val newestSlots: MutableMap<NewestKey, NewestSlot> = mutableMapOf()

    /**
     * When this replica last applied a local write, read from [clock] (#3617). It is what tells a
     * delta still crossing the link from one that was lost: [mayRequestFullStateFrom] skips a
     * digest only while our newest unacked write is younger than [QuilterConfig.antiEntropyInterval].
     * Read only while some peer is behind on our deltas, so `nextSeq > 0` and it has been set.
     * Under [lock].
     */
    private var lastLocalWriteAt: Long = 0L

    /**
     * Peers that have sent us a [QuiltMessage.VectorDigest] since their current link came up (#3617).
     * The first digest on a link is normally the peer's first-contact one
     * ([onPeersChanged] on its side), which arms no grant. A request it prompts is therefore
     * dropped unanswered, and must not hold [outstandingRequest] until the timeout. Cleared by
     * [forgetLink]. Under [lock].
     */
    private val digestSeenThisLink: MutableSet<PeerId> = mutableSetOf()

    /** Counts anti-entropy iterations; logged each tick so virtual-time cycling is visible. */
    private var antiEntropyCount = 0L

    /** Exposed internally so tests can observe GC behaviour. */
    internal val pendingDeltasForTest: Map<Long, PendingDelta<S>> get() = pendingDeltas

    /** Exposed internally so tests can observe known-peer state. */
    internal val knownPeersForTest: Set<PeerId> get() = knownPeers

    /** Test-only view of the buffered out-of-order deltas: the seqs held for each author. */
    internal val pendingInboundForTest: Map<ReplicaId, Set<Long>> get() = lock.section { pendingInbound.mapValues { it.value.keys.toSet() } }

    /** Exposed internally so tests can observe which peers hold a whole-state send slot. */
    internal val fullStateSlotsForTest: Set<PeerId> get() = lock.section { fullStateSlots.keys.toSet() }

    /** Asks for [peer] to be sent the whole state, as a digest mismatch or a request from it would. */
    internal fun requestFullStateSendForTest(peer: PeerId): Unit = lock.section { requestFullStateSend(peer) }

    // ownJob, scope, and closed are inherited from ScopedCloseable.

    /**
     * The parent of every send [apply] launches, so that [drainAndClose] can name exactly those.
     * [ownJob]'s own children are no use for that: they include loops that never finish.
     *
     * A parent [Job] rather than a set of jobs because it needs no bookkeeping that could leak on a
     * long-lived replica: a child leaves [Job.children] when it completes, so this holds the sends
     * in flight and nothing else, and it is thread-safe without [lock]. It is a child of [ownJob],
     * so [close] cancels these sends with everything else, and a [SupervisorJob] so that one failed
     * send takes no others with it.
     *
     * Read, and given children, only under [lock], which is what makes [drainAndClose]'s "nothing in
     * flight, so close" one atomic step against a concurrent [apply]. A send is its child from the
     * moment it is created under the lock, though it starts only once the lock is let go
     * ([launchAfterRelease]): a drain that finds it unstarted joins it, which starts it.
     *
     * Writes that are [held] have no job, and need none: a send releases them in a locked section
     * before it completes, so while any are held there is always a child here to join.
     */
    private val writeSends: CompletableJob = SupervisorJob(ownJob)

    /** Exposed internally so tests can verify [writeSends] holds only what is in flight. */
    internal val writeSendsForTest: List<Job> get() = writeSends.children.toList()

    private val backgroundJobs: List<Job>

    /** Exposed internally so tests can verify [close] cancels every background job. */
    internal val backgroundJobsForTest: List<Job> get() = backgroundJobs

    /** Sends one [QuiltMessage.VectorDigest] to [peer], arming the solicited-request flag. Test-only. */
    internal fun sendDigestForTest(peer: PeerId): Unit = lock.section { sendDigestTo(peer, armGrant = true) }

    /**
     * The root an emitted [QuiltMessage.VectorDigest] would carry right now, taken under [lock].
     *
     * Exposed so a test compares against the production root rather than re-deriving it: three
     * independent hand-written mirrors of [stateRoot]'s expression existed before, and a mirror that
     * drifts pins itself, not this function. `QuilterStateRootGoldenVectorTest` keeps one
     * deliberately — that is its whole job — and asserts it against *this* value.
     *
     * Not a pure read: like every [stateRoot] call it records the root in [recentRoots], so a
     * test calling it adds a root that production would only have recorded at a digest.
     */
    internal fun stateRootForTest(): Long = lock.section { stateRoot() }

    /** The view as it stands under the lock, unpublished changes included; what [state] must equal at rest. */
    internal fun truthForTest(): View<S> = lock.deferred { truth.view() }

    /** The view last published. */
    internal val publishedForTest: View<S> get() = lock.published.value

    /** Runs [hook] on every publishing thread between its release of the lock and its publication. */
    internal fun beforePublishForTest(hook: (() -> Unit)?) {
        lock.beforePublishForTest = hook
    }

    /** This replicator's lock itself, for a JVM test that asks `isHeldByCurrentThread` (#4128). */
    internal val rawLockForTest get() = lock.rawLockForTest

    /**
     * Test-only (#4128): from now on, checks every publication on any dispatcher, and hands [onCheck]
     * `true` when the view published is the join of the one it replaced. A replicator built on a
     * test dispatcher checks every publication already and throws on a failure; this is for one on
     * real threads, where a throw on another thread could go unseen, so the test counts the checks
     * and the failures itself and asserts on both.
     *
     * Public behind the opt-in because a type wrapping this replicator in another module, as a
     * heddle node does, forwards it to its own tests.
     */
    @QuilterInternalApi
    public fun checkEveryPublication(onCheck: (isTheJoin: Boolean) -> Unit) {
        lock.checkPublish = { old, new -> onCheck(isTheJoin(old, new)) }
    }

    init {
        // `scope` here is the constructor parameter (the original parent scope).
        // `this.scope` is the owned child scope inherited from ScopedCloseable.
        checkNotUnderTestDispatcher(
            scope = scope,
            typeName = "Quilter",
            substitute = "a Quilter under UnconfinedTestDispatcher or with manual testScheduler.advanceTimeBy(…)",
            strict = config.strictTestGuard,
            expectVirtualTime = config.expectVirtualTime,
        )
        // Always throws, whatever `expectVirtualTime` and `strictTestGuard` say: asking for
        // virtual time while reading real time is the contradiction this catches (#3623).
        checkNoRealTimeUnderTestDispatcher(
            scope = scope,
            typeName = "Quilter",
            realTimeSources = realTimeSources(clock, random),
        )

        val incomingJob = seam.incoming
            .onEach { swatch -> swatch.sender?.let { touch(it); dispatch(it, swatch) } }
            .onCompletion { close() }   // seam torn ⇒ incoming completes ⇒ replicator closes itself
            .launchIn(this.scope)

        val peersJob = seam.peers
            .onEach { currentPeers ->
                notePayloadLimit()
                onPeersChanged(currentPeers)
            }
            .launchIn(this.scope)

        val antiEntropyJob = this.scope.launch { runAntiEntropy() }

        backgroundJobs = listOf(incomingJob, peersJob, antiEntropyJob)
    }

    /**
     * Clears pending retry-job maps before [ownJob] is cancelled by [ScopedCloseable.close].
     * Called at most once, always before the coroutines stop.
     */
    override fun onClose() {
        logger.debug { "[Quilter/$replica] close() — anti-entropy ran $antiEntropyCount iteration(s)" }
        lock.section {
            pendingResends.values.forEach { it.retry.cancel() }
            pendingResends.clear()
            pendingFullStateJobs.values.forEach { it.cancel() }
            pendingFullStateJobs.clear()
            // The senders in [fullStateSlots] and [newestSlots] are not touched here. They are
            // children of [ownJob], which close cancels straight after this and outside the lock,
            // and each one frees its own slot on the way out. Cancelling one here would run the seam's cancellation handler
            // for a parked send while this thread holds the lock (see [forgetFullStateSlot]).
        }
    }

    /**
     * Apply a local mutation. Updates [state] synchronously; broadcasts a [QuiltMessage.Delta]
     * to all current peers asynchronously (fire-and-forget within [scope]), on its own or, behind a
     * slow link, joined with later writes (#4452).
     *
     * **Thread-safe.** Safe to call from any thread or coroutine context — the state mutation is
     * serialised against the inbound/peers/anti-entropy collectors by an internal reentrant
     * [lock] — and remains **synchronous** (non-suspending): it returns once [state] reflects the
     * mutation, the broadcast having been handed off to a child coroutine. Both happen after the
     * lock is let go (#4128), so a collector of [state] that this call resumes inline holds no lock
     * of this replicator's.
     *
     * Returning therefore says nothing about the frame: a [close] straight after this call cancels
     * it. Use [drainAndClose] to tear down without losing it.
     *
     * @throws WriteTooLarge if the connection cannot carry this write. Nothing has changed then ([Quilter], *A write that is too large*).
     * @throws IllegalStateException if this replicator has been [close]d, or if this is called from the transform of a
     *   [mutate] or [mutateOrSkip] on this same replicator.
     */
    @OptIn(QuilterInternalApi::class)
    public fun apply(patch: Patch<S>): Unit =
        check(applyIfOpen(patch)) { "Quilter($replica) is closed" }

    /**
     * [apply], for a writer that outlives this replicator: `false`, with nothing written, once it is
     * closed, where [apply] throws.
     *
     * A replicator closes itself when its [Seam] ends, on whatever thread that happens, so a timer
     * that asks first and then calls [apply] can still be refused in between. Here the question is
     * asked once, and a `true` means the patch is in [state]. As with [apply], a close that lands
     * during the call can still cancel the frame.
     *
     * @throws WriteTooLarge if the connection cannot carry this write. Nothing has changed then ([Quilter], *A write that is too large*).
     * @throws IllegalStateException if this is called from the transform of a [mutate] or [mutateOrSkip] on this same
     *   replicator.
     */
    @QuilterInternalApi
    public fun applyIfOpen(patch: Patch<S>): Boolean = lock.section {
        refuseInTransform()
        if (closed) return@section false
        val frame = encodeToFit(patch.delta)
        truth.state = truth.state.piece(patch)
        lastLocalWriteAt = clock.now()
        recomputeDeliveredLocal()
        if (held.isNotEmpty() || outweighsState(waitingBytes)) keep(HeldDelta(patch.delta, frame.size.toLong())) else sendDelta(patch.delta, frame)
        // Last, after the broadcast: [deltaTargets] is the consumer's selector, and a throw from
        // it must not leave a write applied but never sent.
        collectIfUntargeted(deltaTargets(knownPeers))
        true
    }

    /**
     * Apply a local mutation expressed as a transform on the current state — the **atomic
     * read-modify-write** entry point.
     *
     * The read of the state and the [transform] run inside the same internal reentrant
     * [lock] as the [apply], so the state the transform sees cannot change before its patch
     * lands. Two concurrent `mutate` calls therefore serialise instead of both reading the
     * same snapshot and max-joining each other's update away — the lost-update class that
     * bit same-replica counter increments. [transform] must be pure, fast, and
     * non-suspending: it runs inside the locked section (I/O stays outside, as everywhere).
     * It runs once, so a value that it sets outside, such as the id of a new element, is of the change that was made.
     *
     * **[transform] must not write this replicator.** A write inside it would start from the same state as the patch that
     * [transform] returns. Both would name what they add alike, and the merge would then drop both (#4819). So it throws. Make
     * the second write once this call has returned. If the two have to land as one, make the second patch from the state
     * with the first already in it, and return the two joined: `Patch(first.delta.piece(second.delta))`.
     *
     * ```kotlin
     * tally.mutate { it.increment(replica, 3L) }
     * ```
     *
     * @sample us.tractat.kuilt.quilter.sampleQuilterConvenience
     * @throws WriteTooLarge if the connection cannot carry this write. Nothing has changed then ([Quilter], *A write that is too large*).
     * @throws IllegalStateException if this replicator has been [close]d, or if this is called from the transform of
     *   another [mutate] or [mutateOrSkip] on this same replicator.
     */
    public fun mutate(transform: (S) -> Patch<S>): Unit = lock.section {
        apply(patchOf(transform))
    }

    /** What [transform] makes of the state as it is now. A write that [transform] makes itself is refused. Under [lock]. */
    private inline fun <T> patchOf(transform: (S) -> T): T {
        refuseInTransform()
        transforming = true
        try {
            return transform(truth.state)
        } finally {
            transforming = false
        }
    }

    private fun refuseInTransform() = check(!transforming) {
        "Quilter($replica) was written from inside the transform of a mutate or mutateOrSkip on it. The two writes would delete " +
            "each other. Write once that call has returned, or put both changes in the one patch that the transform returns."
    }

    /**
     * [mutate], for a transform that may **decline**: read the state, decide, and *maybe* write —
     * still as one atomic step. Returns whether a patch was published.
     *
     * `null` from [transform] means *"on this state, write nothing"*. It is a decision, not a
     * missing argument: the refusal is an outcome of the read-modify-write, made against the very
     * state the patch would have landed on, and it is the reason this overload exists.
     *
     * ```kotlin
     * // Claim the slot only if nobody holds it — atomically, and silently if somebody does.
     * val claimed = board.mutateOrSkip { seats ->
     *     if (seats.get(seat) != null) null else Patch(seats.set(replica, clock, seat, me))
     * }
     * ```
     *
     * **Why not just return an identity patch.** A patch that joins to nothing does leave [state]
     * unchanged — but [apply] does not know that. It burns a sequence number, buffers the delta
     * until every peer acks it, and broadcasts an empty [QuiltMessage.Delta] to the whole room. On
     * a refusal that fires often, that is a frame per refusal for no information. The alternative —
     * testing the condition *before* the lock and returning early — is cheaper still but answers a
     * different question: it decides against a state nothing is holding still, so by the time the
     * call returns another writer may have made the answer wrong. `mutateOrSkip` is the one that
     * is both: the decision is inside the lock, and a refusal costs nothing.
     *
     * The return is a plain [Boolean] — *did this publish?* — because that is the whole of what a
     * caller cannot otherwise recover: [transform] runs inside the critical section, so its own
     * result is not visible outside without a captured `var`. A caller that needs to know *what*
     * it published already holds it, in the branch that built the patch.
     *
     * Same contract as [mutate] otherwise: [transform] runs inside the locked section, so it must
     * be pure, fast, and non-suspending, it must not write this replicator, and it may run against a state newer than any
     * the caller has read.
     *
     * **A closed replicator throws on *both* branches**, the declining one included, so `false`
     * never has two meanings. That is deliberate and it is reachable: a `Quilter` closes itself
     * when its [Seam] completes, so a consumer that polls a conditional write on a tick — a
     * scheduler round that usually has nothing to do, a presence declaration that is usually
     * already current — sees a throw at teardown where an unconditional `mutate` would have
     * thrown too. The alternative, reporting a dead replicator as a refusal, silently converts
     * "this session is over" into "the state said no", which is the answer a caller acts on.
     *
     * @return `true` if [transform] returned a patch and it was applied and broadcast; `false` if
     *   [transform] declined, in which case nothing changed and no frame was sent.
     * @sample us.tractat.kuilt.quilter.sampleQuilterMutateOrSkip
     * @throws WriteTooLarge if the connection cannot carry this write. Nothing has changed then ([Quilter], *A write that is too large*).
     * @throws IllegalStateException if this replicator has been [close]d — checked **before**
     *   [transform] runs, so it fires on the declining path as well as the publishing one. Also if this is called from the
     *   transform of another [mutate] or [mutateOrSkip] on this same replicator.
     */
    public fun mutateOrSkip(transform: (S) -> Patch<S>?): Boolean = lock.section {
        check(!closed) { "Quilter($replica) is closed" }
        val patch = patchOf(transform) ?: return@section false
        apply(patch)
        true
    }

    /**
     * [close], after every local write's frame has been handed to the [Seam]. The teardown to use
     * when the last write matters, such as a departure notice: [close] alone would cancel it.
     *
     * Suspends until no [apply] send is in flight and no write is held back for one, then closes.
     * Bound it with your own timeout, because a seam can hold a send for as long as it likes:
     *
     * ```kotlin
     * quilter.apply(departingPresence)
     * withTimeoutOrNull(2.seconds) { quilter.drainAndClose() }
     * ```
     *
     * **It always ends closed.** If the caller is cancelled or its timeout fires, the replica closes
     * anyway, which cancels whatever is still in flight, and the cancellation goes on to
     * the caller. A send stuck in the seam therefore cannot leave an unclosed replica behind.
     *
     * **What a normal return promises:** every [apply] that returned normally has had the
     * [Seam.broadcast] call that carries it *finish*, whether it went alone or joined with others.
     * It does **not** promise delivery, for three reasons, and this method reports none of them:
     * - A returning `broadcast` means the seam accepted the frame. Whether the seam then delivers it
     *   before its own close is the seam's business, not this replica's. Ask it with [Seam.flush] after
     *   this returns and before closing the seam: a `GossipSeam` queues for a neighbour that is behind.
     * - A `broadcast` that throws is logged and counted as finished, exactly as it is on the live path.
     * - A send cancelled by something else counts too: a plain [close] from elsewhere, the parent scope
     *   being cancelled, or the [Seam] tearing, which closes this replica by itself. Each of those ends
     *   the wait instead of hanging it.
     *
     * **A write that races the drain is drained too.** [apply], [mutate] and [mutateOrSkip] keep
     * working until the moment of closing, and the check that nothing is in flight is atomic with the
     * close, so every write either has its send waited for or throws [IllegalStateException] because
     * the replica has closed. No write is accepted and then silently lost. This was chosen over
     * refusing writes from the moment the drain starts, because that would turn an in-flight send into
     * a window where a [RgaGcCoordinator] compaction, or anything else reacting to [state], throws.
     * The cost is that writers who never leave a gap between sends keep the drain waiting, which is
     * one more reason to bound it. Stop your own writers first if you can.
     *
     * **Only local writes hold it open.** Acks, digests, gossip, retries and a [QuiltMessage.Resend]'s
     * retransmission are all cancelled at the close, so a peer's traffic cannot keep a departing
     * replica alive. Inbound frames are still applied until then.
     *
     * Idempotent and safe to call concurrently, or after [close]. Do not call it from inside the
     * [Seam]'s own `broadcast`: it would be waiting for itself.
     *
     * @sample us.tractat.kuilt.quilter.sampleQuilterDrainAndClose
     */
    public suspend fun drainAndClose() {
        try {
            while (true) {
                val inFlight = lock.section {
                    // A finished child can linger in `children` for an instant; waiting on it would
                    // not suspend, so filter it out rather than go round again for nothing.
                    writeSends.children.filterNot { it.isCompleted }.toList().also { sends ->
                        if (sends.isEmpty()) close() // under the lock: atomic against a racing apply
                    }
                }
                if (inFlight.isEmpty()) return
                inFlight.joinAll() // then look again, because a racing apply may have added more
            }
        } finally {
            // Reached with the replica still open only when the wait was cancelled. `close` does not
            // suspend, so it needs no NonCancellable, and there is no catch: the cancellation belongs
            // to the caller, and it keeps going once this has run.
            close()
        }
    }

    // ---- private helpers ----

    /**
     * Recomputes [deliveredLocal] from the current [state]'s [Quilted.causalDots] and
     * [Quilted.causalFloor] as the **contiguous frontier**: per author, the highest `seq` such
     * that every seq in `causalFloor()[author] + 1 .. seq` is present in the dots. A gap
     * truncates that author at the gap (dots `{1,2,4}` over an empty floor → frontier `2`).
     * Called after every state mutation; the value only changes for dot-carrying CRDTs
     * ([us.tractat.kuilt.crdt.Rga]).
     *
     * Both projections are read off **one** [state] snapshot: reading the flow twice could
     * straddle a concurrent update and pair a floor with dots from a different state. (Every
     * caller holds [lock], so the two reads would in fact agree today — taking the snapshot
     * once makes that independent of the locking discipline rather than contingent on it.)
     *
     * When the vector **advances** — on local [apply] *and* on every inbound delivery
     * ([applyAndDrain], [drainPendingInbound], [onFullState]) — this replica [gossipDelivered]s
     * the fresh row so peers' matrix clocks (and hence the [cutFrontier] that drives RGA GC)
     * converge without waiting on the slow anti-entropy tick. A receiver that just delivered an
     * author's op is the timeliest witness of that delivery; gossiping here is what lets the
     * stable cut rise as deltas land rather than only once per [QuilterConfig.antiEntropyInterval].
     */
    private fun recomputeDeliveredLocal() {
        val previous = truth.delivered
        val snapshot = truth.state
        truth.delivered = contiguousFrontier(snapshot.causalDots(), snapshot.causalFloor())
        recomputeCut()
        if (truth.delivered != previous) gossipDelivered()
    }

    /**
     * Recomputes the stable cut `S` and the frontier `F`, then publishes both as one
     * [CutFrontier]. Called from every
     * site that mutates the matrix-clock state ([recomputeDeliveredLocal], [onDelivered],
     * [onPeersChanged], [evictStalePeers]); all hold [lock] (W2). It writes [truth], never a flow:
     * the cut is published with the rest of the view once the outermost section lets go, in one
     * step, so no reader sees a cut computed from a delivered vector it was not published with
     * (#4128). It must never move into a separately launched coroutine, which would split it from
     * the section that changed the matrix.
     *
     * `S = min over live peers ∪ self` (a known-but-not-yet-gossiped peer contributes
     * [VersionVector.EMPTY], conservatively flooring `S` to 0 until it gossips), kept
     * monotonic. `F = max over live peers ∪ self`. An evicted peer's row counts in neither: it can
     * name a write that no one else got, and `F` would then stay above what anybody can deliver (#4829).
     */
    private fun recomputeCut() {
        val self = truth.delivered
        val rows = knownPeers.map { frontiers[it] ?: VersionVector.EMPTY } + self
        val fMax = rows.fold(VersionVector.EMPTY) { acc, vv -> acc.ceilWith(vv) }
        val sMin = rows.reduce { acc, vv -> acc.floorWith(vv) } // rows always non-empty (self)
        monotonicStableCut = monotonicStableCut.ceilWith(sMin)
        truth.cut = CutFrontier(stableCut = monotonicStableCut, frontierMax = fMax)
    }

    /**
     * Gossips this replica's whole-room [deliveredLocal] as a [QuiltMessage.Delivered]
     * broadcast. Fired on local [apply] and on the anti-entropy tick — its own cadence,
     * separate from the delta/ack path. Skipped while the vector is empty (nothing yet
     * delivered, so no peer's matrix row gains information).
     *
     * The newest row says all that the ones before it said. So the next one waits until this one has left
     * for everybody ([flushFromThisDevice]), and only the newest is owed meanwhile ([sendNewest]). [Seam.broadcast] alone does not wait: over a
     * seam with a queue it returns once the row is queued, and a peer that is behind would get every row (#4572).
     *
     * **A peer that never reads costs the others time.** The wait ends after [QuilterConfig.antiEntropyInterval], so they get one row for
     * each interval, for as long as that peer is there. (A mesh lets a peer go that takes nothing for ten seconds.) The cut
     * is the minimum over all peers, so it waits for that peer anyway. Nothing else waits: deltas, acks, resends and [close] go on.
     *
     * A seam that answers [FlushOutcome.Unsupported] does not hold the next row back.
     */
    private fun gossipDelivered() {
        val vector = truth.delivered
        if (vector.entries.isEmpty()) return
        sendNewest(NewestKey.Delivered, QuiltMessage.Delivered(sender = replica, vector = vector)) {
            seam.broadcast(it)
            seam.flushFromThisDevice(config.antiEntropyInterval)
        }
    }

    /**
     * Sends [message], or leaves it owed in place of the one owed before it while an earlier send
     * under [key] has not ended (#4452). So the seam holds one frame for each key, however many were
     * asked for. For a message that makes the earlier ones under its key worthless. Under [lock].
     *
     * As with [fullStateSlots], a send that hangs holds the slot for as long as it hangs. An ack's is
     * freed when its peer leaves ([forgetLink]).
     */
    private fun sendNewest(key: NewestKey, message: QuiltMessage, send: suspend (ByteArray) -> Unit) {
        val busy = newestSlots[key]
        if (busy != null) {
            busy.owed = message
            return
        }
        // Started after release, so the slot is in the map before its coroutine looks itself up.
        lateinit var slot: NewestSlot
        slot = NewestSlot(launchAfterRelease { runNewestSlot(key, slot, send) }, owed = message)
        newestSlots[key] = slot
    }

    /**
     * The sender coroutine of one [NewestSlot]: sends what is owed until nothing is. Taking the owed
     * message and freeing the slot are one locked section, so a message is either taken here or
     * finds the key idle.
     *
     * A failed send is not repeated, but what is owed after it still goes. That includes a
     * cancellation the seam throws of its own accord, such as a time limit inside it, which is why
     * the guard asks whether *this* coroutine was cancelled.
     */
    private suspend fun runNewestSlot(key: NewestKey, slot: NewestSlot, send: suspend (ByteArray) -> Unit) {
        try {
            while (true) {
                val bytes = lock.section {
                    if (newestSlots[key] !== slot) return
                    val message = slot.owed
                    if (message == null) {
                        newestSlots.remove(key)
                        return
                    }
                    slot.owed = null
                    codec.encode(message)
                }
                try {
                    send(bytes)
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    logger.debug { "$key send failed: ${failure.message}" }
                }
            }
        } finally {
            // For the paths that leave without deciding: a failed encode, a cancellation.
            lock.section { if (newestSlots[key] === slot) newestSlots.remove(key) }
        }
    }

    /**
     * Frees the slots of the acks to [peer], and cancels their senders once [lock] is let go, for the
     * reason [forgetFullStateSlot] gives. Under [lock].
     */
    private fun forgetAckSlots(peer: PeerId) {
        val gone = newestSlots.filterKeys { it is NewestKey.Ack && it.to == peer }
        newestSlots -= gone.keys
        gone.values.forEach { slot -> lock.afterRelease { slot.job.cancel() } }
    }

    private fun touch(peer: PeerId): Unit = lock.section {
        lastSeenAt[peer] = clock.now()
    }

    private suspend fun runAntiEntropy() {
        while (true) {
            delay(config.antiEntropyInterval)
            val n = ++antiEntropyCount
            // Logged at DEBUG so virtual-time cycling is visible in the test/CI artifact:
            // normal production = one line per antiEntropyInterval; cycling = rapid-fire lines
            // with ascending iteration numbers, immediately distinguishing the #329 signature.
            logger.debug { "[Quilter/$replica] anti-entropy iteration=$n peers=${seam.peers.value.size}" }
            // Lock the state work, NOT the delay (which must stay a suspension point outside it).
            lock.section {
                evictStalePeers()
                gossipDelivered()
                reconcileWithRandomPeer()
            }
        }
    }

    /**
     * Picks one peer at random from the full membership and reconciles with it. This is the
     * convergence backstop: a peer that missed a delta — it sat outside [deltaTargets], or a
     * relayed delivery was dropped — requests and merges the full state on the next round that
     * *selects* it, and converges without replaying the missing deltas. One peer is drawn per
     * tick, so that is a coupon-collector wait rather than the very next tick.
     *
     * Sends a [QuiltMessage.VectorDigest] — a hash of the state, not the state (#1955). The peer
     * asks for something only if its own root differs, so a converged round costs two small frames
     * instead of the whole CRDT: the digest out and the matched peer's [QuiltMessage.Ack] back.
     * Both are flat in the size of the state. The digest grows with the number of replicas it has
     * seen, by an id and a number for each.
     *
     * The merge at the receiver is idempotent and order-independent (every delta-state CRDT
     * is a join-semilattice), so the same full state can be sent any number of times safely.
     * This is what makes GC against a sparse [deltaTargets] set correct: convergence does
     * not depend on every peer acking every delta.
     *
     * [QuiltMessage.FullState] remains the always-correct fallback and every convergence
     * guarantee still traces to it — a root collision or a digest a peer cannot parse costs a
     * missed heal, never divergence that survives a [QuiltMessage.FullState].
     *
     * That missed heal is **not** bounded by the next round, though. Between two *quiescent* peers
     * neither state changes, so the same pair of colliding roots recurs identically on every
     * subsequent round in both directions; recovery waits on a local mutation or a
     * [QuiltMessage.FullState] from a third peer. At 2⁻⁶⁴ per pair that is a risk to record, not to
     * engineer around — but the bound is "until something changes", not "one round".
     *
     * The digest also carries our own high-water, because on a *matched* round no state ships and nothing
     * else would resync the recipient's receive cursor (#1266). On a mismatch the requested
     * [QuiltMessage.FullState] carries its own, so the digest handler deliberately leaves the
     * cursor alone there rather than acking history it has not yet received.
     *
     * The send is fire-and-forget — a later round that draws the same peer is the natural retry.
     * Must be called under [lock]; the actual `seam.sendTo` is launched on [scope] outside it.
     */
    private fun reconcileWithRandomPeer() {
        if (knownPeers.isEmpty()) return
        sendDigestTo(knownPeers.elementAt(random.nextInt(knownPeers.size)), armGrant = true)
    }

    /**
     * Asks for [peer] to be sent this replica's whole state as a plain [QuiltMessage.FullState],
     * through [requestWholeStateSend]. Under [lock].
     */
    private fun requestFullStateSend(peer: PeerId) = requestWholeStateSend(peer, plain = true)

    /**
     * Asks for [peer] to be sent this replica's whole state as a [QuiltMessage.StateReply], the
     * push-back on a [QuiltMessage.FullState] of its that landed behind (#3629). Under [lock].
     */
    private fun requestStateReplySend(peer: PeerId) = requestWholeStateSend(peer, plain = false)

    /**
     * Asks for [peer] to be sent this replica's whole state ([QuiltMessage.FullState] if [plain],
     * [QuiltMessage.StateReply] otherwise), through its send slot (#3617). Every whole-state send
     * in this class comes here, through [requestFullStateSend] or [requestStateReplySend]. Under
     * [lock].
     *
     * The two kinds share the slot, and plain wins: when both are owed, the one send that follows
     * is a [QuiltMessage.FullState], since that also answers a request, which a
     * [QuiltMessage.StateReply] does not.
     *
     * An idle peer gets a sender coroutine. A peer already being sent one is marked dirty instead,
     * and gets exactly one more send once the current one finishes, encoded from the state as it is
     * then. So a back-pressured link holds at most one whole state from this replica plus one owed,
     * where it used to hold one pre-encoded copy per request, each in its own coroutine. Asking is
     * never dropped: a request that lands mid-send is superseded by a newer state, not lost.
     *
     * The slot is cleared when the peer leaves [Seam.peers] ([onPeersChanged]) and when it is
     * evicted, and its sender, a child of [ownJob], is cancelled by [close] and frees its own slot,
     * so a send that died with an old link cannot leave a slot that refuses the next one. What that rests on: a [Seam.sendTo] to a link that is gone fails or returns, and
     * does not hang. A send that hangs on a peer still in [Seam.peers] holds the slot for as long
     * as it hangs.
     */
    private fun requestWholeStateSend(peer: PeerId, plain: Boolean) {
        val busy = fullStateSlots[peer]
        if (busy != null) {
            busy.dirty = true
            busy.plainOwed = busy.plainOwed || plain
            return
        }
        // Started after release, so the slot is in the map before its coroutine can look itself up
        // there, and its send never runs under the lock.
        lateinit var slot: FullStateSlot
        slot = FullStateSlot(launchAfterRelease { runFullStateSlot(peer, slot) }, plainOwed = plain)
        fullStateSlots[peer] = slot
    }

    /**
     * The sender coroutine of one [FullStateSlot]. Encodes the *current* state under [lock], sends
     * it outside the lock, and goes round again only if the slot was marked dirty meanwhile. Exits,
     * and frees the slot, on any path, so a failed encode cannot wedge the peer.
     *
     * When it stops because nothing more was asked for, it frees the slot in the same locked section
     * that read [FullStateSlot.dirty] (#3700). A request is therefore either seen by that read, and
     * sent by this coroutine, or finds the peer idle and gets a fresh sender; there is no moment at
     * which it can mark a slot that is about to be freed. The `finally` frees the slot only on the
     * paths that leave without that decision, a failed encode and a cancellation, and frees nothing
     * if the slot is no longer this one's.
     */
    private suspend fun runFullStateSlot(peer: PeerId, slot: FullStateSlot) {
        try {
            while (true) {
                val bytes = lock.section {
                    if (fullStateSlots[peer] !== slot) return
                    slot.dirty = false
                    val plain = slot.plainOwed
                    slot.plainOwed = false
                    encodeWholeState(plain)
                }
                runCatchingCancellable { seam.sendTo(peer, bytes) }
                    .onSuccess { lock.section { warnedStateTooLarge.remove(peer) } }
                    .onFailure { logWholeStateNotSent(peer, it) }
                // The decision to stop and the freeing of the slot are one locked section (#3700).
                // Split, a request landing between them would mark a slot about to vanish dirty,
                // and the send it asked for would never be made.
                lock.section {
                    if (fullStateSlots[peer] !== slot) return
                    if (!slot.dirty) {
                        fullStateSlots.remove(peer)
                        return
                    }
                }
            }
        } finally {
            // For the paths that leave without deciding: a failed encode, a cancellation.
            lock.section { if (fullStateSlots[peer] === slot) fullStateSlots.remove(peer) }
        }
    }

    /**
     * The current state as a frame: a [QuiltMessage.FullState] if [plain], a
     * [QuiltMessage.StateReply] otherwise. Notes its size for [outweighsState]. Under [lock].
     */
    private fun encodeWholeState(plain: Boolean): ByteArray {
        val state = truth.state
        val message = if (plain) {
            codec.fullState(sender = replica, state = state, upThrough = nextSeq, collectedThrough = collectedThrough())
        } else {
            codec.stateReply(sender = replica, state = state, upThrough = nextSeq, collectedThrough = collectedThrough())
        }
        return codec.encode(message).also { truth.noteEncodedBytes(it.size) }
    }

    /**
     * Whether [weight] bytes of deltas are more than the current state encodes to (#4452). Under
     * [lock], where any peer can bring us as often as it sends a [QuiltMessage.Resend], so this
     * avoids encoding the state to find out.
     *
     * It reads the size the state had when it was last encoded for any reason: a digest, a whole
     * state sent, or a call here. A weight at or below that is answered without encoding anything,
     * which is every small gap on a large state, however fast the state changes. Only a weight
     * above it encodes the state, and only once per state value. So a peer can cost us at most one
     * encode here per change of state, which is what it can already cost us with a digest
     * ([stateRoot]).
     *
     * **How stale it can be.** `true` is always measured on the current state. `false` is wrong
     * only when the state has *shrunk* since it was last encoded, as after a compaction; the
     * deltas are then replayed, as they always were before #4452, and weigh at most what the state
     * used to. The anti-entropy tick encodes a changed state for its digest, so while any peer is
     * known that lasts at most one [QuilterConfig.antiEntropyInterval].
     */
    private fun outweighsState(weight: Long): Boolean {
        if (weight <= truth.encodedBytes) return false
        if (!truth.encodedBytesAreCurrent) encodeWholeState(plain = true)
        return weight > truth.encodedBytes
    }

    /**
     * Frees [peer]'s send slot and cancels its sender, if it had one, **once [lock] is let go**
     * ([ReplicatorLock.afterRelease]). Under [lock].
     *
     * The sender is usually parked in [Seam.sendTo], so cancelling it runs the seam's cancellation
     * handlers synchronously on the cancelling thread. Under the lock, a handler that waits on a
     * thread which needs the lock would deadlock, and the [close] path is pinned by
     * `QuilterConcurrencyTest` to hold no lock while sends are cancelled. Freeing the slot first is
     * what matters for correctness: a new request gets a fresh slot at once, and the old sender,
     * if it finishes before the cancel lands, finds its slot gone and exits.
     */
    private fun forgetFullStateSlot(peer: PeerId) {
        val sender = fullStateSlots.remove(peer)?.job ?: return
        lock.afterRelease { sender.cancel() }
    }

    /**
     * FNV-1a 64 over the state's own bytes, the ones a [QuiltMessage.FullState] carries. Must be
     * called under [lock]. Nothing around them is hashed, so a field added to a message leaves every
     * root as it was.
     *
     * Equal states yield equal roots **provided `S`'s serializer is encoding-canonical** —
     * equal values must encode to identical bytes, which requires a deterministic order for any
     * set- or map-valued field. Every CRDT in the in-tree zoo satisfies this (they serialize
     * through sorted, canonical forms), but [Quilter] is generic over consumer state types: an `S`
     * carrying a plain unordered `Set`/`Map` can encode one value two ways on two peers. The
     * failure mode is benign and self-limiting — the roots never match, so whole states go on
     * crossing between that pair at the anti-entropy cadence. It is never divergence.
     */
    private fun stateRoot(): Long {
        val state = truth.state
        rootCache?.let { (cachedFor, root) -> if (cachedFor === state) return root }
        val bytes = codec.encodeState(state)
        truth.estimateEncodedBytes(bytes.size)
        val root = fnv1a64(bytes)
        rootCache = state to root
        if (root !in recentRoots) {
            if (recentRoots.size == RECENT_ROOTS) recentRoots.removeFirst()
            recentRoots.addLast(root)
        }
        return root
    }

    /**
     * Ships a [QuiltMessage.VectorDigest] to [peer]. Under [lock].
     *
     * @param armGrant when `true`, arms the one-shot solicited-request flag so the peer's
     *   [QuiltMessage.FullStateRequest] is answered. The first-contact digest passes `false`: see
     *   [onPeersChanged].
     */
    private fun sendDigestTo(peer: PeerId, armGrant: Boolean) {
        val bytes = codec.encode(QuiltMessage.VectorDigest(sender = replica, root = stateRoot(), seen = seenVector()))
        if (armGrant) digestOutstanding.add(peer)
        launchAfterRelease {
            runCatchingCancellable { seam.sendTo(peer, bytes) }
                .onFailure { logger.debug { "digest to $peer failed: ${it.message}" } }
        }
    }

    /**
     * What this replica has seen of every replica's deltas, as a [QuiltMessage.VectorDigest]
     * carries it: our own high-water, and the highest contiguous seq received from each other
     * replica. [own] is anything but [nextSeq] only in a vector that is not sent. Under [lock].
     */
    private fun seenVector(own: Long = nextSeq): VersionVector =
        VersionVector.of(expectedReceiveSeq.mapValues { (_, expected) -> expected - 1 } + (replica to own))

    /** Drops every known peer absent from [Seam.peers] for [QuilterConfig.evictionAfter]. Under [lock]. */
    private fun evictStalePeers() {
        val currentPeers = seam.peers.value
        val now = clock.now()
        val toEvict = knownPeers
            .filter { peer -> peer !in currentPeers && isStale(peer, now) }
            .toSet()
        if (toEvict.isEmpty()) return

        toEvict.forEach { peer ->
            knownPeers.remove(peer)
            frontiers.remove(peer)
            frontierWriters.remove(peer)
            ackedThrough.remove(peer)
            lastSeenAt.remove(peer)
            cancelFullStateRetry(peer)
            digestOutstanding.remove(peer)
            unreadableRoots.remove(peer)
            warnedUnreadable.remove(peer)
            warnedUnmergeable.remove(peer)
            warnedStateTooLarge.remove(peer)
            truth.peersAhead -= peer
            forgetReplicaOf(peer)
            forgetLink(peer)
        }
        recomputeUniversalAck()
        recomputeCut()
    }

    /**
     * Drops the receive cursor, inbound buffer and resend retry of the replica [peer] last named as its
     * own, unless another known peer still names it (a replica back under a new [PeerId]), so the
     * vector we send stops carrying it (#3622). Under [lock].
     *
     * Safe to forget: if that replica's deltas arrive again, the first one opens a gap from seq 1,
     * whose [QuiltMessage.Resend] the sender answers with a whole state once it has GC'd the
     * range, and that state resyncs the cursor. A replica whose deltas only ever came through a relay
     * names no peer here, and is not pruned. One that we only heard of has no cursor ([isForgotten]).
     *
     * Its place is remembered apart ([rememberedCursors]), for two uses. A peer's later digest that still
     * carries the component shows nothing we lack, and does not bring it back into our vector: two peers
     * that forget at different times would otherwise hand it to each other for good. And where that
     * replica's whole states cannot be read, nothing else says which of its deltas we have had.
     */
    private fun forgetReplicaOf(peer: PeerId) {
        val gone = replicaOf.remove(peer) ?: return
        if (gone in replicaOf.values) return
        expectedReceiveSeq[gone]?.let { cursor ->
            rememberedCursors.remove(gone) // so that it goes to the end
            rememberedCursors[gone] = RememberedCursor(heard = cursor, confirmed = null)
            trimRemembered()
        }
        forgetReceived(gone)
    }

    /**
     * Whether [author] has sent us no delta or state of its own, or none since we forgot it. One that has,
     * has a cursor or a stop. Under [lock].
     */
    private fun isForgotten(author: ReplicaId): Boolean =
        author !in expectedReceiveSeq && author !in stoppedAt

    /**
     * Notes that a peer whose state equals ours has seen the forgotten [author] through [high]. So have we,
     * then, in whatever numbering the author is now. The peer may have it from someone's whole state, and
     * name less than we heard ourselves, so that number stays beside this one. Under [lock].
     */
    private fun confirmPlaceOf(author: ReplicaId, high: Long) {
        val before = rememberedCursors[author]
        rememberedCursors[author] = RememberedCursor(heard = before?.heard ?: 1L, confirmed = maxOf(before?.confirmed ?: 1L, seqAfter(high)))
    }

    /** Drops the oldest places over [REMEMBERED_CURSORS], but none in [named]: each digest would drop some that the next one brings back. Under [lock]. */
    private fun trimRemembered(named: Set<ReplicaId> = emptySet()) {
        val surplus = rememberedCursors.size - REMEMBERED_CURSORS
        if (surplus > 0) rememberedCursors.keys.filter { it !in named }.take(surplus).forEach(rememberedCursors::remove)
    }

    /** Hears [author], which has sent something of its own, from its confirmed place if it was forgotten. Under [lock]. */
    private fun takeUpPlaceOf(author: ReplicaId) {
        val place = rememberedCursors[author]?.takeIf { isForgotten(author) } ?: return
        expectedReceiveSeq[author] = place.confirmed ?: return
        rememberedCursors[author] = RememberedCursor(heard = place.heard, confirmed = null)
    }

    /**
     * What we have seen of the authors in [seen] that we forgot. Only of those, so that vectors equal but
     * for them stay equal, and not of [sender], whose digest it is: it is back, and a
     * [QuiltMessage.Resend] asks it for all that our cursor does not cover.
     *
     * An author that has started again under the same id counts as seen through its old place. Where only
     * [sender] has heard it since, its new writes wait for the next digest that shows them once
     * [QuilterConfig.dominatedDigestBackstop] has passed. Under [lock].
     */
    private fun forgottenOf(seen: VersionVector, sender: ReplicaId): VersionVector = VersionVector.of(
        seen.entries.keys.filter { it != sender && isForgotten(it) }.associateWith { (rememberedCursors[it]?.next ?: 1L) - 1 },
    )

    /**
     * Records that [peer] writes as [named], and forgets the replica it wrote as before
     * ([forgetReplicaOf]). A peer that starts again writes under a new id ([freshReplicaId]), and may
     * be back long before eviction, which would then find only the new one to forget. Under [lock].
     */
    private fun learnReplicaOf(peer: PeerId, named: ReplicaId) {
        if (replicaOf[peer] == named) return
        forgetReplicaOf(peer)
        replicaOf[peer] = named
        takeUpPlaceOf(named)
    }

    private fun isStale(peer: PeerId, nowMs: Long): Boolean {
        val seenAt = lastSeenAt[peer] ?: return true
        return (nowMs - seenAt) >= config.evictionAfter.inWholeMilliseconds
    }

    /**
     * Creates a coroutine running [block] on [scope], unstarted, and starts it once the outermost
     * section on this stack has let [lock] go (#4128). Under [lock].
     *
     * Every send and timer this class launches from a section comes here. Started under the lock,
     * a send runs to its first suspension on the calling thread whenever the dispatcher does not
     * dispatch, so the seam's own `sendTo` ran under the replicator's lock. Created under it, the
     * job can still be stored, compared and cancelled there, and a child of [writeSends] is a child
     * from that moment, which [drainAndClose] relies on.
     */
    private fun launchAfterRelease(
        context: CoroutineContext = EmptyCoroutineContext,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val job = scope.launch(context, CoroutineStart.LAZY, block)
        lock.afterRelease { job.start() }
        return job
    }

    /**
     * The frame of a new local write, or [WriteTooLarge] when the seam does not promise to carry it. Before the write has changed
     * anything, and with the highest seq it can get: each write held before it takes one at most. Under [lock].
     */
    private fun encodeToFit(delta: S): ByteArray {
        val frame = encodeDelta(nextSeq + held.size + 1, delta)
        val limit = payloadLimit.value?.bytes ?: return frame
        if (frame.size <= limit) return frame
        // The limit may have risen with no peer coming or going. Then the next try is judged by the new one.
        launchAfterRelease { notePayloadLimit() }
        throw WriteTooLarge(frame.size, limit)
    }

    /**
     * Numbers [delta] and sends it as [frame], which has the next seq in it. The frame counts in [waitingBytes] until
     * [Seam.broadcast] has ended, however it ends, and what is held is looked at again then. Under [lock].
     */
    private fun sendDelta(delta: S, frame: ByteArray = encodeDelta(nextSeq + 1, delta)) {
        val seq = ++nextSeq
        pendingDeltas[seq] = PendingDelta(delta, encodedBytes = frame.size)
        waitingBytes += frame.size
        launchAfterRelease(writeSends) {
            try {
                notePayloadLimit()
                warnIfTooLarge(seq, frame.size)
                broadcastOrLog(frame)
                notePayloadLimit()
            } finally {
                lock.section {
                    waitingBytes -= frame.size
                    if (!closed) releaseHeld()
                }
            }
        }
    }

    /**
     * Says so when the frame of write [seq] is over what the seam promises to carry. The limit has fallen since the write was
     * accepted ([encodeToFit]). [Seam.broadcast] drops such a frame without a word. No [QuiltMessage.Resend] brings it back, and a
     * whole state holds it, so that is too large as well. Every later write of this replica then waits behind it, at every peer (#3144).
     */
    private fun warnIfTooLarge(seq: Long, bytes: Int) {
        val limit = payloadLimit.value?.bytes ?: return
        if (bytes <= limit) return
        logger.warn {
            "[Quilter/$replica] write $seq is $bytes bytes, and the connection promises to carry $limit at most. A peer that does not get it gets none of this replica's later writes."
        }
    }

    /** A warning once for each peer when its link refused the whole state for its size, since no later try goes better (#3144). */
    private fun logWholeStateNotSent(peer: PeerId, failure: Throwable) {
        if (failure !is PayloadTooLarge || !lock.section { warnedStateTooLarge.add(peer) }) {
            logger.debug { "fullState to $peer failed: ${failure.message}" }
            return
        }
        logger.warn {
            "[Quilter/$replica] the whole state is ${failure.payloadBytes} bytes, and the connection to $peer takes ${failure.budgetBytes} at most. If $peer needs it to catch up, it stays behind."
        }
    }

    /**
     * Reads [payloadLimit]. A seam that says `null` changes no limit that was read before: most often its last
     * link is gone, and the next one brings a limit again. Peers can be listed all the same, since a room keeps a member
     * for its reconnect window. Nor is a `null` a first read while nobody is there.
     *
     * A burst can be held before the first read, and is then kept write by write ([fitTogether]), so the first
     * read joins it. A [keep] that saw no limit had [lock], so this waits for it and finds its write.
     */
    private fun notePayloadLimit() {
        val bytes = seam.maxPayloadBytes
        if (bytes == null && seam.peers.value.none { it != seam.selfId }) return
        val before = payloadLimit.getAndUpdate { known -> if (bytes == null && known?.bytes != null) known else PayloadLimit(bytes) }
        if (before != null) return
        lock.section {
            val separate = held.toList()
            held.clear()
            separate.forEach(::keep)
        }
    }

    /**
     * Keeps a local [write] back while the sends already waiting outweigh the state (#4452), joined to
     * the last one held before it where they fit one frame together.
     *
     * It gets no seq, so no message can name it: a [QuiltMessage.FullState] or a digest sent
     * meanwhile carries [nextSeq], below the seq it will have, though the state in it has the write.
     * Naming a higher one would make the recipient drop the delta as a duplicate when it comes.
     * Under [lock].
     */
    private fun keep(write: HeldDelta<S>) {
        val last = held.lastOrNull()
        if (last != null && fitTogether(last, write)) last.join(write) else held.addLast(write)
    }

    /**
     * Sends what is held, oldest first, until the sends waiting outweigh the state again. Called as
     * each of them ends, and with none left waiting it always sends one, so nothing stays held for
     * want of a further write. Under [lock].
     */
    private fun releaseHeld() {
        if (held.isEmpty()) return
        while (held.isNotEmpty() && !outweighsState(waitingBytes)) {
            lastLocalWriteAt = clock.now()
            sendDelta(held.removeFirst().delta)
        }
        // Last, for the reason [applyIfOpen] gives. Unlike there, no caller would get what the
        // consumer's selector throws: it would end the process on Kotlin/Native. The deltas then
        // stay buffered until the next write asks again.
        try {
            collectIfUntargeted(deltaTargets(knownPeers))
        } catch (failure: Throwable) {
            logger.warn(failure) { "deltaTargets threw after held writes were sent" }
        }
    }

    /**
     * Whether [a] and [b] joined are sure to fit one frame, of [LARGEST_JOINED_BYTES] at most. `false`
     * before the limit was ever read ([notePayloadLimit]).
     *
     * The weights added are an upper bound that overwrites leave far too high, so [a] is encoded and
     * weighed afresh before the answer is no. Under [lock].
     */
    private fun fitTogether(a: HeldDelta<S>, b: HeldDelta<S>): Boolean {
        val limit = minOf((payloadLimit.value ?: return false).bytes ?: Int.MAX_VALUE, LARGEST_JOINED_BYTES)
        if (a.weight + b.weight <= limit) return true
        a.weight = encodeDelta(nextSeq + 1, a.delta).size.toLong()
        return a.weight + b.weight <= limit
    }

    /**
     * The seq our newest write has, or will have at the least. Higher than [nextSeq] while writes
     * are held. For judging whether a peer is behind us, and never for the wire. Under [lock].
     */
    private fun newestWriteSeq(): Long = if (held.isEmpty()) nextSeq else nextSeq + 1

    private fun encodeDelta(seq: Long, delta: S): ByteArray =
        codec.encode(codec.delta(sender = replica, seq = seq, delta = delta))

    private suspend fun broadcastOrLog(frame: ByteArray) {
        runCatchingCancellable { seam.broadcast(frame) }
            .onFailure { logger.debug { "delta broadcast failed: ${it.message}" } }
    }

    private fun onPeersChanged(currentPeers: Set<PeerId>) {
        lock.section {
            // A departure keeps the peer in [knownPeers] until eviction, so a quick rejoin is not
            // "new" and gets no first-contact state; it heals through [onFullState]'s push-back
            // instead. That push-back must find a free send slot, not one held by a send that died
            // with the old link.
            (knownPeers - currentPeers).forEach(::forgetLink)
            val newPeers = currentPeers - seam.selfId - knownPeers
            knownPeers += currentPeers - seam.selfId
            newPeers.forEach { peer ->
                sendFullStateTo(peer)
                // Grant-free, deliberately. Arming [digestOutstanding] here would hand every peer a
                // one-shot full-state coupon from the moment it joined, and retire the guard against
                // an unsolicited [QuiltMessage.FullStateRequest] that #1955 added. A peer whose root
                // differs may then ask in vain, but the state it wants is already on its way in the
                // [QuiltMessage.FullState] beside this digest, and the next tick's digest arms one.
                sendDigestTo(peer, armGrant = false)
            }
            // A new peer that has not gossiped contributes EMPTY to `min over live` — but the
            // cut is monotonic, so it cannot lower `S`. Safe: the joiner is FullState-synced and
            // has no concurrent history to orphan (ADR §4.5). Recompute so membership is reflected.
            if (newPeers.isNotEmpty()) recomputeCut()
        }
    }

    private fun sendFullStateTo(peer: PeerId) {
        requestFullStateSend(peer)
        scheduleFullStateRetry(peer, config.fullStateRetryLimit)
    }

    /**
     * [sendFullStateTo] for a push-back: the same whole state as a
     * [QuiltMessage.StateReply] (#3629), with the same retries, which stay plain. A retry fires
     * only when [peer] has sent nothing for [QuilterConfig.fullStateRetryInterval], and a plain
     * [QuiltMessage.FullState] then is never wrong. Under [lock].
     */
    private fun pushStateReplyTo(peer: PeerId) {
        requestStateReplySend(peer)
        scheduleFullStateRetry(peer, config.fullStateRetryLimit)
    }

    private fun scheduleFullStateRetry(peer: PeerId, attemptsLeft: Int) {
        if (attemptsLeft <= 0) {
            pendingFullStateJobs.remove(peer)
            return
        }
        pendingFullStateJobs[peer]?.cancel()
        pendingFullStateJobs[peer] = launchAfterRelease {
            delay(config.fullStateRetryInterval)
            // Through the peer's send slot, like every whole-state send (#3617): a retry that lands
            // while the previous send is still crossing a slow link supersedes it rather than
            // stacking a second whole state behind it.
            lock.section {
                if (peer !in knownPeers) return@launchAfterRelease
                requestFullStateSend(peer)
                scheduleFullStateRetry(peer, attemptsLeft - 1)
            }
        }
    }

    private fun cancelFullStateRetry(peer: PeerId) {
        pendingFullStateJobs.remove(peer)?.cancel()
    }

    private fun dispatch(sender: PeerId, swatch: Swatch): Unit = lock.section {
        cancelFullStateRetry(sender)
        // Debug only: a kind of message that a newer build added lands here, and the rules for one
        // are that the room goes on without it. A state that cannot be read is a warning ([readState]).
        val msg = runCatchingCancellable { codec.decode(swatch) }
            .onFailure { failure -> logger.debug { "undecodable frame from $sender dropped: ${failure.describeForLog()}" } }
            .getOrNull() ?: return@section
        when (msg) {
            is QuiltMessage.Delta -> onDelta(sender, msg)
            is QuiltMessage.Ack -> onAck(sender, msg)
            is QuiltMessage.FullState -> onFullState(sender, msg)
            is QuiltMessage.StateReply -> onStateReply(sender, msg)
            is QuiltMessage.Resend -> onResend(sender, msg)
            is QuiltMessage.Delivered -> onDelivered(sender, msg)
            is QuiltMessage.FullStateRequest -> onFullStateRequest(sender, msg)
            is QuiltMessage.VectorDigest -> onVectorDigest(sender, msg)
        }
    }

    /**
     * A delta below [expectedReceiveSeq] is normally a duplicate, and its content is then already in
     * the state. If it holds something the state lacks, its author has started numbering from 1
     * again, as a new [Quilter] under a reused id does (#3692). The cursor then belongs to a
     * numbering that has ended, so it is dropped, and the delta is taken as any other: applied if it
     * is the first, or buffered while a [QuiltMessage.Resend] asks for the ones before it, which are
     * not acked until they come.
     *
     * The test is one merge, so a duplicate still costs one ack and no other frame. What it cannot
     * see is a new numbering's delta that the state already holds, or one whose seq has reached the
     * cursor. Such a delta is acked, and that ack covers the new ones before it. If the link lost
     * one of those, it waits for the next delta that is noticed, or for anti-entropy. Under [lock].
     */
    private fun onDelta(sender: PeerId, msg: QuiltMessage.Delta) {
        val senderReplica = msg.sender
        takeUpPlaceOf(senderReplica)
        val delta = readState(sender, msg.needs, msg.delta)
        if (delta == null) {
            stopAt(sender, senderReplica, msg.seq)
            return
        }
        if (msg.seq < (expectedReceiveSeq[senderReplica] ?: 1L)) {
            val merged = mergedWith(sender, delta) ?: return
            if (merged != truth.state) forgetNumbering(sender, senderReplica)
        }
        // Past a delta we could not take, so this one can never be applied in its turn.
        if (msg.seq > stopOf(senderReplica)) return
        // The same seq, now readable: a new numbering has reached it.
        if (msg.seq == stopOf(senderReplica)) stoppedAt.remove(senderReplica)
        val expected = expectedReceiveSeq.getOrPut(senderReplica) { 1L }

        when {
            msg.seq == expected -> applyAndDrain(senderReplica, msg.seq, delta, sender)
            msg.seq > expected -> {
                bufferInbound(senderReplica, msg.seq, delta)
                requestResend(sender, senderReplica, fromSeq = expected, toSeq = msg.seq - 1)
            }
            else -> {
                // Duplicate or stale — re-ack for sender GC, don't re-apply
                sendAck(to = sender, originalSender = senderReplica, seq = msg.seq)
            }
        }
    }

    /**
     * The state in a frame from [sender], or `null` when this build cannot read it: it [needs] more
     * than this build knows, or the app's serializer refuses [bytes]. The caller then neither applies
     * nor acks it. Under [lock].
     *
     * [needs] is asked first, and decides alone. An app's format that skips unknown fields would
     * otherwise read a newer state without the part that this build is too old for.
     */
    private fun readState(sender: PeerId, needs: Int, bytes: ByteArray): S? {
        if (needs > KNOWN_NEEDS) {
            if (sender !in truth.peersAhead) {
                truth.peersAhead += sender
                logger.warn {
                    "[Quilter/$replica] $sender runs a newer kuilt: its state needs $needs and this build knows " +
                        "$KNOWN_NEEDS. What it writes is dropped until this app is updated."
                }
            }
            return null
        }
        return runCatchingCancellable { codec.decodeState(bytes) }
            .onFailure { failure ->
                val line = { "[Quilter/$replica] unreadable state from $sender dropped: ${failure.describeForLog()}" }
                if (warnedUnreadable.add(sender)) logger.warn(line) else logger.debug(line)
            }
            .getOrNull()
    }

    /**
     * Our state with [theirs] merged into it, or `null` when [Quilted.piece] throws. What a peer sent
     * must not end this replica, so [theirs] then counts as a state that could not be read. An
     * [Error] and a cancellation go through. Changes nothing. Under [lock].
     */
    private fun mergedWith(sender: PeerId, theirs: S): S? =
        try {
            truth.state.piece(theirs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (warnedUnmergeable.add(sender)) {
                logger.warn(failure) { "[Quilter/$replica] a state from $sender cannot be merged into ours, and is dropped" }
            } else {
                logger.debug { "[Quilter/$replica] a state from $sender cannot be merged into ours: ${failure.describeForLog()}" }
            }
            null
        }

    /**
     * Notes that [author]'s delta [seq] could not be taken ([stoppedAt]). The ones before it are still
     * asked for. A [seq] below the cursor is one we already have, or a new numbering's, which only a
     * delta that can be read shows ([onDelta]). Under [lock].
     */
    private fun stopAt(sender: PeerId, author: ReplicaId, seq: Long) {
        val expected = expectedReceiveSeq[author] ?: 1L
        if (seq < expected || seq >= stopOf(author)) return
        stoppedAt[author] = seq
        pendingInbound[author]?.let { buffer ->
            buffer.keys.removeAll { it > seq }
            if (buffer.isEmpty()) pendingInbound.remove(author)
        }
        if (seq == expected) cancelResendRetry(author) else requestResend(sender, author, fromSeq = expected, toSeq = seq - 1)
    }

    /** The seq [author]'s deltas stop at ([stoppedAt]), or [Long.MAX_VALUE]. Under [lock]. */
    private fun stopOf(author: ReplicaId): Long = stoppedAt[author] ?: Long.MAX_VALUE

    /**
     * Drops what is held against [author]'s earlier numbering: its cursor, its buffered deltas, its
     * resend retry, and an ack still owed to [ackTarget] for it, which [sendAck] would otherwise
     * send in place of the new numbering's lower ones. Under [lock].
     */
    private fun forgetNumbering(ackTarget: PeerId, author: ReplicaId) {
        logger.debug { "$author numbers its deltas from 1 again" }
        forgetReceived(author)
        rememberedCursors.remove(author)
        newestSlots[NewestKey.Ack(ackTarget, author)]?.owed = null
    }

    /** Drops [author]'s receive cursor, where it stopped, inbound buffer and resend retry. Under [lock]. */
    private fun forgetReceived(author: ReplicaId) {
        expectedReceiveSeq.remove(author)
        stoppedAt.remove(author)
        pendingInbound.remove(author)
        cancelResendRetry(author)
    }

    private fun applyAndDrain(senderReplica: ReplicaId, seq: Long, delta: S, ackTarget: PeerId) {
        if (!applyInTurn(senderReplica, seq, delta, ackTarget)) return
        drainPendingInbound(senderReplica, ackTarget)
        // Cancel the Resend retry only when the gap has fully closed — the
        // [QuilterConfig.resendRetryInterval] contract. After a *partial* drain (the drain
        // stopped at a still-missing seq with later deltas still buffered) the retry must
        // stay armed for the remaining range: in a low-traffic system it is the only
        // mechanism that heals a gap whose retransmission was itself dropped.
        val remaining = pendingInbound[senderReplica]
        if (remaining == null) {
            cancelResendRetry(senderReplica)
        } else {
            scheduleResendRetry(ackTarget, senderReplica, remaining.keys.max())
        }
    }

    /**
     * Applies [author]'s delta [seq], the next one of its, and acks it. One that cannot be merged
     * stops the author there ([stopAt]). Returns whether it was applied. Under [lock].
     */
    private fun applyInTurn(author: ReplicaId, seq: Long, delta: S, ackTarget: PeerId): Boolean {
        val merged = mergedWith(ackTarget, delta)
        if (merged == null) {
            stopAt(ackTarget, author, seq)
            return false
        }
        truth.state = merged
        expectedReceiveSeq[author] = seq + 1
        recomputeDeliveredLocal()
        sendAck(to = ackTarget, originalSender = author, seq = seq)
        return true
    }

    private fun drainPendingInbound(senderReplica: ReplicaId, ackTarget: PeerId) {
        val buffer = pendingInbound[senderReplica] ?: return
        var next = expectedReceiveSeq[senderReplica] ?: 1L
        while (true) {
            val delta = buffer.remove(next) ?: break
            if (!applyInTurn(senderReplica, next, delta, ackTarget)) break
            next++
        }
        if (buffer.isEmpty()) pendingInbound.remove(senderReplica)
    }

    private fun bufferInbound(senderReplica: ReplicaId, seq: Long, delta: S) {
        pendingInbound.getOrPut(senderReplica) { mutableMapOf() }[seq] = delta
    }

    /**
     * Asks [to] for [sender]'s deltas in this range, now and until they come.
     *
     * Each delta that arrives behind a gap comes here, with the whole gap. A sender whose whole state
     * we cannot read answers with deltas only, so asking for all of it each time would have the whole
     * gap replayed to the room each time. While a retry is open there, only what it does not ask for
     * yet is asked for now, and the retry covers that too. It keeps its time, or steady losses would
     * put it off for ever.
     */
    private fun requestResend(to: PeerId, sender: ReplicaId, fromSeq: Long, toSeq: Long) {
        val open = pendingResends[sender]
        if (open == null || to !in unreadableRoots) {
            sendResend(to, sender, fromSeq, toSeq)
            scheduleResendRetry(to, sender, toSeq)
            return
        }
        val buffered = pendingInbound[sender].orEmpty()
        val notAskedFor = (maxOf(fromSeq, open.toSeq + 1)..toSeq).firstOrNull { it !in buffered }
        if (notAskedFor != null) sendResend(to, sender, notAskedFor, toSeq)
        open.to = to
        open.toSeq = maxOf(open.toSeq, toSeq)
    }

    private fun sendResend(to: PeerId, sender: ReplicaId, fromSeq: Long, toSeq: Long) {
        val msg = QuiltMessage.Resend(
            requester = replica,
            sender = sender,
            fromSeq = fromSeq,
            toSeq = toSeq,
            deltasOnly = to in unreadableRoots,
        )
        val bytes = codec.encode(msg)
        launchAfterRelease {
            runCatchingCancellable { seam.sendTo(to, bytes) }
                .onFailure { logger.debug { "sendResend to $to failed: ${it.message}" } }
        }
    }

    /** Asks again for what is missing up to [toSeq], once [QuilterConfig.resendRetryInterval] has passed. Under [lock]. */
    private fun scheduleResendRetry(to: PeerId, sender: ReplicaId, toSeq: Long) {
        cancelResendRetry(sender)
        val retry = launchAfterRelease {
            delay(config.resendRetryInterval)
            // Lock the state re-check + reschedule, NOT the preceding delay. `sendResend` only
            // creates the send, which starts once the lock is let go.
            lock.section {
                val open = pendingResends[sender] ?: return@section
                // Re-check that the gap is still open before retrying.
                val stillExpecting = expectedReceiveSeq[sender] ?: 1L
                if (stillExpecting <= open.toSeq) {
                    val buffered = pendingInbound[sender].orEmpty()
                    var lastMissing = open.toSeq
                    while (lastMissing in buffered) lastMissing--
                    sendResend(open.to, sender, stillExpecting, lastMissing)
                    scheduleResendRetry(open.to, sender, open.toSeq)
                }
            }
        }
        pendingResends[sender] = OpenResend(to, toSeq, retry)
    }

    private fun cancelResendRetry(sender: ReplicaId) {
        pendingResends.remove(sender)?.retry?.cancel()
    }

    /**
     * Acks [originalSender]'s deltas through [seq] to [to]. An ack covers every lower one and
     * [onAck] keeps the highest, so behind a peer that is not reading one waits and the highest
     * since is owed ([sendNewest]). With none waiting, every call sends, a repeat too: the ack
     * before it may have been lost. Under [lock].
     */
    private fun sendAck(to: PeerId, originalSender: ReplicaId, seq: Long) {
        val key = NewestKey.Ack(to, originalSender)
        val owed = (newestSlots[key]?.owed as? QuiltMessage.Ack)?.seq ?: 0L
        sendNewest(key, QuiltMessage.Ack(acker = replica, sender = originalSender, seq = maxOf(owed, seq))) { seam.sendTo(to, it) }
    }

    /**
     * Records the acker's progress on MY deltas, keyed by [acker] — the transport-level
     * [PeerId] the ack arrived from. It must never be a PeerId fabricated from the wire
     * message's [ReplicaId]: the two identity domains are decoupled (the convenience
     * factory explicitly supports a custom [replica] id), so a fabricated key would never
     * match [knownPeers] and [recomputeUniversalAck]'s watermark would be frozen at 0
     * forever, pinning [pendingDeltas] unboundedly.
     *
     * An ack above [nextSeq] names a delta we never minted. It was meant for an earlier [Quilter]
     * under this id (#3692), and counting it would collect our own deltas before anyone has them.
     */
    private fun onAck(acker: PeerId, msg: QuiltMessage.Ack) {
        if (msg.sender != replica || msg.seq > nextSeq) return
        val current = ackedThrough[acker] ?: 0L
        if (msg.seq > current) ackedThrough[acker] = msg.seq
        recomputeUniversalAck()
    }

    /**
     * Advances the GC watermark and prunes the pending-delta buffer.
     *
     * Computes `min(ackedThrough)` over [deltaTargets]`(knownPeers)` — the peers this
     * replica actually pushes deltas to — and updates [universalAckFlow] monotonically.
     * Any pending delta at or below the new watermark is removed.
     *
     * Peers outside the delta-target set cannot pin the watermark; they converge via the
     * anti-entropy backstop ([reconcileWithRandomPeer]) rather than acks. When
     * [deltaTargets] is the identity (the default), this is `min over knownPeers` — the
     * same behaviour as before Phase 1. With no delta target the watermark stays where it is
     * and the whole buffer is collected instead: see [collectIfUntargeted].
     */
    private fun recomputeUniversalAck() {
        val targets = deltaTargets(knownPeers)
        if (collectIfUntargeted(targets)) return
        val candidate = targets.minOfOrNull { peer -> ackedThrough[peer] ?: 0L } ?: return
        val next = maxOf(truth.universalAck, candidate)
        truth.universalAck = next
        gcPendingDeltas(next)
    }

    private fun gcPendingDeltas(universalAck: Long) {
        pendingDeltas.keys.removeAll { it <= universalAck }
    }

    /** The last of our own deltas that we no longer have, and so can no longer replay. They go in order. Under [lock]. */
    private fun collectedThrough(): Long = (pendingDeltas.keys.minOrNull() ?: (nextSeq + 1)) - 1

    /**
     * With no delta target, drops every buffered delta and returns `true` (#4108). Under [lock].
     *
     * Nobody is left to ack them, so they would otherwise stay until the next joiner acks, one
     * more per local write. Nothing needs them: [onResend] answers a range that is not wholly
     * buffered with a [QuiltMessage.FullState], and a new peer gets one on first contact.
     *
     * [universalAckFlow] does not move: no peer acknowledged these deltas, and a consumer may
     * read the watermark as "every target has my writes".
     */
    private fun collectIfUntargeted(targets: Set<PeerId>): Boolean {
        if (targets.isNotEmpty()) return false
        pendingDeltas.clear()
        return true
    }

    /**
     * Processes an inbound [QuiltMessage.FullState] from [sender].
     *
     * Three cases:
     * - **Incoming advances our state** (`merged != current`): merge, recompute delivered.
     * - **Incoming is strictly behind** (`merged == current && state != current`): the
     *   sender is lagging, and what goes back depends on whether we asked for the state.
     *   - **Unasked**: push our whole state back at once, so the sender heals without waiting
     *     for anti-entropy. This is the fix for the reconnect timing gap (#828): the
     *     reconnecting Quilter sends its own empty first-contact FullState (from
     *     `onPeersChanged → sendFullStateTo(hub)`) *after* its collector has subscribed, so that
     *     FullState is guaranteed to reach the hub; the hub sees an empty/lagging state and
     *     pushes its full history back in response. Prompt, not anti-entropy-cadence.
     *
     *     The push-back is a [QuiltMessage.StateReply] (#3629), which carries the same whole
     *     state. What differs is the next hop: one that lands behind *its* receiver draws a digest
     *     ([onStateReply]), never a whole state. Two lagged peers that both write would otherwise
     *     bounce whole states for as long as the writes outpace the link, each push-back landing
     *     behind the other's newest write, and no request starts that chain, so not answering
     *     requested states with whole states does not end it. So a chain is at most two whole
     *     states: an unasked one and a [QuiltMessage.StateReply].
     *   - **Asked for** (our [outstandingRequest] names the sender): send the sender our digest
     *     with the grant armed, as the tick does, and not our whole state (#3629). On a lagged
     *     link under churn, a requested state usually lands behind only because our newest
     *     writes are still crossing to the sender, and our whole state would land behind it in
     *     turn: the pair bounced whole states until one landed equal, and on bee's rig those
     *     push-backs were most of the whole-state traffic. The digest lets the sender ask for
     *     exactly what it lacks: nothing, a [QuiltMessage.Resend], or, through the armed grant,
     *     our whole state. The receive cursor is resynced first, so the digest's vector
     *     carries the sender's own seq.
     *
     *     The same state from the same peer, while ours has not changed either, draws no second
     *     digest ([answeredByDigest]), unless our vector shows a write the peer had not seen when we
     *     asked. If two replicas merge the same writes to different results, each sees the other
     *     behind for ever, and each digest makes the other ask again. The pair would send whole
     *     states without a pause (#4572). It now sends one for each digest from the tick.
     *
     *     How long the heal takes depends on what the digest shows. When it shows the gap the
     *     heal is one hop longer than a push-back: the sender's request, then our state. When
     *     it does not, the heal waits for the next digest exchange on this pair, or for the
     *     sender's [QuilterConfig.dominatedDigestBackstop]. That happens two ways. A gap in our
     *     own deltas is asked for by [QuiltMessage.Resend], whose deltas are broadcast and can be
     *     lost the same way the original was. And our vector can understate what we hold, when
     *     another replica's writes reached us inside a third peer's whole state, which raises
     *     only that peer's cursor, so the sender's vector can seem to dominate ours.
     *
     *   A first contact is normally unasked. A request needs a digest from the sender on the
     *   current link, and the link's departure ([forgetLink]) clears it, so the first contact
     *   of a peer that rejoins arrives with no request to it. One case misreads it as asked:
     *   the peer restarts under the same [PeerId] while a request to its old run is still
     *   inside [QuilterConfig.fullStateRequestTimeout], and the departure never reaches
     *   [onPeersChanged], as when [Seam.peers] conflates a leave and a rejoin. It still heals,
     *   through the digest's armed grant, on the bound above.
     * - **Incoming equals our state exactly** (`state == current`): steady-state tick,
     *   no-op. No push-back here — avoids a FullState storm when all peers are already equal.
     *
     * Both answers are called under [lock] and leave their suspending sends to
     * [launchAfterRelease], which starts them once the lock is let go, so this call is safe and
     * non-suspending.
     *
     * Whatever the merge outcome, the heal also resynchronises the receive watermark
     * ([resyncReceiveCursor]) — a FullState is a statement that the sender's history through
     * [QuiltMessage.FullState.upThrough] is absorbed, so the receive cursor, inbound buffer,
     * and the sender's ack bookkeeping must all reflect it.
     */
    private fun onFullState(sender: PeerId, msg: QuiltMessage.FullState) {
        val request = outstandingRequest?.takeIf { it.peer == sender }
        // Also when it cannot be taken: it is the answer, and no other is coming.
        if (request != null) clearOutstandingRequest()
        if (!absorbWholeState(sender, msg.sender, msg.needs, msg.state, msg.upThrough, msg.collectedThrough)) return
        // A state we asked for gets our digest, and the sender asks for our whole state only if
        // it shows the sender lacks something (#3629); one we did not ask for, such as a first
        // contact, gets our whole state at once (#828).
        if (request == null) return pushStateReplyTo(sender)
        // One that shows nothing goes once for each pair of states, or two states that never agree
        // would cross without a pause.
        val showsALack = seenVector().entries.any { (author, high) -> author != msg.sender && high > request.seen[author] }
        val states = StatePair(theirs = fnv1a64(msg.state), ours = stateRoot())
        val isRepeat = answeredByDigest.put(sender, states) == states
        if (showsALack || !isRepeat) sendDigestTo(sender, armGrant = true)
    }

    /**
     * Notes that a whole state from [sender], in [bytes], could not be read or merged, so that the next
     * digest offering the same bytes asks for nothing ([unreadableRoots]), and that a
     * [QuiltMessage.Resend] to it asks for deltas only.
     *
     * Such a state may hold something unreadable of *another* author, while [author]'s own deltas can
     * all be read. So it stops [author] only where the delta we need next is gone, which the state
     * says ([collectedThrough]). Otherwise each later delta would ask for that one, and get a whole
     * state, again. A delta that [author] still has is asked for until it comes.
     *
     * An author that we evicted comes back with its old deltas gone, which may all have been heard
     * ([rememberedCursors]). Then it goes on from there. Not if it has written fewer since than we had
     * heard: it has started numbering again.
     *
     * A state from before the gap we ask about, as when [author] has started numbering again, ends
     * the retry. If the gap is real, the next digest shows it. Under [lock].
     */
    private fun refuseWholeState(sender: PeerId, author: ReplicaId, bytes: ByteArray, upThrough: Long, collectedThrough: Long) {
        unreadableRoots[sender] = fnv1a64(bytes)
        if ((expectedReceiveSeq[author] ?: 1L) <= collectedThrough) {
            val heardThrough = (rememberedCursors.remove(author)?.heard ?: 1L) - 1
            if (heardThrough <= upThrough) resyncReceiveCursor(sender, author, heardThrough)
        }
        val next = expectedReceiveSeq[author] ?: 1L
        when {
            next <= collectedThrough -> stopAt(sender, author, next)
            next > upThrough -> cancelResendRetry(author)
        }
    }

    /**
     * An inbound [QuiltMessage.StateReply]: [sender]'s push-back on a [QuiltMessage.FullState] of
     * ours that landed behind it (#3629). Absorbed as a [QuiltMessage.FullState] is, merge and
     * cursor resync alike. When it lands strictly behind us in turn, as it does when we wrote while
     * it crossed the link, it draws our digest with the grant armed, as a state we asked for does,
     * and never our whole state: that is the hop that ends the chain. The sender then asks for our
     * whole state only if the digest shows it lacks something, and gets it as a plain
     * [QuiltMessage.FullState] answering that request.
     *
     * It never clears [outstandingRequest]. A request to [sender] is answered by a
     * [QuiltMessage.FullState]: [sender]'s send slot sends a plain one whenever a request is owed,
     * even beside a [QuiltMessage.StateReply].
     */
    private fun onStateReply(sender: PeerId, msg: QuiltMessage.StateReply) {
        if (absorbWholeState(sender, msg.sender, msg.needs, msg.state, msg.upThrough, msg.collectedThrough)) sendDigestTo(sender, armGrant = true)
    }

    /**
     * Merges the whole state in [bytes] from [sender], whose replica is [senderReplica], and resyncs
     * the receive cursor to [upThrough]. Returns whether the state was strictly behind ours, for the
     * caller to answer. One that cannot be read or merged changes nothing here, and gets no answer
     * ([refuseWholeState]). Under [lock].
     */
    private fun absorbWholeState(
        sender: PeerId,
        senderReplica: ReplicaId,
        needs: Int,
        bytes: ByteArray,
        upThrough: Long,
        collectedThrough: Long,
    ): Boolean {
        learnReplicaOf(sender, senderReplica)
        val current = truth.state
        val state = readState(sender, needs, bytes)
        val merged = state?.let { mergedWith(sender, it) }
        if (merged == null) {
            refuseWholeState(sender, senderReplica, bytes, upThrough, collectedThrough)
            return false
        }
        unreadableRoots.remove(sender)
        // When state == current the sender is already up to date, and nothing goes back.
        val senderBehind = merged == current && state != current
        if (merged != current) {
            truth.state = merged
            recomputeDeliveredLocal()
        }
        // Before answering, so the digest's vector carries the sender's own seq (#3629). A
        // digest that understates it reads to the sender as us lacking its writes, and the
        // sender then waits out the dominated-digest backstop instead of asking at once.
        resyncReceiveCursor(sender, senderReplica, upThrough)
        return senderBehind
    }

    /**
     * An inbound anti-entropy digest ([QuiltMessage.VectorDigest]).
     *
     * - **Roots match.** Every receive cursor rises to the sender's vector, since the states are
     *   equal and so hold the same history, and buffered deltas drain. Only the sender's own
     *   component is acked: a third party's ack is for that third party to collect. This is the
     *   #1266 obligation of a digest, since on a match no state ships.
     * - **The sender has seen no more than we have, of anyone.** Its digest is stale, or it is
     *   behind and will ask us. Nothing is asked for, until the run outlasts
     *   [QuilterConfig.dominatedDigestBackstop]. A digest whose root is one of our
     *   [recentRoots] ends the run: the sender holds a state we once held (#3629).
     * - **The sender has deltas of its own we have not received.** They are asked for by
     *   [QuiltMessage.Resend], which the sender answers from its delta buffer, and with a whole
     *   state once it has GC'd the range or the range outweighs the state (#4452).
     * - **Anything else**: equal vectors with different roots, a third party's deltas we lack, or
     *   a gap of the sender's that a [QuiltMessage.Resend] is already open for. The whole state is
     *   asked for, within the bounds of [mayRequestFullStateFrom]. So it is when the deltas we lack
     *   start with one we cannot read ([stoppedAt]), unless that very state was unreadable too
     *   ([unreadableRoots]).
     *
     * A mismatch never moves a cursor or acks. An ack would claim history we have not received and drop
     * the buffered deltas covering it. The state that is asked for carries its own `upThrough`.
     *
     * The last of those is the backstop for the Resend. The sender replays deltas by **broadcast**,
     * so where the broadcast path to us is what lost the delta, the answer is lost the same way,
     * every time. A digest arriving while the gap is still open, whatever opened it, therefore
     * falls back to the whole state rather than asking by Resend again. On a link that lags more
     * than the interval this can cost one whole state per lost delta, where the Resend alone
     * would have done.
     */
    private fun onVectorDigest(sender: PeerId, msg: QuiltMessage.VectorDigest) {
        learnReplicaOf(sender, msg.sender)
        val firstOnThisLink = digestSeenThisLink.add(sender)
        val seen = msg.seen
        if (msg.root == stateRoot()) {
            staleDigestSkips.remove(sender)
            dominatedSince.remove(sender)
            seen.entries.forEach { (author, high) ->
                when (author) {
                    replica -> Unit
                    msg.sender -> resyncReceiveCursor(sender, author, high)
                    // Raising the cursor would put the author in our digest, for this peer to take back once it forgets it.
                    else -> if (isForgotten(author)) confirmPlaceOf(author, high) else raiseReceiveCursor(sender, author, high)
                }
            }
            trimRemembered(named = seen.entries.keys)
            return
        }
        // Our held writes count as seen: a peer that lacks them is behind us, and has nothing for us.
        val ours = seenVector(own = newestWriteSeq()).ceilWith(forgottenOf(seen, msg.sender))
        // The last delta of the sender's own that asking by Resend can still bring us.
        val resendable = minOf(seen[msg.sender], stopOf(msg.sender) - 1)
        when {
            ours.dominates(seen) && ours != seen -> {
                if (msg.root in recentRoots) {
                    // A state we once held: nothing we lack, so the run ends (#3629).
                    recentRootHits++
                    dominatedSince.remove(sender)
                    return
                }
                val since = dominatedSince.getOrPut(sender) { clock.now() }
                if (clock.now() - since < config.dominatedDigestBackstop.inWholeMilliseconds) return
                requestFullStateIfAllowed(sender, msg, firstOnThisLink)
            }
            resendable > ours[msg.sender] && msg.sender !in pendingResends -> {
                dominatedSince.remove(sender)
                val from = expectedReceiveSeq[msg.sender] ?: 1L
                requestResend(sender, msg.sender, fromSeq = from, toSeq = resendable)
            }
            else -> {
                dominatedSince.remove(sender)
                requestFullStateIfAllowed(sender, msg, firstOnThisLink)
            }
        }
    }

    private fun requestFullStateIfAllowed(sender: PeerId, digest: QuiltMessage.VectorDigest, firstOnThisLink: Boolean) {
        if (unreadableRoots[sender] == digest.root) return // the very state we could not read
        if (!mayRequestFullStateFrom(sender)) return
        dominatedSince.remove(sender)
        sendFullStateRequest(sender, digest, firstOnThisLink)
    }

    /** Asks [sender] for its whole state, holding the one-in-flight bound unless [firstOnThisLink]. Under [lock]. */
    private fun sendFullStateRequest(sender: PeerId, digest: QuiltMessage.VectorDigest, firstOnThisLink: Boolean) {
        // The first digest on a link is normally the peer's grant-free first-contact one, so the peer
        // will drop this request as unsolicited and no reply is coming: holding the bound for it
        // would shut every request out until the timeout, once per join. If the announcement was
        // lost and this is a real tick, one reply ships outside the bound, once per link.
        if (!firstOnThisLink) armOutstandingRequest(sender, digest.seen)
        val bytes = codec.encode(QuiltMessage.FullStateRequest(requester = replica, sender = digest.sender))
        launchAfterRelease {
            runCatchingCancellable { seam.sendTo(sender, bytes) }
                .onFailure { logger.debug { "fullStateRequest to $sender failed: ${it.message}" } }
        }
    }

    /**
     * Whether a mismatched digest from [sender] may ask for its whole state now (#3617). Under [lock].
     *
     * No, while this replica already has a request in flight to anyone ([outstandingRequest]): one
     * whole state at a time is the bound. No, too, while [sender] is a delta target that has not
     * acked our newest write **and** that write is younger than [QuilterConfig.antiEntropyInterval],
     * since the mismatch is then most likely that write still on its way there. An unacked write
     * older than that is presumed lost, as after a partition, and nothing else re-sends it until a
     * later write reveals the gap, so the digest is answered at once. Even a recent write is
     * skipped for only [QuilterConfig.staleDigestSkipLimit] digests in a row, because a replica
     * that writes more often than the interval always has a recent one. A skip from the in-flight
     * bound does not count against that limit.
     */
    private fun mayRequestFullStateFrom(sender: PeerId): Boolean {
        outstandingRequest?.let { inFlight ->
            logger.debug { "fullStateRequest to $sender skipped — one to ${inFlight.peer} is in flight" }
            return false
        }
        val skips = staleDigestSkips[sender] ?: 0
        val ourWriteInFlight = (ackedThrough[sender] ?: 0L) < newestWriteSeq() &&
            clock.now() - lastLocalWriteAt < config.antiEntropyInterval.inWholeMilliseconds &&
            sender in deltaTargets(knownPeers)
        if (ourWriteInFlight && skips < config.staleDigestSkipLimit) {
            staleDigestSkips[sender] = skips + 1
            return false
        }
        staleDigestSkips.remove(sender)
        return true
    }

    /** Records a request in flight to [peer], prompted by a digest with [seen]. Cleared by [onFullState] or after the timeout. Under [lock]. */
    private fun armOutstandingRequest(peer: PeerId, seen: VersionVector) {
        clearOutstandingRequest()
        lateinit var request: OutstandingFullStateRequest
        val expiry = launchAfterRelease {
            delay(config.fullStateRequestTimeout)
            lock.section { if (outstandingRequest === request) outstandingRequest = null }
        }
        request = OutstandingFullStateRequest(peer, seen, expiry)
        outstandingRequest = request
    }

    /** Drops the request in flight, if any, and its expiry timer. Under [lock]. */
    private fun clearOutstandingRequest() {
        outstandingRequest?.expiry?.cancel()
        outstandingRequest = null
    }

    /**
     * Drops what this replica holds against [peer]'s current link: its whole-state and ack send slots, the
     * request in flight to it, its skip count, and whether it has sent a digest on this link.
     * Called when [peer] leaves [Seam.peers] and when it is evicted. A frame lost with the old link
     * must not leave either bound shut. Under [lock].
     *
     * The orphaned senders, if any, are cancelled once the lock is let go ([forgetFullStateSlot],
     * [forgetAckSlots]).
     */
    private fun forgetLink(peer: PeerId) {
        if (outstandingRequest?.peer == peer) clearOutstandingRequest()
        staleDigestSkips.remove(peer)
        dominatedSince.remove(peer)
        answeredByDigest.remove(peer)
        digestSeenThisLink.remove(peer)
        forgetFullStateSlot(peer)
        forgetAckSlots(peer)
    }

    /**
     * A peer's reply to our digest, asking for the state. Ships it through the send slot ([requestFullStateSend]) rather than via
     * [sendFullStateTo]: that helper arms [scheduleFullStateRetry], which exists for the
     * first-contact path, and running it here would put two independent retry machines on one
     * peer.
     *
     * No retry is armed instead, because the **requester** re-drives the exchange: it asks again
     * on the next digest whose root disagrees with its own. Note this is not "anti-entropy retries
     * every interval" — [reconcileWithRandomPeer] draws **one** peer uniformly per tick, so any
     * given peer is re-digested at rate 1/N, a coupon-collector wait rather than the next round.
     * That is the same tail every heal on this path already has, so it costs nothing extra here.
     */
    private fun onFullStateRequest(sender: PeerId, msg: QuiltMessage.FullStateRequest) {
        if (msg.sender != replica) return // mirrors onResend's guard — not our state being asked for
        if (!digestOutstanding.remove(sender)) {
            logger.debug { "unsolicited fullStateRequest from $sender — ignored" }
            return
        }
        requestFullStateSend(sender)
    }

    /**
     * Fast-forwards the per-sender receive cursor past the history [upThrough] already covers
     * (#1266). Called for a whole state and for a digest whose root matches — an anti-entropy round must
     * resync the cursor whether or not it ships state. Without this, a receiver whose gap
     * range outlives the sender's GC — the late-joiner case — livelocks: every subsequent
     * delta is buffered against a cursor that can never advance, each one costs a
     * Resend → FullState round-trip, the receiver never acks via the delta path, and the
     * sender's [pendingDeltas] (plus this side's [pendingInbound]) grow without bound.
     *
     * Drops buffered inbound deltas at or below the sender's high-water (their effects
     * are already merged), acks the high-water so the sender's watermark can advance,
     * drains anything now contiguous, and cancels the Resend retry once no gap remains.
     *
     * Returns immediately at `upThrough <= 0`, which is the floor for a sender that has never
     * applied a local mutation ([nextSeq] starts at `0`): there is no history to fast-forward
     * past and nothing to ack.
     */
    private fun resyncReceiveCursor(sender: PeerId, senderReplica: ReplicaId, upThrough: Long) {
        if (upThrough <= 0L) return
        fastForwardReceiveCursor(senderReplica, upThrough)
        // Ack the snapshot's high-water even when no fast-forward was needed: the ack is
        // idempotent at the sender (it keeps the max) and heals a previously-lost ack.
        sendAck(to = sender, originalSender = senderReplica, seq = upThrough)
        drainAfterFastForward(senderReplica, sender)
    }

    /**
     * [resyncReceiveCursor] for a replica other than the digest's sender (#3622): the same
     * fast-forward and drain, without the ack, which only [author] can collect. [sender] is where
     * the drained deltas are acked, as [onDelta] acks a relayed delta to its relay. Under [lock].
     */
    private fun raiseReceiveCursor(sender: PeerId, author: ReplicaId, high: Long) {
        if (high <= 0L) return
        fastForwardReceiveCursor(author, high)
        drainAfterFastForward(author, sender)
    }

    /** Moves [author]'s receive cursor past [high] and drops buffered deltas it covers. Under [lock]. */
    private fun fastForwardReceiveCursor(author: ReplicaId, high: Long) {
        val expected = expectedReceiveSeq[author] ?: 1L
        if (high < expected) return
        expectedReceiveSeq[author] = seqAfter(high)
        pendingInbound[author]?.let { buffer ->
            buffer.keys.removeAll { it <= high }
            if (buffer.isEmpty()) pendingInbound.remove(author)
        }
        if (stopOf(author) <= high) stoppedAt.remove(author)
    }

    /** Drains what is now contiguous for [author], acking to [ackTarget], and ends a closed gap's retry. */
    private fun drainAfterFastForward(author: ReplicaId, ackTarget: PeerId) {
        drainPendingInbound(author, ackTarget)
        if (author !in pendingInbound) cancelResendRetry(author)
    }

    /**
     * Absorbs a peer's gossiped delivered VV into its row of the [frontiers] matrix clock and recomputes the cut and
     * the frontier.
     *
     * **Within one run of a peer the row only grows.** A run never delivers less than it had. So a row that is lower is
     * an older one that comes late, as it can when both ends of a mesh link dial again at one moment (#4855).
     * Taken as the newest, it would hide a write that the peer has told of and that is still on its way here. A
     * [us.tractat.kuilt.crdt.MovableTree] would then be cleaned up without that write, and a node could end somewhere else for good.
     *
     * **Another replica id is another run, and replaces the row.** A peer that started again may have less, since each start
     * has a new id by default ([freshReplicaId]). Kept, the old row could name a write that died with the last run, and the clean-up would
     * wait for it for ever (#4829).
     *
     * **If an app passes one id of its own at each start,** the old row stays, also where the peer came back with less.
     * If what it lacks is its own, the clean-up waits until it has written as much again. If it is the write of a third peer that nobody
     * else got, the wait lasts until the peer that came back is evicted, or starts under a new id. And a row that names more
     * than the peer has can let a tree be cleaned up too early (#4863).
     *
     * **What is left:** a [QuiltMessage.Delivered] from before a restart that arrives after the first one of the new run. It has
     * the old id, so it replaces the new row until the next one comes. If a write of the new run is late as well, a node can end somewhere
     * else after all (#4863).
     */
    private fun onDelivered(sender: PeerId, msg: QuiltMessage.Delivered) {
        val sameRun = frontierWriters.put(sender, msg.sender) == msg.sender
        frontiers[sender] = frontiers[sender]?.takeIf { sameRun }?.ceilWith(msg.vector) ?: msg.vector
        recomputeCut()
    }

    /**
     * Answers a gap. The requested deltas are re-broadcast, unless the requester is better served
     * by one [QuiltMessage.FullState]: when part of the range is already GC'd, so the deltas alone
     * cannot close the gap, or when the deltas weigh more than the encoded state (#4452), so the
     * snapshot is the shorter way to the same place. The state's `upThrough` moves the requester's
     * cursor past the range, drops the deltas it had buffered behind the gap, and ends its retry
     * ([resyncReceiveCursor]).
     *
     * With [QuiltMessage.Resend.deltasOnly] the weight does not count. A whole state that the requester
     * cannot read then only goes out when a delta is gone, and says so ([refuseWholeState]).
     *
     * A whole state is addressed to [requester], the transport-level [PeerId] the Resend arrived
     * from, never a PeerId fabricated from the wire message's [ReplicaId]: with a custom replica
     * id the fabricated peer is unknown to the seam and the resulting PeerNotConnected is
     * swallowed, silently disabling the gap-heal path. It reaches [requester] wherever the Resend
     * reached us, since a Resend is itself sent with [Seam.sendTo]: over an overlay that relays
     * broadcasts only, a requester with no direct link never gets this far.
     *
     * It goes through the send slot alone (#3622), like [onFullStateRequest]: the requester just
     * reached us, so the first-contact retry machine [sendFullStateTo] arms has nothing to retry.
     * A repeated Resend while one is being sent therefore marks the slot, and does not queue
     * another state.
     */
    private fun onResend(requester: PeerId, msg: QuiltMessage.Resend) {
        if (msg.sender != replica) return
        val range = msg.fromSeq..msg.toSeq
        val weight = bufferedWeight(range)
        when {
            weight == null -> requestFullStateSend(requester)
            !msg.deltasOnly && outweighsState(weight) -> sendFullStateOrReplay(requester, range)
            else -> replay(range)
        }
    }

    /**
     * Answers with the whole state, or with the deltas in [range] when the state is over the
     * seam's [Seam.maxPayloadBytes]: the seam would refuse the state every time, and the requester
     * would go on asking, where deltas that fit do close the gap (#4452). Under [lock].
     *
     * The limit is read once [lock] is let go, never under it: a mesh takes its own lock to answer,
     * and holds that lock while it publishes the roster [onPeersChanged] collects.
     */
    private fun sendFullStateOrReplay(requester: PeerId, range: LongRange) {
        launchAfterRelease {
            val limit = seam.maxPayloadBytes
            lock.section {
                if (limit != null && truth.encodedBytes > limit) replay(range) else requestFullStateSend(requester)
            }
        }
    }

    /**
     * What the deltas in [range] weigh as frames, or `null` if any of them is no longer buffered.
     * Stops at the first one missing, so a peer naming an absurd range costs at most a walk of
     * [pendingDeltas]. Under [lock].
     */
    private fun bufferedWeight(range: LongRange): Long? {
        var weight = 0L
        for (seq in range) weight += (pendingDeltas[seq] ?: return null).encodedBytes
        return weight
    }

    /** Re-broadcasts the deltas in [range] that are still buffered, but for those just replayed ([REPLAY_PAUSE]). Under [lock]. */
    private fun replay(range: LongRange) {
        val now = clock.now()
        val pause = minOf(REPLAY_PAUSE, config.resendRetryInterval / 2).inWholeMilliseconds
        for (seq in range) {
            val pending = pendingDeltas[seq] ?: continue
            if (pending.replayedAt?.let { now - it < pause } == true) continue
            pending.replayedAt = now
            val frame = encodeDelta(seq, pending.delta)
            // Not a child of [writeSends]: [drainAndClose] does not wait for what a peer asked for.
            launchAfterRelease { broadcastOrLog(frame) }
        }
    }
}

/**
 * The contiguous (gap-free) frontier of a set of causal [Dot]s, walked up from [floor]: for
 * each author, the highest `seq` such that every seq in `floor[author] + 1 .. seq` is present
 * in [dots]. A gap stops the frontier at the gap — dots `{1, 2, 4}` over an empty floor yield
 * high-water `2`. Authors with no dot at `seq == 1` and no floor entry contribute nothing
 * (omitted, reading as `0`). This is exactly the **delivered** quantity the causal-stability
 * barrier requires (ADR-003 addendum v3).
 *
 * [floor] is [Quilted.causalFloor] — the dots a compacting CRDT delivered and has since purged
 * *without retaining their identities*, so they are no longer in [dots]. Counting from `0`
 * would stop at the first swallowed seq; because a floor is downward-closed that seq is `1`,
 * so the author's high-water would collapse to `0`, be gossiped as a regression, and pin every
 * downstream GC below the gap **forever**. The floor asserts those dots were delivered, so the
 * walk starts above them.
 *
 * The two halves are a **union, not a partition** — a dot at or below [floor] may also appear
 * in [dots] (see [Quilted.causalDots]). That is harmless here: the walk only ever reads seqs
 * strictly above the floor, so a duplicate below it is simply never consulted.
 *
 * [floor] is deliberately **not** defaulted. `VersionVector.EMPTY` is exactly the pre-#2127
 * behaviour, so a default would let a future call site silently reintroduce the frontier
 * collapse this parameter exists to prevent.
 *
 * **The implementation lives in `:kuilt-crdt` as [VersionVector.Companion.contiguous]** (#2019).
 * It moved there because `:kuilt-conformance`'s lattice-law generator has to derive the *same*
 * quantity to reach `compact()`, and cannot see this module. Two copies would make that sameness
 * a coincidence a golden test could pin only against today's behaviour, not against future drift
 * in what the frontier is *meant* to be. This name stays as the reading `Quilter` is written in.
 */
internal fun contiguousFrontier(dots: Set<Dot>, floor: VersionVector): VersionVector =
    VersionVector.contiguous(dots, floor)

/**
 * One of a [Quilter]'s own deltas, kept until every target has acked it. [encodedBytes] is the size
 * of the frame it was first broadcast in, and [delta] may be several writes joined, which a replay reproduces exactly, so a range can be
 * weighed without encoding it again (#4452). [replayedAt] is when it was last replayed, on the
 * [Quilter]'s clock and under its lock, or `null`.
 */
internal class PendingDelta<S>(val delta: S, val encodedBytes: Int) {
    var replayedAt: Long? = null
}

/** A [QuiltMessage.Resend] to [to] through [toSeq] that has not closed its gap yet, and the [retry] that asks again. Mutated only under the owning [Quilter]'s lock. */
private class OpenResend(var to: PeerId, var toSeq: Long, val retry: Job)

/**
 * Local writes a [Quilter] holds back, joined into one [delta] that has no seq yet (#4452). [weight]
 * is at least what it encodes to as a frame. Mutated only under the owning [Quilter]'s lock.
 */
private class HeldDelta<S : Quilted<S>>(var delta: S, var weight: Long) {
    fun join(later: HeldDelta<S>) {
        delta = delta.piece(later.delta)
        weight += later.weight
    }
}

/** A [Seam.maxPayloadBytes] that was read: [bytes] is `null` for a seam that publishes none. */
private class PayloadLimit(val bytes: Int?)

/**
 * One peer's whole-state send slot in [Quilter]: present while its sender coroutine ([job]) is
 * shipping that peer a whole state. [dirty] records that another send was asked for during this
 * one. [plainOwed] says the next send is a [QuiltMessage.FullState]; it stays `false` only while
 * every send asked for since the last was a [QuiltMessage.StateReply]. Mutated only under the owning
 * [Quilter]'s lock.
 */
private class FullStateSlot(val job: Job, var plainOwed: Boolean) {
    var dirty: Boolean = false
}

/** What a [Quilter] sends only the newest of: two messages under equal keys replace each other. */
private sealed interface NewestKey {
    data object Delivered : NewestKey

    /** Acks to [to] of the deltas [author] wrote, which another peer may have passed on. */
    data class Ack(val to: PeerId, val author: ReplicaId) : NewestKey
}

/**
 * One [NewestKey]'s send slot in [Quilter]: present while [job] is sending. [owed] is the message to
 * send next, or `null` when nothing was asked for since the last was taken. Mutated only under the
 * owning [Quilter]'s lock.
 */
private class NewestSlot(val job: Job, var owed: QuiltMessage?)

/**
 * A [Quilter]'s truth: its state and the views derived from it, which it publishes as one [View]
 * (#4128). Read and written only under the replicator's lock. Each setter notes a change, and
 * [snapshot] turns the changes since the last snapshot into one view with the next version.
 */
private class Truth<S>(initial: S) {
    private var changed = false

    /** [state] as last written, for a read that does not take the lock ([Quilter.current]). */
    private val latest = atomic(initial)

    val latestState: S get() = latest.value

    /** Compared by identity: every write replaces the state with what `piece` returned, and an equal copy publishes nothing wrong. */
    var state: S = initial
        set(value) {
            if (value !== field) {
                field = value
                latest.value = value
                changed = true
                encodedBytesAreCurrent = false
            }
        }

    /** What [state] encoded to when it was last encoded, `0` before that. See [Quilter.outweighsState]. */
    var encodedBytes: Int = 0
        private set

    /** Whether [encodedBytes] was measured, not estimated, on [state] as it is now. */
    var encodedBytesAreCurrent: Boolean = false
        private set

    /** Records that [state], as it is now, was encoded to a frame of [bytes]. */
    fun noteEncodedBytes(bytes: Int) {
        encodedBytes = bytes
        encodedBytesAreCurrent = true
    }

    /**
     * Records [bytes] for [state] as it is now from a digest's encoding, which is the state alone
     * without the message around it. That is short of a real frame by enough to matter beside
     * a small state, so it never replaces a measured size and never counts as one.
     */
    fun estimateEncodedBytes(bytes: Int) {
        if (!encodedBytesAreCurrent) encodedBytes = bytes
    }

    var delivered: VersionVector = VersionVector.EMPTY
        set(value) {
            if (value != field) {
                field = value
                changed = true
            }
        }

    var cut: CutFrontier = CutFrontier.EMPTY
        set(value) {
            if (value != field) {
                field = value
                changed = true
            }
        }

    var universalAck: Long = 0L
        set(value) {
            if (value != field) {
                field = value
                changed = true
            }
        }

    /** What [Quilter.peersAhead] publishes. */
    var peersAhead: Set<PeerId> = emptySet()
        set(value) {
            if (value != field) {
                field = value
                changed = true
            }
        }

    /** The version of the last snapshot taken. */
    var version: Long = 0L
        private set

    fun view(): View<S> = View(version, state, delivered, cut, universalAck, peersAhead)

    private var last: View<S> = view()

    /** The view with the next version when anything changed since the last snapshot, else that last one. */
    fun snapshot(): View<S> {
        if (changed) {
            changed = false
            version++
            last = view()
        }
        return last
    }
}

/**
 * Whether [scope] runs on a `kotlinx.coroutines.test` test dispatcher, read by class name as
 * `:kuilt-core`'s test-dispatcher guard does. Gates the publication oracle on, so every test built
 * on a test dispatcher checks it and production never pays for it.
 */
private fun runsOnATestDispatcher(scope: CoroutineScope): Boolean =
    scope.coroutineContext[ContinuationInterceptor]?.let { it::class.simpleName }?.contains("TestDispatcher") == true

/**
 * The oracle for #4128's ruling: a [View] replacing [old] under the max-register is the join of the
 * two, `old.state.piece(new.state) == new.state`. That holds because both are snapshots of one
 * lock-guarded state, which only ever grows by `piece`, so they lie on one chain, where the join is
 * the max. A failure means a snapshot came from somewhere else, or `S`'s `piece` is not a join.
 */
internal fun <S : Quilted<S>> checkPublishIsTheJoin(old: View<S>, new: View<S>) {
    if (!isTheJoin(old, new)) {
        throw AssertionError(
            "Quilter published version ${new.version} over ${old.version}, but the old state joined with the " +
                "new is not the new one: the published versions are not a chain (#4128).",
        )
    }
}

/** Whether [new] is the join of [old] and itself: the oracle's question, without the throw. */
internal fun <S : Quilted<S>> isTheJoin(old: View<S>, new: View<S>): Boolean = old.state.piece(new.state) == new.state

/** The seq to expect next of a forgotten author: as we [heard] it ourselves, and as a peer with an equal state has named it since. */
private class RememberedCursor(val heard: Long, val confirmed: Long?) {
    val next: Long get() = confirmed ?: heard
}

/** The seq after [seq], which a peer sent and which may be any number. */
private fun seqAfter(seq: Long): Long = if (seq == Long.MAX_VALUE) seq else seq + 1

/** The roots of a peer's whole state and of our own at one moment. */
private data class StatePair(val theirs: Long, val ours: Long)

/**
 * The one [QuiltMessage.FullStateRequest] a [Quilter] has in flight: the [peer] it asked, what that
 * peer's digest had [seen], and the [expiry] timer that clears it after [QuilterConfig.fullStateRequestTimeout]. Compared by identity,
 * so an expiry that fires after a newer request replaced this one clears nothing.
 */
private class OutstandingFullStateRequest(val peer: PeerId, val seen: VersionVector, val expiry: Job)

/**
 * An id for one [Quilter] of [peer] to write under, a new one at each call: the peer's own id, a `#`, and 14 random letters and digits.
 *
 * It is new so that a peer that restarts with nothing stored does not name its first writes as it named the first ones of its
 * last run. The merge takes two writes with one name for the same one, and drops both or counts one (#4821). The id of a peer
 * is often the same in each run. One that acts as a persona always has the same.
 *
 * It starts with the peer's id so that a log can be read, and so that two peers that write at once are ordered by their own
 * ids and not by chance. (Where one id is the start of the other, the character that follows is compared with the `#`.) The peer that wrote as an id is what stands before its last `#`. That is no proof, since a peer can
 * write under any id. A peer id of more than 128 bytes is cut there, because a [us.tractat.kuilt.crdt.JsonCrdt] takes no
 * replica id of more than 256. An app that has to match the two for sure sends the pair itself.
 *
 * Every id that has written stays in the data for good. A set, a counter or an [us.tractat.kuilt.crdt.Rga] keeps about the length
 * of the id for each start that wrote. An [us.tractat.kuilt.crdt.ORMap] keeps far more: for each key, one whole value for each
 * start that wrote it, where one id would have replaced its own last value. So where a peer starts often, or the data is a map,
 * store the state, restore it before the first write, and pass one id of your own. [ReplicaId] says when that is safe.
 */
@OptIn(ExperimentalUuidApi::class)
public fun freshReplicaId(peer: PeerId): ReplicaId {
    // The low 16 bits of the first half hold the fixed version number.
    val digits = Uuid.random().toULongs { high, low -> listOf(high shr 16, low) }
        .joinToString("") { (it % FRESH_ID_LIMIT).toString(FRESH_ID_RADIX).padStart(FRESH_ID_DIGITS, '0') }
    return ReplicaId("${peer.value.cutTo(FRESH_ID_PEER_BYTES)}#$digits")
}

/** As much of the front of this text as fits in [bytes] bytes of UTF-8, with no character cut in two. */
private fun String.cutTo(bytes: Int): String {
    if (length <= bytes && encodeToByteArray().size <= bytes) return this
    // Of the first [bytes] characters none that stays can lie beyond [bytes] bytes, so a long text is not encoded whole.
    val front = take(bytes).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
    val encoded = front.encodeToByteArray()
    var end = minOf(bytes, encoded.size)
    while (end in 1..<encoded.size && encoded[end].toInt() and 0xC0 == 0x80) end--
    return encoded.decodeToString(0, end)
}

private const val FRESH_ID_PEER_BYTES = 128
private const val FRESH_ID_RADIX = 36

/** The random digits taken from each half of a UUID. The two halves give 72 bits together. */
private const val FRESH_ID_DIGITS = 7
private const val FRESH_ID_LIMIT = 78_364_164_096UL // 36^7

/**
 * Convenience factory for [Quilter] that gives it a new [replica] id ([freshReplicaId]).
 *
 * Read the id from [Quilter.replica] wherever a write asks for one. Pass a [replica] of your own if the app stores the state
 * and restores it before it writes, or if something else has to know this peer's writes by its peer id, as a
 * [BoundedCounterTransferCoordinator] does.
 *
 * ```kotlin
 * val tally = Quilter(seam, PNCounter.ZERO, PNCounter.serializer(), scope)
 * tally.mutate { it.increment(tally.replica, 3L) }
 * ```
 *
 * @param seam the [us.tractat.kuilt.core.Seam] to replicate over.
 * @param initial the starting CRDT state (typically the zero/empty value).
 * @param valueSerializer the [KSerializer] for [S], the constructor's `stateSerializer`.
 * @param scope the [CoroutineScope] whose [Job] parents the replicator's owned child job.
 * @param replica this peer's [ReplicaId]; defaults to a new one, [freshReplicaId].
 *   **Prefer a new one for each `Quilter`.** Every new `Quilter` numbers its deltas from 1 again.
 *   A peer that still holds an earlier `Quilter`'s receive cursor for this id starts counting again
 *   when a new delta carries something it lacks, which costs at most a [QuiltMessage.Resend] round
 *   trip while the link loses nothing. If it does lose a delta, that one can wait for anti-entropy.
 *   So does every new delta at a peer whose build predates this (#3692), since it drops them as
 *   duplicates. The CRDT ids the state mints under follow the looser rule on [ReplicaId].
 * @param config replication behaviour tuning.
 * @param clock monotonic time source; defaults to [MonotonicMillis.System]. Under a
 *   `kotlinx.coroutines.test.TestDispatcher` construction throws while it is the default, so a test
 *   passes `MonotonicMillis { testScheduler.currentTime }`.
 * @param binaryFormat binary codec for the state in each frame; defaults to `Cbor { alwaysUseByteString = true }`. A
 *   [Cbor] of your own needs that setting too, or every [ByteArray] in the state costs up to twice its size.
 * @param deltaTargets selects the delta-target set (peers GC'd against) from full membership;
 *   defaults to the identity (full membership). A sparse-mesh `GossipSeam` supplies the ~k
 *   active neighbours — the partial-mesh GC scaling unlock (#654).
 * @param random RNG for anti-entropy peer selection; defaults to [kotlin.random.Random.Default].
 *   Under a `kotlinx.coroutines.test.TestDispatcher` construction throws while it is the default,
 *   so a test passes a seeded `Random(seed)`.
 *
 * @sample us.tractat.kuilt.quilter.sampleQuilterConvenience
 * @sample us.tractat.kuilt.quilter.sampleQuilterSparseDeltaTargets
 */
@Suppress("LongParameterList")
public fun <S : Quilted<S>> Quilter(
    seam: Seam,
    initial: S,
    valueSerializer: KSerializer<S>,
    scope: CoroutineScope,
    replica: ReplicaId = freshReplicaId(seam.selfId),
    config: QuilterConfig = QuilterConfig(),
    clock: MonotonicMillis = MonotonicMillis.System,
    binaryFormat: BinaryFormat = STATE_FORMAT,
    deltaTargets: (Set<PeerId>) -> Set<PeerId> = { it },
    random: Random = Random.Default,
): Quilter<S> = Quilter(
    replica = replica,
    seam = seam,
    initial = initial,
    stateSerializer = valueSerializer,
    scope = scope,
    config = config,
    clock = clock,
    binaryFormat = binaryFormat,
    deltaTargets = deltaTargets,
    random = random,
)

