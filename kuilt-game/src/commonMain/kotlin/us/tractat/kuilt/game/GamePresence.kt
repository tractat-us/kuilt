@file:OptIn(
    us.tractat.kuilt.quilter.QuilterInternalApi::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlin.ExperimentalStdlibApi::class,
    ExperimentalVersionOverloading::class,
)

package us.tractat.kuilt.game

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.checkNoRealTimeUnderTestDispatcher
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.crdt.EphemeralEntry
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.checkReplicationTimeUnderTestDispatcher
import us.tractat.kuilt.raft.NodeId
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.game.GamePresence")

/** Marker value stored under a replica's slot to declare "I am the host". */
private const val HOST_DECLARED = "host"

/** Marker value stored under a replica's slot to declare "I am present (a non-host participant)". */
private const val PRESENT_DECLARED = "present"

/** Marker value stored under a replica's slot to declare "I intend to spectate (non-voting learner)". */
private const val SPECTATE_DECLARED = "spectate"

/**
 * Marker value stored under a replica's slot to declare "I am voluntarily leaving".
 *
 * Published by a voter that calls [GameSession.leave] to signal a graceful departure to the
 * host. The host observes this via [vacaters] and immediately evicts the voter via
 * [RaftNode.changeMembership] without waiting the [HeartbeatConfig.reconnectWindow] — the
 * vacate signal is the explicit path; the dead-man's-switch timeout is the crash-only fallback.
 */
internal const val VACATE_DECLARED = "vacate"

/**
 * Prefix for the value stored under the host's slot when admission is closed.
 *
 * The full value is `"$ADMISSION_CLOSED_PREFIX<hex>"` — the final voter set serialized
 * as CBOR (a list of [NodeId] string values) and hex-encoded. The hex body is `[0-9a-f]`
 * only, so it can carry any [NodeId] content — including `','` or `':sc'` — without
 * colliding with the prefix or the [SPECTATORS_CLOSED_SUFFIX] framing.
 */
private const val ADMISSION_CLOSED_PREFIX = "admission-closed:"

/**
 * Suffix appended to the host's slot value when the spectator gallery is closed.
 *
 * Applied to whatever the current host slot holds (e.g. `"host"`, `"admission-closed:…"`)
 * to indicate that no further spectators will be admitted. The suffix is chosen to be
 * structurally distinct from all other marker values.
 */
private const val SPECTATORS_CLOSED_SUFFIX = ":sc"

/** No device's clock is right and earlier than this. */
private val START_OF_2020 = Instant.fromEpochSeconds(1_577_836_800)

/** Serializer for the admission-closed voter list — CBOR bytes, hex-encoded into the slot string. */
private val VOTER_LIST_SERIALIZER = ListSerializer(String.serializer())

/** Reads the voter list a peer wrote into its slot; throws when [hex] does not hold one. */
internal fun decodeVoterList(hex: String): List<String> =
    BoundedCbor(Cbor).decodeFromByteArray(VOTER_LIST_SERIALIZER, hex.hexToByteArray())

