@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalVersionOverloading::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.KSerializer
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuiltMessage
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import kotlin.random.Random

/**
 * Creates a [Quilter] over [Room.channel]`(id)` in one call.
 *
 * This is a thin convenience wrapper that eliminates the three-step wiring pattern:
 * ```kotlin
 * // Before:
 * Quilter(
 *     replica = ReplicaId(room.selfId.value),
 *     seam = room.channel(channelId),
 *     initial = initial,
 *     messageSerializer = QuiltMessage.serializer(stateSerializer),
 *     scope = scope,
 *     config = config,
 *     clock = clock,
 *     random = random,
 * )
 *
 * // After:
 * RoomReplicator(room, channelId, initial, stateSerializer, scope, config, clock, random)
 * ```
 *
 * The admit-gating guarantee of [Room.channel] is preserved unchanged — the
 * underlying [us.tractat.kuilt.core.Seam] only surfaces admitted peers, so this
 * replicator will never send state to unadmitted peers.
 *
 * @param room the [Room] whose [Room.channel] provides the admit-gated [us.tractat.kuilt.core.Seam].
 * @param id channel identifier passed to [Room.channel]. Same id on both sides of a
 *   2-peer room maps to the same logical channel.
 * @param initial the starting state (typically the CRDT's zero / empty value).
 * @param stateSerializer a [KSerializer] for [S]. The wrapper derives the
 *   [QuiltMessage] envelope serializer internally.
 * @param scope the [CoroutineScope] for background replication coroutines. In tests pass
 *   `backgroundScope` from [kotlinx.coroutines.test.TestScope].
 * @param config optional tuning; defaults to [QuilterConfig] production defaults.
 * @param clock the monotonic time the [Quilter] times peer eviction, the dominated-digest
 *   backstop and its stale-digest skip on. Never pass a wall clock. Production leaves the default,
 *   [MonotonicMillis.System]; a test on virtual time passes
 *   `MonotonicMillis { testScheduler.currentTime }`, or those decisions are made on wall time while
 *   everything else runs on the virtual clock.
 * @param random the RNG the [Quilter] draws its anti-entropy peer from. Production leaves the
 *   default, [Random.Default]; a test passes a seeded instance so the draw repeats.
 *   Under a `TestDispatcher` the [Quilter] throws at construction unless a test injects
 *   both this, seeded, and [clock], on virtual time.
 *
 * @return a fully wired [Quilter]`<S>` whose [Quilter.replica] is derived
 *   from [Room.selfId].
 */
public fun <S : Quilted<S>> RoomReplicator(
    room: Room,
    id: String,
    initial: S,
    stateSerializer: KSerializer<S>,
    scope: CoroutineScope,
    config: QuilterConfig = QuilterConfig(),
    @IntroducedAt("0.7.9") clock: MonotonicMillis = MonotonicMillis.System,
    @IntroducedAt("0.7.9") random: Random = Random.Default,
): Quilter<S> = Quilter(
    replica = ReplicaId(room.selfId.value),
    seam = room.channel(id),
    initial = initial,
    messageSerializer = QuiltMessage.serializer(stateSerializer),
    scope = scope,
    config = config,
    clock = clock,
    random = random,
)
