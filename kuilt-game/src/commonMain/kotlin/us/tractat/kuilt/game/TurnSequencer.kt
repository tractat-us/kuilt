@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.RaftNode

/**
 * `alwaysUseByteString`, or a `ByteArray` in an action would be a list of numbers, at up to twice the size. Nothing else in an
 * action is written another way because of it. Stored logs hold these bytes, so it cannot change once released.
 */
private val DEFAULT_FORMAT: BinaryFormat = Cbor { alwaysUseByteString = true }

/**
 * A game-developer-friendly facade over [RaftNode].
 *
 * Hides most Raft machinery — terms, log entries, election no-ops — and exposes only the concepts a
 * turn-based game needs:
 *
 * - **[propose]** — submit a typed action; suspends until a quorum commits it
 *   and returns the [IndexedAction] with the assigned position in the log.
 * - **[events]** — a [Flow] of [TurnEvent]s in order, on every node (leader and followers alike):
 *   committed actions decoded from Raft's opaque bytes ([TurnEvent.Committed]) and, when log
 *   compaction is enabled, snapshot installs ([TurnEvent.Reset]).
 * - **[eventsFrom]** — the same stream, but replaying the log from an index first: how a restarted
 *   node rebuilds its game.
 *
 * The one Raft concept that necessarily surfaces is the snapshot install, as [TurnEvent.Reset] —
 * a consumer that enables compaction must reset its state machine, so the event cannot be hidden.
 * Terms, log indices as raw entries, and the §5.4.2 no-op stay invisible.
 *
 * ```kotlin
 * val sequencer = TurnSequencer(node, Move.serializer())
 * val table = ClientSessionTable()
 *
 * // On every node — drive the state machine off the turn-event stream:
 * scope.launch {
 *     sequencer.events.collect { event ->
 *         when (event) {
 *             is TurnEvent.Committed -> {
 *                 val (index, move, key) = event.indexed
 *                 if (table.shouldApply(key)) applyMove(index, move) // exactly-once
 *             }
 *             is TurnEvent.Reset -> resetStateMachine(event.snapshot)
 *         }
 *     }
 * }
 *
 * // On any node — propose the local player's move (forwarded to the leader if needed):
 * val indexed = sequencer.propose(Move(player = 0, card = 3))
 * println("Move committed at index ${indexed.index}")
 *
 * // A durable client replays the same requestId after a crash to get cross-crash exactly-once:
 * sequencer.propose(Move(player = 0, card = 3), requestId = nextSerial)
 * ```
 *
 * @param node The backing [RaftNode]. Lifetime is owned by the caller; this
 *   facade does not close [node] when done.
 * @param serializer The [KSerializer] used to encode actions to bytes for
 *   Raft replication and to decode committed bytes back to [A].
 * @param format The [BinaryFormat] used to encode and decode actions. This
 *   becomes the single source of truth for the wire encoding of every log
 *   entry, so any replay layer (e.g. snapshot / log scan) must use the same
 *   [format] instance to produce byte-identical payloads. Defaults to
 *   `Cbor { alwaysUseByteString = true }`, so a [ByteArray] in an action costs its
 *   own size. Give a [Cbor] of your own the same setting: without it such an array
 *   costs up to twice that, and neither of the two reads what the other wrote.
 *   Every node needs the same settings, and so does a log that is already stored:
 *   [events] fails at an entry it cannot read. A [Cbor] given here reads behind
 *   [BoundedCbor], which refuses an entry whose claimed lengths its bytes cannot hold.
 *
 * **Note:** [A] is invariant because it appears in both input position
 * (`propose(action: A)`) and output position ([events]). Only [IndexedAction] and [TurnEvent]
 * are covariant (`out A`) since they are pure output carriers.
 */