/**
 * Lobby presence over [seam], backed by an [EphemeralMap] replicated by [Quilter].
 *
 * Carries each peer's host-declaration flag so the game host entry point can fail
 * fast when a duplicate host is detected, and the host's admission-closed signal so
 * [gameJoin] can throw [RosterFullException] when the roster is already full.
 *
 * **A returning peer replaces its own old entry.** The others still hold what an earlier instance under the
 * same peer id declared, and the higher clock wins. So a declaration's clock is the wall clock in microseconds: a
 * new instance comes back above the old one with nothing stored (#4828). If the slot's clock is not behind the wall
 * clock, it is a random step above the slot's, up to a second.
 *
 * **If the device's wall clock was set back meanwhile, the old entry wins at first.** When it reaches this board, this
 * instance declares again, above it. Until then the others go by the old entry. It does so for the first four such
 * entries. A fifth would stay until this peer declares something new, and so does an entry that arrives after this peer has
 * left: then the others see it as still here until its heartbeats are missed.
 *
 * **Two instances can still write one clock with different values,** in the same microsecond, or, one time in a million,
 * when both meet one old entry on boards that are apart. Then each board keeps the one it met first, until one declares again.
 *
 * An older build counts from 1 instead, and reads either clock the same way.
 *
 * **It takes back a vacate it did not declare**, every time (#3684).
 *
 * **Dedicated seam required.** Pass a [us.tractat.kuilt.core.MuxSeam] channel, not the
 * Raft seam — [Seam.incoming] is single-collection (ADR-034). Task 6 wires this to
 * the game host entry point.
 *
 * @param seam the [Seam] to replicate presence over.
 * @param scope the [CoroutineScope] whose [kotlinx.coroutines.Job] parents the
 *   replicator's owned child job. In tests, pass `backgroundScope` from
 *   [kotlinx.coroutines.test.TestScope] so the Quilter's infinite collectors cancel
 *   cleanly at test end.
 * @param expectVirtualTime suppress the [Quilter] TestDispatcher guard warning; set
 *   `true` in tests that run under [kotlinx.coroutines.test.UnconfinedTestDispatcher]. It does not
 *   excuse [clock] or [random]: see [random].
 * @param clock the monotonic time the presence [Quilter] times peer eviction and its
 *   stale-digest skip on. Production leaves the default, [MonotonicMillis.System]. Under a
 *   `TestDispatcher` construction throws while this is still the
 *   default, so a test must pass `MonotonicMillis { testScheduler.currentTime }`.
 * @param random the RNG the presence [Quilter] draws its anti-entropy peer from. Production
 *   leaves the default, [Random.Default]. Under a `TestDispatcher` construction throws
 *   while this is still the default, so a test must pass a seeded `Random(seed)`.
 * @param wallClock the time of day, for the count on each declaration: not [clock], which starts again with each
 *   run. It has to move from one run to the next, or an old entry stays. Production leaves the default, [Clock.System]. Under a
 *   `TestDispatcher` construction throws while this is still the default, so a test must pass one that reads virtual time, or stands still.
 */
