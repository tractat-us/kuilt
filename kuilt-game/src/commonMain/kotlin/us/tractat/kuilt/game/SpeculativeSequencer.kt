package us.tractat.kuilt.game

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import us.tractat.kuilt.raft.ClientSessionTable
import us.tractat.kuilt.raft.DedupKey
import us.tractat.kuilt.raft.Snapshot

private val logger = KotlinLogging.logger("us.tractat.kuilt.game.SpeculativeSequencer")

/**
 * A wrapper over [TurnSequencer] that applies local actions optimistically before
 * their committed index arrives, then rolls back and replays if the committed order
 * differs from what was predicted.
 *
 * ## Mechanism
 *
 * On [propose]:
 * 1. The action is applied to [speculativeState]. If [SpeculativeGame.apply] rejects it, the
 *    exception reaches the caller and nothing else happens: no pending entry, no proposal.
 * 2. Only then is the action appended to a **pending-input buffer**.
 * 3. The underlying [TurnSequencer.propose] is called and suspends until a quorum commits.
 * 4. If propose throws (e.g. [us.tractat.kuilt.raft.LeadershipLostException], or this call's own
 *    cancellation), that call withdraws its entry and [speculativeState] is rebuilt from the
 *    authoritative snapshot plus whatever is still pending.
 *
 * On each [TurnEvent.Committed] emission received by the background collector:
 * - **Duplicate key** (same [DedupKey] as a previously applied entry): the authoritative snapshot
 *   does not move, since the [ClientSessionTable] gate prevents a double-apply. A pending entry of
 *   equal value is discarded as its stale twin. The confirmed count still advances.
 * - **Match** (the committed action equals a pending one, first-apply): the oldest such entry is
 *   discarded and the authoritative snapshot advances. If that entry was the oldest of all, the
 *   prediction was right and no replay is needed; otherwise the order differed, and the remaining
 *   pending inputs are replayed on top.
 * - **No match** (a foreign peer's action, or one whose proposer already gave up on it, first-apply):
 *   the authoritative snapshot advances and all pending inputs are replayed on top.
 *
 * The authoritative snapshot is always the fold of the committed log, whatever the buffer holds, so a
 * mistake in matching never reaches it. The buffer only decides what is predicted on top, and
 * [speculativeState] always equals that fold with the buffer applied after it. That prediction can
 * stay wrong: an entry nothing retires keeps being applied for as long as it is there. The two known
 * ways in are an action whose equality does not survive the codec (#3065) and a retry answered from
 * the leader's cache (#3064).
 *
 * ## A log that this app is too old to read
 *
 * While [us.tractat.kuilt.raft.RaftNode.needsUpdate] is `true` no commit arrives, so nothing would confirm or refute a pending action. The
 * prediction ends then: the buffer is emptied, and [speculativeState] is the committed state as far as this app can read it.
 * An action of its own that the others did commit is missing from it until the app is updated.
 *
 * ## A rejected action leaves the state unchanged
 *
 * A move can be legal when proposed and illegal by the time it is replayed, because another player's
 * move landed first. So when [SpeculativeGame.apply] throws an [Exception] anywhere but step 1 above,
 * the action is treated as having no effect on that state:
 * - **In a replay**, it is skipped for that replay and **stays pending**. Its own commit or failure
 *   still retires it, and a later base may make it legal again.
 * - **On a committed action**, the authoritative snapshot does not move and a warning is logged. Every
 *   replica folds the same log with the same pure `apply`, so every replica refuses the same action
 *   at the same position and they stay identical. [propose] still returns normally for such an
 *   action: it did commit.
 *
 * Rejecting this way is what keeps the collector alive: an exception escaping it would freeze
 * [speculativeState] for good, and on Kotlin/Native would abort the process. It covers an [Exception]
 * from [SpeculativeGame.apply] and nothing else, so these still end the collector: an [Error] from
 * `apply`, a throw from [SpeculativeGame.snapshot] or [SpeculativeGame.restore], a commit that will
 * not decode, and a failed [SpeculativeGame.fromSnapshot]. The last is deliberate, since folding later
 * commits over a snapshot that was never installed would corrupt the state silently. What an
 * undecodable commit and a failed install should do instead is tracked by #3066.
 *
 * ## What "equal" has to mean for [A]
 *
 * A commit carries no token this sequencer could recognise as its own: the [DedupKey] is minted inside
 * the node during [TurnSequencer.propose], after the entry exists. So a commit is matched by value, with
 * `==`, and two consequences follow.
 * - **[A] needs value equality that survives the codec.** A commit arrives as a copy decoded from the
 *   log, never the instance that was proposed. With identity `equals`, or a `ByteArray` property in a
 *   data class, a local action never matches its own commit: it is applied once as a foreign action
 *   and again as a pending one, and stays pending. Use a data class of values. Lifting this
 *   requirement is tracked by #3065.
 * - **Equal actions are interchangeable.** A foreign action equal to a pending local one retires it.
 *   The state still converges, because the local action's own commit then applies as foreign, but
 *   between those two commits the prediction omits it. Likewise a failed propose whose entry a commit
 *   already claimed retires an equal entry instead, since that commit may really have been the other
 *   proposal's. Without that, the other entry would stay pending forever.
 *
 * ## Constraints
 *
 * - **Concurrent callers.** Optimistic apply, rollback, commit processing and snapshot reset
 *   share one lock. State-transition calls into [SpeculativeGame] run under that lock; the suspending
 *   [TurnSequencer.propose] call runs outside it.
 * - [SpeculativeGame.apply] must be **deterministic and pure** — replay correctness depends
 *   on it. See [SpeculativeGame] KDoc.
 * - **Log compaction rehydrates.** A snapshot install from Raft surfaces as a [TurnEvent.Reset] on
 *   the backing [TurnSequencer.events] stream; the pending buffer is discarded and the authoritative
 *   state is rebuilt via [SpeculativeGame.fromSnapshot] (which must be implemented for compaction-
 *   enabled sessions). See [SpeculativeGame] for the boundary note.
 * - **Single collector.** The [TurnSequencer.events] flow must not be collected elsewhere
 *   — the collector backing [speculativeState] is the single consumer of turn events.
 *
 * ## Usage
 *
 * ```kotlin
 * val speculative = SpeculativeSequencer(
 *     sequencer = TurnSequencer(node, Move.serializer()),
 *     game = myGame,          // SpeculativeGame<GameState, Move>
 *     initialState = state0,
 *     scope = viewModelScope, // or a scope tied to session lifetime
 * )
 *
 * // Observe for UI — always up to date with speculative state:
 * speculative.speculativeState.collect { render(it) }
 *
 * // Propose a local player's move (suspends until quorum confirms):
 * try {
 *     speculative.propose(myMove)
 * } catch (e: LeadershipLostException) { /* retry */ }
 *
 * // Durable propose with a caller-owned request ID for cross-crash exactly-once:
 * try {
 *     speculative.propose(myMove, requestId = nextSerial)
 * } catch (e: LeadershipLostException) { /* retry with same requestId */ }
 * ```
 *
 * @param sequencer The backing [TurnSequencer]. Lifetime is owned by the caller.
 * @param game The consumer-owned state machine. Must be pure and deterministic.
 * @param initialState The authoritative starting state (before any actions).
 * @param scope The [CoroutineScope] that owns the background committed-event collector.
 *   Cancel this scope to stop the collector.
 *
 * @sample us.tractat.kuilt.game.sampleSpeculativeSequencer
 */
public class SpeculativeSequencer<S, A>(
    private val sequencer: TurnSequencer<A>,
    private val game: SpeculativeGame<S, A>,
    initialState: S,
    scope: CoroutineScope,
) {
    // Guards the pending buffer, authoritative snapshot, dedup table and compound state updates.
    private val stateLock = reentrantLock()

    /** Pending inputs submitted locally but not yet confirmed by the committed log. */
    private val pendingBuffer = ArrayDeque<PendingEntry<A>>()

    /** The last confirmed authoritative state (snapshot after each confirmed commit). */
    private var authoritativeSnapshot: S = game.snapshot(initialState)

    /** Internal exactly-once dedup table: prevents double-apply of forwarded/retry duplicates. */
    private val dedupTable = ClientSessionTable()

    private val _confirmedCount = MutableStateFlow(0)

    /**
     * The number of committed events processed by the background collector.
     *
     * Exposed as a [StateFlow] so tests and consumers can suspend until a threshold is reached
     * without busy-waiting. Replaces the prior `while (cond) yield()` spin in [awaitConfirmedCount].
     */
    public val confirmedCount: StateFlow<Int> = _confirmedCount.asStateFlow()

    private val _speculativeState = MutableStateFlow(initialState)

    /**
     * The current speculative game state, including all locally proposed but not-yet-confirmed
     * actions on top of the last authoritative snapshot.
     *
     * Updated on every [propose] (optimistic apply) and on every committed event (confirm or
     * rollback + replay). Suitable for direct observation by a UI layer.
     */
    public val speculativeState: StateFlow<S> = _speculativeState.asStateFlow()

    /**
     * The number of locally proposed actions waiting for confirmation.
     *
     * Exposed as a diagnostic and for test assertions. A count of 0 means the speculative
     * state is fully authoritative — no pending inputs have been applied on top.
     */
    public val pendingCount: Int get() = stateLock.withLock { pendingBuffer.size }

    init {
        scope.launch {
            val untilTooOld = launch { sequencer.needsUpdate.filter { it }.collect { endPrediction() } }
            collectCommitted()
            untilTooOld.cancel()
        }
    }

    /**
     * Proposes [action] for Raft replication and returns after a quorum commits it.
     *
     * Applies [action] optimistically to [speculativeState] **before** suspending, so the
     * UI reflects the move immediately. If the underlying [TurnSequencer.propose] fails,
     * the speculative apply is rolled back — [speculativeState] reverts to the authoritative
     * snapshot plus any remaining pending inputs. If [SpeculativeGame.apply] rejects [action], its
     * exception is rethrown here and nothing is proposed.
     *
     * @throws [us.tractat.kuilt.raft.AutoSerialRefusedException] if the backing node has a
     *   [us.tractat.kuilt.raft.ClientIdentity.Durable] id, which refuses this form. The speculative
     *   apply is rolled back.
     * @throws [us.tractat.kuilt.raft.LeadershipLostException] if the leader steps down while
     *   awaiting commit. The action is removed from the pending buffer and speculative state
     *   is rolled back. The outcome of the underlying proposal is unknown — the caller must
     *   treat it as lost and retry with an idempotent action or deduplication key.
     */
    public suspend fun propose(action: A): IndexedAction<A> {
        val entry = applySpeculatively(action)
        return try {
            sequencer.propose(action)
        } catch (e: Throwable) {
            withdraw(entry)
            throw e
        }
    }

    /**
     * Proposes [action] with a caller-pinned [requestId] for cross-crash exactly-once, then
     * returns after a quorum commits it (same semantics as [propose]).
     *
     * Mirrors [TurnSequencer.propose]`(action, requestId)`: replay the *same* [requestId] on a
     * post-crash retry and the consumer's [ClientSessionTable] (and this sequencer's internal
     * table) will skip the duplicate. [requestId] must be a per-client monotonic serial the
     * caller owns — do not pass a log index or a random value. A retry must resend the **same**
     * [action], which must encode to the same bytes; a [requestId] names one action. If
     * [SpeculativeGame.apply] rejects [action], its exception is rethrown here and nothing is proposed.
     *
     * A retry of an attempt that did commit can be answered from the leader's cache with no new
     * commit, and nothing then retires its pending entry, so the prediction keeps the extra apply.
     * That is tracked by #3064.
     *
     * @throws [us.tractat.kuilt.raft.LeadershipLostException] if the leader steps down while
     *   awaiting commit. The speculative apply is rolled back. The caller may retry with the
     *   same [requestId].
     * @throws [us.tractat.kuilt.raft.RequestIdConflictException] if the leader still holds a
     *   committed result for [requestId] and [action] encodes differently. The speculative apply is
     *   rolled back; do not retry under the same [requestId].
     */
    public suspend fun propose(action: A, requestId: Long): IndexedAction<A> {
        val entry = applySpeculatively(action)
        return try {
            sequencer.propose(action, requestId)
        } catch (e: Throwable) {
            withdraw(entry)
            throw e
        }
    }

    // ── Private: speculative apply and rollback ───────────────────────────────

    private fun applySpeculatively(action: A): PendingEntry<A> = stateLock.withLock {
        val next = game.apply(_speculativeState.value, action)
        PendingEntry(action).also { entry ->
            pendingBuffer.addLast(entry)
            _speculativeState.value = next
        }
    }

    /**
     * Takes back the entry of a propose that failed. If a commit has already claimed it, that commit may
     * really have been an equal proposal's, so an equal entry goes instead; a removal by identity alone
     * would leave the other proposal's entry stuck.
     *
     * The bound this keeps, per value `v` under `==`, is
     * `pending(v) <= proposals of v whose commit or failure has not yet been delivered`. A proposal that
     * returned before its commit was delivered still counts, and the bound does not promise that the
     * buffer empties: nothing retires an entry whose equal commit never arrives (#3064, #3065).
     */
    private fun withdraw(entry: PendingEntry<A>): Unit = stateLock.withLock {
        val own = pendingBuffer.indexOf(entry)
        val slot = if (own >= 0) own else pendingBuffer.indexOfFirst { it.action == entry.action }
        if (slot >= 0) pendingBuffer.removeAt(slot)
        _speculativeState.value = replayPendingOnSnapshot()
    }

    // ── Private: committed-event collector ───────────────────────────────────

    private suspend fun collectCommitted() {
        sequencer.events.collect { event ->
            when (event) {
                is TurnEvent.Committed -> onCommit(event.indexed)
                is TurnEvent.Reset -> onReset(event.snapshot)
            }
        }
    }

    /** This app is too old for the log, so no commit would ever retire what is pending (#4572). */
    private fun endPrediction(): Unit = stateLock.withLock {
        pendingBuffer.clear()
        _speculativeState.value = replayPendingOnSnapshot()
    }

    /**
     * Rehydrates from a Raft snapshot install ([TurnEvent.Reset]).
     *
     * The pending-input buffer is invalidated — the install resets the committed log to a point the
     * buffer may pre-date — so it is **discarded**, and the authoritative state is rebuilt from the
     * snapshot's embedded bytes via [SpeculativeGame.fromSnapshot]. Speculative state then equals the
     * rehydrated snapshot (no pending remains); later commits fold on top.
     *
     * The internal [dedupTable] is left **untouched** (monotonic): clearing it would drop
     * high-water-marks for live clients and let a stale retry re-apply. The residual is the dedup
     * path's existing at-least-once floor — a straggler duplicate of a commit folded into the
     * snapshot but never seen by this lagging node can double-apply, because this node cannot recover
     * the marks embedded in the consumer's opaque snapshot envelope.
     */
    private fun onReset(snapshot: Snapshot): Unit = stateLock.withLock {
        pendingBuffer.clear()
        authoritativeSnapshot = game.snapshot(game.fromSnapshot(snapshot.state))
        _speculativeState.value = replayPendingOnSnapshot()
        _confirmedCount.value++
    }

    /**
     * Processes one committed action, gating **every** commit through the internal exactly-once
     * [dedupTable].
     *
     * Folding every key through [dedupTable] (not just the foreign path) is load-bearing: a
     * locally-proposed action confirmed via the pending buffer must still record its key, otherwise a
     * later forwarded/reconnect duplicate of that same key — which arrives with no matching pending
     * entry and so takes the foreign path — would slip through and **double-apply** to the
     * authoritative snapshot. A `false` result means the key was already applied: drop it. If a
     * duplicate also has an equal entry in the pending buffer (a retry under the same key of a
     * still-pending local proposal), discard that stale twin so the buffer doesn't leak and the
     * speculative state stays consistent.
     *
     * Distinct legitimate actions never collide here: the auto-serial [propose] draws a fresh serial
     * per call, so only an explicit same-`requestId` retry shares a key — exactly what dedup drops.
     *
     * The speculative state needs no replay in exactly two cases, because it already equals the fold:
     * a fresh commit that retired the oldest entry, and a duplicate that retired nothing. The rejection
     * is logged after the lock is released: a first stack trace can stall for seconds on Apple targets,
     * and every caller of [propose] would wait behind it.
     */
    private fun onCommit(indexed: IndexedAction<A>) {
        val rejection = stateLock.withLock {
            val fresh = dedupTable.shouldApply(indexed.dedupKey)
            val claimed = pendingBuffer.indexOfFirst { it.action == indexed.action }
            if (claimed >= 0) pendingBuffer.removeAt(claimed)
            val refused = if (fresh) advanceAuthoritative(indexed.action) else null
            val predictionHolds = if (fresh) claimed == 0 else claimed < 0
            if (!predictionHolds) _speculativeState.value = replayPendingOnSnapshot()
            _confirmedCount.value++
            refused
        }
        rejection?.let { e ->
            logger.warn(e) { "committed action at index ${indexed.index} was rejected by apply; state unchanged" }
        }
    }

    /**
     * Folds a committed action into the authoritative snapshot, returning the exception if
     * [SpeculativeGame.apply] rejected it. Caller holds [stateLock].
     */
    private fun advanceAuthoritative(committed: A): Exception? {
        val next = try {
            game.apply(authoritativeSnapshot, committed)
        } catch (rejection: Exception) {
            return rejection
        }
        authoritativeSnapshot = game.snapshot(next)
        return null
    }

    /**
     * Returns the state produced by replaying all pending inputs on top of the
     * current authoritative snapshot, skipping any that [SpeculativeGame.apply] rejects on this base.
     * Caller holds [stateLock].
     */
    private fun replayPendingOnSnapshot(): S =
        pendingBuffer.fold(game.restore(authoritativeSnapshot)) { state, entry ->
            try {
                game.apply(state, entry.action)
            } catch (rejection: Exception) {
                logger.debug { "pending action skipped by this replay: $rejection" }
                state
            }
        }

    // ── Test utilities ────────────────────────────────────────────────────────

    /**
     * Suspends until at least [count] committed events have been processed by the
     * background collector. Use in tests to synchronize assertions after pushing
     * commits via [FakeRaftNode.pushCommitted].
     *
     * Not part of the production API — exposed here for test ergonomics rather than
     * a separate test module to keep the surface minimal.
     */
    public suspend fun awaitConfirmedCount(count: Int) {
        confirmedCount.first { it >= count }
    }
}

/**
 * One local proposal's place in the pending buffer. Deliberately not a data class: two proposals of
 * equal actions are two entries, and identity is what lets a failed propose find its own.
 */
private class PendingEntry<A>(val action: A)