public class TurnSequencer<A>(
    private val node: RaftNode,
    private val serializer: KSerializer<A>,
    format: BinaryFormat = DEFAULT_FORMAT,
) {
    private val format: BinaryFormat = if (format is Cbor) BoundedCbor(format) else format

    /** See [RaftNode.needsUpdate]. [events] goes quiet while it is `true`. */
    internal val needsUpdate: StateFlow<Boolean> get() = node.needsUpdate

    /**
     * A hot [Flow] of [TurnEvent]s in index order, emitted on every node in the cluster.
     *
     * Each [Committed.Entry] surfaces as [TurnEvent.Committed] carrying the decoded action, its log
     * index, and the proposer-stamped [IndexedAction.dedupKey] (always present — fold it through a
     * [us.tractat.kuilt.raft.ClientSessionTable] for exactly-once). Each [Committed.Install] surfaces
     * as [TurnEvent.Reset] carrying the raft [us.tractat.kuilt.raft.Snapshot] directly. Both event
     * kinds share this one stream so a reset always arrives in order relative to the entries
     * around it.
     *
     * **Raft bookkeeping is dropped, not translated.** A [Committed.Internal] marker (the §5.4.2
     * election no-op, a §6 config entry) has no counterpart in a turn stream, so it never appears
     * here — this stream's indices are the game's turns, not raft's commit positions. A consumer
     * that needs an applied index comparable to [us.tractat.kuilt.raft.RaftNode.readIndex] must fold
     * [RaftNode.committed] itself, where those markers do surface (#1718).
     *
     * **Replay=0.** Late collectors miss events emitted before they subscribed. Collect [eventsFrom]
     * to replay the log first.
     *
     * **Multicast semantics.** The backing [RaftNode.committed] on a real node is a
     * `MutableSharedFlow`, so multiple collectors share one upstream subscription. Do NOT wrap this
     * property in `shareIn` — doing so would add an unnecessary extra layer of buffering and change
     * cancellation behaviour. If `FakeRaftNode` is used in tests, note that its `committed` is backed
     * by a `Channel.receiveAsFlow()` (single-collection), so two concurrent collectors of this flow
     * against a fake node will race for events rather than both receiving every event.
     */
    public val events: Flow<TurnEvent<A>> = turnsOf(node.committed)

    /**
     * A cold [Flow] that replays the turns already committed from [fromIndex] (inclusive), then carries
     * on with the live ones, with no gap and no duplicate where the two meet.
     *
     * Use it to rebuild a game from the log: [events] sees only what commits after it is collected.
     * Every turn arrives exactly as [events] delivers it, decoded, at its raft log index, with its
     * [IndexedAction.dedupKey]. Each collection replays on its own.
     *
     * **A [fromIndex] at or below the compaction floor starts with a [TurnEvent.Reset].** The log no
     * longer holds those turns, so the snapshot that replaced them comes first: reset to it, then apply
     * the turns above [us.tractat.kuilt.raft.Snapshot.throughIndex], which follow in order. The reset
     * comes even if [fromIndex] is above `1` and the consumer already holds some of what it covers. A
     * [fromIndex] above the floor starts with its first turn and no reset. As on [events], a reset can
     * also arrive later, when raft installs a snapshot on a node that fell behind.
     *
     * To resume a state machine that has applied up to index `i`, pass `i + 1`. Raft's own entries hold
     * an index and are dropped here as they are from [events], so the first turn may sit above
     * [fromIndex], and turn indices are not contiguous.
     *
     * If the node is already closed the flow completes without emitting.
     *
     * @param fromIndex the first log index to replay, 1-based. `0` or `1` replays the whole log.
     * @see RaftNode.committedFrom
     * @sample us.tractat.kuilt.game.sampleRestoreFromLog
     */
    public fun eventsFrom(fromIndex: Long): Flow<TurnEvent<A>> = turnsOf(node.committedFrom(fromIndex))

    /**
     * Proposes [action] for replication and suspends until a quorum commits it, drawing the next
     * per-node monotonic serial as the dedup [requestId].
     *
     * Callable from any node: the leader appends directly; a follower or candidate
     * forwards the proposal to the current leader and awaits commit there. Suspends
     * cancellably if no leader is known yet.
     *
     * Wrap it in a time limit of your own: a lost link or a crashed leader can lose the answer, and the
     * call then never returns. [us.tractat.kuilt.raft.RaftNode.propose] has the details.
     *
     * Returns the [IndexedAction] carrying [action], its assigned log index, and the stamped
     * [IndexedAction.dedupKey]. The returned object re-wraps the caller's [action] directly rather
     * than decoding the committed bytes — this avoids a redundant serialization round-trip since the
     * action is already in hand.
     *
     * Use the [propose] (action, requestId) overload instead when the caller is a **durable** client
     * that needs cross-crash exactly-once (replay the same `requestId` on a post-crash retry).
     *
     * @throws [us.tractat.kuilt.raft.AutoSerialRefusedException] if the backing node has a
     *   [us.tractat.kuilt.raft.ClientIdentity.Durable] id, which refuses this form.
     * @throws [LeadershipLostException] if a forwarded proposal is rejected because
     *   the leader stepped down mid-flight. The caller may retry.
     */
    public suspend fun propose(action: A): IndexedAction<A> {
        val entry = node.propose(encode(action))
        // Re-wrap the caller's action object (avoids a redundant decode round-trip).
        return IndexedAction(entry.index, action, checkNotNull(entry.dedupKey) { MISSING_KEY })
    }

    /**
     * Proposes [action] with a caller-pinned [requestId] (Raft §8 client serial) under the backing
     * [RaftNode]'s `clientId`, then suspends until a quorum commits it (same semantics as [propose]).
     *
     * This is the exactly-once propose path for a **durable** client: replay the *same* [requestId]
     * on a post-crash retry and the consumer's [us.tractat.kuilt.raft.ClientSessionTable] skips the
     * serial it has already applied. The client supplies its stable identity at bootstrap
     * (`gameNode`/`gameHost`/`gameJoin`/`gameSpectate`'s `identity` parameter); [requestId] must be a
     * per-client monotonic serial the caller owns — do not pass a log index or a random value — and is
     * committed as that identity's `issuedThrough` before this call.
     * A retry must resend the **same** [action], which must encode to the same bytes; a
     * [requestId] names one action and is never reused for another.
     *
     * @throws [LeadershipLostException] if a forwarded proposal is rejected because the leader
     *   stepped down mid-flight. The caller may retry with the same [requestId].
     * @throws [us.tractat.kuilt.raft.RequestIdConflictException] if the leader still holds a
     *   committed result for [requestId] and [action] encodes differently. Nothing was appended; do
     *   not retry under the same [requestId].
     */
    public suspend fun propose(action: A, requestId: Long): IndexedAction<A> {
        val entry = node.propose(encode(action), requestId)
        return IndexedAction(entry.index, action, checkNotNull(entry.dedupKey) { MISSING_KEY })
    }

    /** The one decoding of raft's stream, so [events] and [eventsFrom] cannot come to differ. */
    private fun turnsOf(source: Flow<Committed>): Flow<TurnEvent<A>> = source.mapNotNull { committed ->
        when (committed) {
            is Committed.Internal -> null
            is Committed.Entry -> {
                val entry = committed.entry
                TurnEvent.Committed(
                    IndexedAction(
                        index = entry.index,
                        action = decode(entry.command),
                        dedupKey = checkNotNull(entry.dedupKey) {
                            "committed application entry at index ${entry.index} carries no dedupKey — " +
                                "every entry from a current engine is stamped; a null key is vestigial " +
                                "legacy data this facade does not support"
                        },
                    ),
                )
            }
            is Committed.Install -> TurnEvent.Reset(committed.snapshot)
        }
    }

    private fun encode(action: A): ByteArray = format.encodeToByteArray(serializer, action)

    private fun decode(bytes: ByteArray): A = format.decodeFromByteArray(serializer, bytes)

    private companion object {
        private const val MISSING_KEY =
            "propose returned a committed entry with no dedupKey — a current engine always stamps one"
    }
}