public class GamePresence(
    seam: Seam,
    private val presenceScope: CoroutineScope,
    expectVirtualTime: Boolean = false,
    @IntroducedAt("0.7.9") clock: MonotonicMillis = MonotonicMillis.System,
    @IntroducedAt("0.7.9") random: Random = Random.Default,
    @IntroducedAt("0.8.0") private val wallClock: Clock = Clock.System,
) {
    init {
        checkReplicationTimeUnderTestDispatcher(
            scope = presenceScope,
            entryPoint = "GamePresence",
            clockParameter = "clock",
            clock = clock,
            randomParameter = "random",
            random = random,
        )
        checkWallClockUnderTestDispatcher(presenceScope, entryPoint = "GamePresence", parameter = "wallClock", wallClock)
    }

    private val quilter: Quilter<EphemeralMap<String>> = Quilter(
        seam = seam,
        initial = EphemeralMap.empty(),
        valueSerializer = EphemeralMap.serializer(String.serializer()),
        scope = presenceScope,
        // The board is read by peer id.
        replica = ReplicaId(seam.selfId.value),
        config = QuilterConfig(expectVirtualTime = expectVirtualTime),
        clock = clock,
        random = random,
    )

    /** The [ReplicaId] assigned to this peer by the underlying [Quilter]. */
    public val replica: ReplicaId get() = quilter.replica

    /**
     * The set of replicas that have announced themselves on this presence channel — every
     * replica that has called [declareHost] or [declarePresent], as observed in the converged
     * map.
     *
     * This is the convergence signal the game host entry point waits on: once it contains an
     * entry for every connected peer, the host has heard everyone's declaration and can check
     * for a duplicate host against a genuinely-exchanged view rather than a fixed time window.
     */
    public val announced: StateFlow<Set<ReplicaId>> =
        quilter.state
            .map { it.entries.keys }
            .stateIn(presenceScope, SharingStarted.Eagerly, quilter.state.value.entries.keys)

    /**
     * The final voter set once admission has closed on this presence channel, `null` until then.
     *
     * Driven by [declareAdmissionClosed] on the host side; observed by [gameJoin] to detect
     * roster-full rejections. The value is `null` while the admission loop is still running or
     * has not yet converged. It is not monotone. An eviction calls [declareAdmissionOpen], which
     * reverts it to `null` until the replacement is admitted and admission closes again, and the
     * host's own [declareVacate] overwrites the host slot and clears it.
     */
    public val admissionClosed: StateFlow<Set<NodeId>?> =
        quilter.state
            .map { map -> admissionClosedFrom(map) }
            .stateIn(presenceScope, SharingStarted.Eagerly, admissionClosedFrom(quilter.state.value))

    /**
     * `true` while the host's last word is that the spectator gallery is closed — either because
     * spectators are disabled or because [maxSpectators] has been reached.
     *
     * Driven by [declareSpectatorsClosed] on the host side; observed by [gameSpectate] to detect
     * and throw [SpectatorsClosedException]. `false` until then. Once `true` it survives admission
     * reopening and closing again, since [declareAdmissionOpen] and [declareAdmissionClosed] both
     * carry the mark forward (#3689). The host clears it when a place comes free (#4837), and its own
     * [declareVacate] does by overwriting the host slot.
     */
    public val spectatorsClosed: StateFlow<Boolean> =
        quilter.state
            .map { map -> spectatorsClosedFrom(map) }
            .stateIn(presenceScope, SharingStarted.Eagerly, spectatorsClosedFrom(quilter.state.value))

    /** Declare this peer as the game host. */
    public fun declareHost(): Unit = declare(HOST_DECLARED)

    /**
     * Declare this peer as a non-host participant ("present").
     *
     * Every peer that does *not* call [declareHost] should call this so the host's
     * convergence wait can observe contact with it — a connected peer that never announces
     * would otherwise hold the host's duplicate-host check open until its timeout elapses.
     */
    public fun declarePresent(): Unit = declare(PRESENT_DECLARED)

    /**
     * Declare this peer as a spectator (permanent non-voting learner).
     *
     * The host observes this declaration and either admits the replica as a learner-only
     * cluster member or rejects it if spectators are disabled or the cap is reached.
     * Call this instead of [declarePresent] from [gameSpectate].
     */
    public fun declareSpectate(): Unit = declare(SPECTATE_DECLARED)

    /**
     * Declare that this voter is voluntarily leaving the session.
     *
     * The host observes this via [vacaters] and immediately evicts the voter via
     * [RaftNode.changeMembership], without waiting the reconnect window. Call this from
     * [GameSession.leave] before closing the session so the seat is freed promptly.
     *
     * The vacate signal coexists with [PRESENT_DECLARED]: after calling this the replica's
     * slot holds [VACATE_DECLARED], overwriting [PRESENT_DECLARED]. The [Quilter] delivers
     * the delta to the host.
     */
    public fun declareVacate() {
        // The latch goes first: "I have left" is a local fact, and answerers read this rather than the board.
        left.value = true
        declare(VACATE_DECLARED)
    }

    private val left = atomic(false)

    /** What this instance has declared. Used only inside the Quilter's locked section, by [declareIf] and [answerOldEntry]. */
    private val own = OwnSlot(quilter.replica, Random(random.nextLong()))

    private val oldClockSaid = atomic(false)

    /**
     * `true` once this peer has called [declareVacate]. A local fact, never read off the board: the
     * board is replicated and any peer can write a vacate under another peer's slot, so a forged one
     * must not silence a healthy player.
     */
    internal fun hasLeft(): Boolean = left.value

    /**
     * Publishes the admission-closed signal on the host's presence slot, replacing
     * the `"host"` marker with an encoded form that carries the final voter set.
     *
     * Call this once the host's admission loop reaches `peerCount` and exits — both
     * in [ReturnPolicy.FullMembership] mode (synchronous path) and in
     * [ReturnPolicy.Quorum] mode (background loop). The signal converges to every
     * connected peer via the [Quilter] delta-exchange, where [gameJoin] observes it
     * via [admissionClosed].
     */
    public fun declareAdmissionClosed(voters: Set<NodeId>) {
        // Hex-encoded CBOR: the body is [0-9a-f] only, so it can carry any NodeId content —
        // commas, ':sc', anything — without colliding with the prefix/suffix framing. It does not
        // depend on the board, so it is encoded here rather than inside the locked section.
        val body = Cbor.encodeToByteArray(VOTER_LIST_SERIALIZER, voters.map { it.value }).toHexString()
        // The `:sc` read must share a critical section with the write, or a concurrent
        // declareSpectatorsClosed lands between them and this write retracts its signal (#2083).
        declareIf {
            ADMISSION_CLOSED_PREFIX + body + spectatorsMark()
        }
    }

    /**
     * Publishes the spectators-closed signal on the host's presence slot.
     *
     * Call this when spectators are disabled ([gameHost] `allowSpectators = false`) or when
     * [maxSpectators] has been reached. Appends [SPECTATORS_CLOSED_SUFFIX] to whatever this
     * instance last declared, so the signal coexists with [admissionClosed].
     *
     * No other host declaration retracts the signal: [declareAdmissionClosed] and
     * [declareAdmissionOpen] both carry it forward. The exceptions are [declareSpectatorsOpen] and the
     * host's own [declareVacate], which overwrites the whole slot.
     */
    public fun declareSpectatorsClosed() {
        declareIf { board ->
            val closed = (own.lastValue ?: HOST_DECLARED).removeSuffix(SPECTATORS_CLOSED_SUFFIX) + SPECTATORS_CLOSED_SUFFIX
            closed.takeUnless { own.says(board, it) }
        }
    }

    /** Takes [declareSpectatorsClosed] back once the gallery has a place again (#4837). Publishes nothing if it stands open. */
    internal fun declareSpectatorsOpen() {
        declareIf { own.lastValue?.takeIf { it.endsWith(SPECTATORS_CLOSED_SUFFIX) }?.removeSuffix(SPECTATORS_CLOSED_SUFFIX) }
    }

    /**
     * The converged set of replicas that have declared themselves as spectators.
     *
     * Returns replicas whose current slot value equals [SPECTATE_DECLARED]. Analogous to
     * [declaredHosts] but for the spectate path.
     */
    public fun spectators(): Set<ReplicaId> = spectatorsFrom(quilter.state.value)

    /**
     * [spectators] as it changes. [announced] does not stand in for it: a returning peer's slot is
     * already on the board, so its change to a spectator adds no replica and [announced] stays silent.
     */
    internal val spectating: Flow<Set<ReplicaId>> =
        quilter.state.map { board -> spectatorsFrom(board) }.distinctUntilChanged()

    /** The replicas that say they are here to play, as that changes. */
    internal val playing: Flow<Set<ReplicaId>> =
        quilter.state.map { board -> playersFrom(board) }.distinctUntilChanged()

    /** What [playing] says now. */
    internal fun players(): Set<ReplicaId> = playersFrom(quilter.state.value)

    /**
     * The converged set of replicas that have declared a voluntary departure via [declareVacate].
     *
     * The host observes this to trigger immediate eviction without waiting the reconnect window.
     * Returns replicas whose current slot value equals [VACATE_DECLARED].
     */
    public fun vacaters(): Set<ReplicaId> =
        quilter.state.value.entries
            .filterValues { entry -> entry.value == VACATE_DECLARED }
            .keys

    /**
     * [vacaters] as it changes, each with the count of his leave. [announced] does not stand in for it: a leave adds no
     * replica (#4843). The count tells a second leave from the first, also when he took the first one back so soon that
     * the collector never saw it.
     */
    internal val vacating: Flow<Map<ReplicaId, Long>> =
        quilter.state.map { board ->
            board.entries.filterValues { it.value == VACATE_DECLARED }.mapValues { (_, entry) -> entry.clock }
        }.distinctUntilChanged()

    /**
     * Whether [replica]'s slot says it wants no seat: it is leaving, or it has come back to watch. A
     * voter whose slot says either has given his seat up. Declaring present takes that back; declaring
     * a spectator does not (#3684).
     */
    internal fun wantsNoSeat(replica: ReplicaId): Boolean =
        slotOf(replica)?.value.let { it == VACATE_DECLARED || it == SPECTATE_DECLARED }

    /**
     * Re-opens admission by reverting the host's slot to [HOST_DECLARED], keeping
     * [SPECTATORS_CLOSED_SUFFIX] if this instance has published it.
     *
     * Called by the host after evicting a voter so that new [gameJoin] callers see
     * [admissionClosed] == `null` again and wait for the next admission rather than
     * immediately throwing [RosterFullException].
     *
     * Reopening admission must not reopen the spectator gallery (#3689). The spectator manager
     * publishes the mark once and exits, so a reopen that dropped it would leave every later
     * [gameSpectate] waiting out its backstop instead of being refused. The mark is read
     * inside the same critical section as the write, as [declareAdmissionClosed] does.
     *
     * This is safe to call multiple times — it publishes nothing if this instance has already
     * written that value and it still stands.
     */
    public fun declareAdmissionOpen() {
        declareIf { board ->
            val open = HOST_DECLARED + spectatorsMark()
            open.takeUnless { own.says(board, it) }
        }
    }

    /**
     * The spectators-closed mark if this instance has published it, else nothing. Read inside [declareIf] only. It comes
     * from this instance's own last entry and not from the board, where an earlier instance's mark may still stand.
     */
    private fun spectatorsMark(): String =
        if (own.lastValue?.endsWith(SPECTATORS_CLOSED_SUFFIX) == true) SPECTATORS_CLOSED_SUFFIX else ""

    /** Publish [value] under this peer's slot at the next clock. */
    private fun declare(value: String): Unit = declareIf { value }

    /**
     * The one path that writes this peer's presence slot: read the board, decide what to publish,
     * publish it — as a single atomic step.
     *
     * [next] receives the current board and returns the value to publish, or `null` to publish
     * nothing. It runs inside [Quilter.mutateOrSkip], so the board it sees is the board its patch
     * lands on: no other declaration can slip between the decision and the write.
     *
     * **Both halves have to be in here, and both for the same reason (#2083).** The board is an
     * [EphemeralMap], whose join keeps the higher clock and, at an equal clock for one replica,
     * keeps the entry already applied. Reading the clock outside the write therefore drops a
     * declaration outright — two callers read `c`, both publish at `c + 1`, and only one survives.
     * Reading the *value* outside is the same defect one layer up: [declareSpectatorsClosed] and
     * [declareAdmissionClosed] both run on the host, from independent coroutines, and both derive
     * what they publish from what was declared before — so a stale read makes the loser overwrite a
     * signal that is documented never to be retracted. Guarding only the write leaves that intact.
     *
     * [next] runs in the Quilter's locked section, so it must stay pure and cheap: derive the
     * value from [board] and this peer's own state, and do any encoding before the call. The wall
     * clock is the app's, so it is read before the lock is taken: one that waits for a lock of its own holds up nobody
     * else. A reading that is old by the time of the write does no harm, since the count goes above the slot's anyway.
     *
     * A `null` decision publishes nothing at all — [Quilter.mutateOrSkip] returns without touching
     * the board or the wire, and the refusal decision itself stays inside the critical section. The
     * decision has to be in there: [declareAdmissionOpen] must leave admission open *when it
     * returns*, so a fast-refuse ahead of the lock could refuse against a board that has already
     * moved on. Until #2090 the refusal was expressed as an identity patch — the board's bottom
     * element, which every `piece` returns unchanged — holding the same guarantee at the cost of
     * one empty delta frame per refusal; `mutateOrSkip` keeps the guarantee and drops the frame.
     */
    private fun declareIf(next: (EphemeralMap<String>) -> String?) {
        val now = now()
        quilter.mutateOrSkip { board -> own.declare(board, now) { next(board) } }
    }

    /**
     * Declares again what this instance last declared, if this peer's slot holds what it did not say. [OwnSlot.answer] has the rule.
     *
     * [left] is read inside the locked section, and [declareVacate] sets it before it takes that section, so a leave
     * on its way always lands after this and stands. An instance that has left answers nothing, so one vacate draws at most one
     * answer from each instance that is still here. That includes an earlier instance that never left, so a second instance's
     * leave does not free the seat while the first is still connected.
     */
    private fun answerOldEntry() {
        val now = now()
        quilter.mutateOrSkip { board -> if (left.value) null else own.answer(board, now) }
    }

    /** The wall clock in microseconds, which is what a count is made of. */
    private fun now(): Long {
        val now = wallClock.now()
        if (now < START_OF_2020 && oldClockSaid.compareAndSet(expect = false, update = true)) {
            logger.warn {
                "presence.wall-clock-not-set replica=${quilter.replica.value} now=$now: if this clock does not move from one run to the " +
                    "next, a player that restarts is still seen as what the run before said"
            }
        }
        return now.epochSeconds * 1_000_000 + now.nanosecondsOfSecond / 1_000
    }

    /**
     * This peer's own presence slot — the value it last declared and the clock that
     * declaration was published at — or `null` if it has never declared. An earlier instance's entry can stand
     * here too, until this one replaces it.
     *
     * Test observability only. The two properties module tests need are exactly the two the
     * public [StateFlow]s cannot give them: the raw [EphemeralEntry.clock] (which, while
     * the wall clock stands still, goes up by one random step for each declaration, so a sum that is too low *is* a lost update), and a slot read
     * that does not go through a `stateIn` collector — under a virtual-time dispatcher those
     * collectors have not run, so [admissionClosed] / [spectatorsClosed] still hold their
     * construction-time seed (#2083).
     */
    internal fun selfSlot(): EphemeralEntry<String>? = slotOf(quilter.replica)

    /** [selfSlot] for any [replica]: what this peer's board says about it. */
    internal fun slotOf(replica: ReplicaId): EphemeralEntry<String>? = quilter.state.value.entries[replica]

    /**
     * The converged set of replicas that have declared themselves host.
     *
     * Returns the live (non-null-valued) entries — entries are not TTL-filtered here
     * because presence uses only [EphemeralMap.entries] directly (no receive-time
     * tracking). In this context TTL expiry is not required; the set reflects all
     * replicas that have called [declareHost] during this session.
     */
    public fun declaredHosts(): Set<ReplicaId> =
        quilter.state.value.entries
            .filterValues { entry -> entry.value == HOST_DECLARED }
            .keys

    private fun admissionClosedFrom(map: EphemeralMap<String>): Set<NodeId>? =
        map.entries.values
            .firstOrNull { entry -> entry.value?.startsWith(ADMISSION_CLOSED_PREFIX) == true }
            ?.value
            ?.removeSuffix(SPECTATORS_CLOSED_SUFFIX)
            ?.removePrefix(ADMISSION_CLOSED_PREFIX)
            ?.let { hex -> decodeVoterList(hex) }
            ?.map { NodeId(it) }
            ?.toSet()

    private fun playersFrom(map: EphemeralMap<String>): Set<ReplicaId> =
        map.entries.filterValues { entry -> entry.value == PRESENT_DECLARED }.keys

    private fun spectatorsFrom(map: EphemeralMap<String>): Set<ReplicaId> =
        map.entries.filterValues { entry -> entry.value == SPECTATE_DECLARED }.keys

    private fun spectatorsClosedFrom(map: EphemeralMap<String>): Boolean =
        map.entries.values.any { entry -> entry.value?.endsWith(SPECTATORS_CLOSED_SUFFIX) == true }

    // Last in the class body: the pump reads [left], [own] and the like, and may run before this returns.
    init {
        quilter.state.pumpIn(
            scope = presenceScope,
            onFailure = { failure, cause ->
                // A closed Quilter refuses the write, so this is routine as the session ends.
                logger.debug { "presence.answer-old-entry.failed replica=${quilter.replica.value} half=$failure: $cause" }
                PumpVerdict.CONTINUE
            },
            name = "game-presence-answer-old-entry[${quilter.replica.value}]",
        ) { answerOldEntry() }
    }
}

/**
 * Throws when [scope] is under a `TestDispatcher` and [wallClock] is still the real one, as
 * [checkReplicationTimeUnderTestDispatcher] does for the monotonic clock. Two runs a virtual minute apart can share a
 * real microsecond, and then neither replaces the other.
 */
internal fun checkWallClockUnderTestDispatcher(scope: CoroutineScope, entryPoint: String, parameter: String, wallClock: Clock) {
    checkNoRealTimeUnderTestDispatcher(
        scope = scope,
        typeName = entryPoint,
        realTimeSources = listOfNotNull(
            (
                "`$parameter` is Clock.System, which reads real time, so whether a restarted peer replaces its old " +
                    "presence follows the machine's speed: pass a `Clock` that reads virtual time as `$parameter`."
                ).takeIf { wallClock === Clock.System },
        ),
    )
}

/** This wall-clock reader as the [Clock] that [GamePresence] takes. */
internal fun (() -> Instant).asClock(): Clock = object : Clock {
    override fun now(): Instant = this@asClock()
}
