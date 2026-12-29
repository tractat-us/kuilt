@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package us.tractat.kuilt.otel

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.plusOrNull
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.time.Clock
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("us.tractat.kuilt.otel.WarpCausalClock")

/**
 * Mints causal [Dot]s for spans and tracks the current happens-before frontier.
 *
 * Call [tick] once per span, in the order the spans are created: it allocates the
 * span's own [Dot] and records the frontier observed so far as that span's
 * predecessors. The frontier then collapses to the new dot, so the *next* span's
 * predecessors point back here — building the happens-before chain a
 * [SpanLink][inferCausalLinks] is later derived from.
 *
 * The clock is **span-scoped**: it advances on span events only. A predecessor dot
 * can still fail to resolve: an export whose writes failed or an evicted span leaves a dot no
 * span in the set holds, and [inferCausalLinks] skips it. Because [tick] collapses the
 * frontier, that also drops the path through the missing span to its own predecessors;
 * the lost edge is tracked by #3028.
 * Cross-signal causality (a log or metric happening-before a span) is future work.
 *
 * ## Recovery is mandatory, and enforced
 *
 * A restart that reset `seq` to 0 would re-mint dots already used by earlier spans
 * and silently corrupt causality. So a clock **mints and persists only after a [recover] read
 * has landed**. Until then [tick] answers [ClockTick.Unrecovered] and [persist] answers
 * [ClockPersist.Unrecovered], minting and writing nothing. [persist] after the spans of a batch
 * are durably exported. [tick] itself stays pure (non-suspending) so the lock stays tight;
 * persistence is the caller's explicit step.
 *
 * ## A refused read fails closed
 *
 * A [recover] whose read the store **refuses** (an exception, or a cancellation the store
 * minted from its own `withTimeout`) returns [ClockRecovery.Refused]. On a clock whose read had
 * not landed, the durable high-water mark exists but is unknown, so the clock keeps refusing to
 * mint a dot that may already be used or write a `seq` below the durable one (#3390). [observe]
 * and [frontier] still work. The next [recover] whose read lands arms the clock and keeps what it
 * observed meanwhile. A [WarpSpanExporter] retries that read on each export and clear and saves
 * unstamped spans until it lands: causal edges are lost, a dot is never re-minted. Those retries back
 * off as the exporter's own span read does (#3436): after `k` refused reads in a row the next
 * `2^k − 1` turns that would read the clock skip it, `k` capped at 6. [recover] always reads.
 *
 * A clock whose read has landed is never demoted by a refusal. This process is the only writer of
 * the clock's entry, and it has minted only above the `seq` it read, so its own `seq` is at least
 * the durable one. Demoting it would strand a dot already handed to a span whose turn has not
 * persisted yet.
 *
 * An **undecodable** entry is different: the bytes were read and cannot be decoded, so no later
 * read can do better. The clock starts fresh, under a new id, at `seq=0` or at the floor below, and the next
 * [persist] replaces the entry, so bad data never leaves it dead.
 *
 * ## The id it mints under
 *
 * A clock without a usable entry does not know how far the last one counted, and a peer may hold spans it
 * stamped. So it mints under a new id (#4769): the given `replica` value, a `~`, and 16 digits for the time it
 * began and a random number. The entry names that id, and a clock whose entry loads goes on under it. An entry that
 * was written for another `replica`, in a store that was copied, starts a new id too.
 *
 * ## The floor
 *
 * An entry that loads can still be behind the spans, in a store that was put back from a backup, say (#3407).
 * So a [WarpSpanExporter] whose read of the stored spans lands raises the clock's floor before the
 * turn mints anything, and a clock that has not read yet keeps the floor until its read lands. The
 * floor is the larger of two numbers: the highest own-replica dot that read found, a span's stamp or
 * a predecessor a span names, and the high-water mark the span bytes carry (#3435). Once this clock's
 * read has landed, every span write carries its `seq` as it stood when the bytes were encoded, so the
 * mark covers dots whose spans were since evicted past `maxSpans` or cleared; before then a write
 * carries only the own dots the exporter has seen. A merge raises the floor from the remote set,
 * and an export raises it from an explicit stamp of this replica's.
 *
 * The floor misses a used dot in one case: a corrupt span entry over a dot a [WarpSpanExporter.merge]
 * wrote durably ahead of any clock write. A merge never writes the clock, so the sound clock entry does
 * not cover it. The floor takes every stored or
 * merged dot's `seq` as given, so one claiming `Long.MAX_VALUE` leaves the clock
 * [ClockTick.Exhausted] (#3432).
 *
 * A dot no key holds yet cannot reach a peer to be handed back: [WarpSpanExporter] shows an export's
 * span in [WarpSpanExporter.snapshot] only once the turn's clock and span writes have both returned
 * (#3517). A clock dot a turn minted and never published leaves a gap in this clock's sequence, which
 * nothing reads as missing. The set dot the same turn minted is not a gap: the exporter keeps it, and
 * the next span's write carries it.
 *
 * ## Thread-safety
 *
 * `seq`, the frontier and the read's backoff window are one sealed state guarded by an explicit reentrant lock, so the
 * clock is correct under a real multi-threaded dispatcher — not merely under a test dispatcher.
 * `limitedParallelism(1)` confinement is BANNED (see CLAUDE.md).
 *
 * @param replica names this device or process, and must be unique to it. Every dot's id starts with it; see above.
 */
public class WarpCausalClock(private val replica: ReplicaId) {

    /** As above, with the id a clock without an entry mints under. A test that asserts on dots passes the one it is given. */
    internal constructor(replica: ReplicaId, newAuthor: (ReplicaId) -> ReplicaId) : this(replica) {
        freshAuthor = newAuthor(replica)
    }

    /** The id this clock mints under if no entry of its own loads. Set once, at construction. */
    private var freshAuthor: ReplicaId = freshAuthor(replica, Clock.System.now(), Uuid.random())

    private val lock = reentrantLock()
    private var state: ClockState = ClockState.initial

    internal companion object {
        /** The durable-store key this clock persists under. Exposed `internal` so a
         *  crash-window test can target it precisely rather than duplicating the literal. */
        internal val STORE_KEY = StoreKey("otel.causal.clock")
        private val cbor = Cbor { alwaysUseByteString = true }
        private val stateSerializer = PersistedClock.serializer()
    }

    /**
     * Mint the next span's [CausalStamp]: a fresh [Dot] whose predecessors are the
     * current frontier (empty on the very first tick). Advances the frontier to the
     * new dot.
     *
     * Answers [ClockTick.Unrecovered], minting nothing, until a [recover] read has landed: the
     * clock does not know which dots are already used. Answers [ClockTick.Exhausted], minting
     * nothing and leaving the clock as it was, once `seq` is `Long.MAX_VALUE`: there is no dot left,
     * and wrapping would re-mint one.
     */
    public fun tick(): ClockTick = lock.withLock {
        when (val current = state) {
            is ClockState.Unread, is ClockState.Unrecovered -> ClockTick.Unrecovered
            is ClockState.Armed -> {
                val next = current.seq.plusOrNull(1L) ?: return@withLock ClockTick.Exhausted
                val newDot = Dot(current.author, next)
                state = ClockState.Armed(current.author, newDot.seq, setOf(newDot))
                ClockTick.Minted(CausalStamp(dot = newDot, predecessors = current.frontier))
            }
        }
    }

    /** The id this clock's dots are minted under, or `null` while no read has landed: the entry may name another. */
    internal val author: ReplicaId? get() = lock.withLock { (state as? ClockState.Armed)?.author }

    /** Whether a [recover] read has landed, so the clock mints and persists. */
    internal val isArmed: Boolean get() = lock.withLock { state is ClockState.Armed }

    /**
     * The highest `seq` this clock has minted or knows is used, or `null` while no read has landed:
     * an unarmed clock does not know the durable one (#3435). A [WarpSpanExporter] carries it in the
     * span bytes, so a later process whose clock entry is corrupt still floors above it.
     */
    internal fun highWater(): Long? = lock.withLock { (state as? ClockState.Armed)?.seq }

    /**
     * Fold a [remote] frontier (received from another replica via anti-entropy) into
     * the local frontier, so the next [tick] records those remote dots as
     * predecessors — the cross-replica causal path.
     */
    public fun observe(remote: Set<Dot>): Unit = lock.withLock {
        state = state.observed(remote)
    }

    /** A snapshot of the current causal frontier. */
    public fun frontier(): Set<Dot> = lock.withLock { state.frontier }

    /**
     * Forget the causal frontier while leaving `seq` untouched — the clock's half of a
     * span clear (#2208).
     *
     * The asymmetry is the point. `seq` must never regress: a reset one re-mints dots already
     * used by earlier spans, which is the corruption this class's "Recovery is mandatory"
     * section exists to prevent, and a clear is not a restart. The **frontier** must go,
     * because it names dots of spans the clear just dropped — so the next [tick] would stamp a
     * post-clear span with predecessors that can never resolve. [inferCausalLinks] tolerates
     * that (an unresolved dot is skipped and logged at debug, never thrown), so this is not a
     * correctness repair: it is that a link pointing at a deliberately forgotten span is noise,
     * not causality. On a clock that has not read yet, the frontier the first read brings back
     * is dropped too.
     *
     * The caller persists — [persist] is this class's explicit step, not an implicit one.
     */
    internal fun clearFrontier(): Unit = lock.withLock { state = state.cleared() }

    /**
     * Record that every dot up to [usedSeq] is already used, so the next [tick] mints above it
     * (#3407). It only ever raises `seq`: a clock already past [usedSeq] is left alone. A clock whose
     * read has not landed keeps the floor and mints nothing yet; the read that lands, a corrupt or
     * missing entry included, arms it at no less than the floor.
     */
    internal fun raiseFloor(usedSeq: Long): Unit = lock.withLock { state = state.floored(usedSeq) }

    /**
     * Reload `(seq, frontier)` from [store], arming the clock. Call once at startup: until a read
     * lands, [tick] and [persist] refuse. A missing entry answers [ClockRecovery.Recovered] and an
     * undecodable one [ClockRecovery.Undecodable], and both arm the clock at `seq=0`, or at the floor
     * a landed span read already raised ([WarpSpanExporter], #3407). A read
     * never moves `seq` backwards: an entry older than what this clock already minted is ignored.
     *
     * A refused read, including a cancellation the store minted, answers
     * [ClockRecovery.Refused] and is logged at ERROR. A clock whose read had not landed stays
     * unable to mint or persist until a later call here reads the store, so the durable
     * high-water mark is never overwritten and no dot is minted twice (#3390). A clock whose read
     * had landed keeps minting. A cancellation of the caller's own job still propagates.
     */
    public suspend fun recover(store: DurableStore): ClockRecovery = when (val read = read(store)) {
        is ClockRead.Refused -> {
            logger.error(read.cause) { "otel.causal.clock: store read failed; minting nothing until a read lands" }
            lock.withLock { state = state.refused(read.cause) }
            ClockRecovery.Refused(read.cause)
        }
        is ClockRead.Landed -> arm(read)
    }

    /**
     * The backoff window a turn of [WarpSpanExporter] should skip this clock's read inside, or `null`
     * when it should read: no read has been refused, or one has landed, or the window is spent
     * (#3436). The window lives in [ClockState.Unrecovered], so an armed clock has none to answer. A
     * turn that skips reports the window's cause as its refusal, and spends one turn of the window
     * through [spendSkip] once its reads are done.
     */
    internal fun owedReadSkip(): RefusedReadBackoff? = lock.withLock {
        (state as? ClockState.Unrecovered)?.backoff?.takeIf { it.skipTurns > 0 }
    }

    /**
     * Spend one turn of [seen], the window [owedReadSkip] answered, by an identity compare under
     * [lock]. Nothing is spent when the window was replaced since the turn decided on it. The usual
     * replacer is another turn's spend: an export decides before its span read and spends after it,
     * so a concurrent export can decide on the same window in between, and only the first of the two
     * spends it. The others are a refused read, which opens a longer window, and a landed one, which
     * arms the clock and drops the window with [ClockState.Unrecovered]; a [recover] makes either, and
     * the exporter does not serialize it with its turns. The turn that lost the race spends nothing.
     */
    internal fun spendSkip(seen: RefusedReadBackoff): Unit = lock.withLock {
        val current = state
        if (current is ClockState.Unrecovered && current.backoff === seen) state = current.copy(backoff = seen.skipped())
    }

    /**
     * Make the read a clock still needs, if its read has not landed: the span exporter's per-turn
     * retry, which also arms a clock nobody recovered. An armed clock answers
     * [ClockRecovery.Recovered] with no read. A repeated refusal logs at debug, not error, because the
     * outage was already reported once, and a store that stays locked would otherwise log a stack
     * trace per export.
     */
    internal suspend fun retryRecovery(store: DurableStore): ClockRecovery {
        if (isArmed) return ClockRecovery.Recovered
        return when (val read = read(store)) {
            is ClockRead.Refused -> {
                val first = lock.withLock { (state is ClockState.Unread).also { state = state.refused(read.cause) } }
                if (first) {
                    logger.error(read.cause) { "otel.causal.clock: store read failed; minting nothing until a read lands" }
                } else {
                    logger.debug { "otel.causal.clock: store read still refused: ${read.cause}" }
                }
                ClockRecovery.Refused(read.cause)
            }
            is ClockRead.Landed -> arm(read).also {
                logger.info { "otel.causal.clock: store read landed; minting" }
            }
        }
    }

    private suspend fun read(store: DurableStore): ClockRead {
        val bytes = try {
            store.read(STORE_KEY)
        } catch (cause: Throwable) {
            // A cancellation the store minted is a refused read; only this coroutine's own
            // cancellation propagates (#3388).
            currentCoroutineContext().ensureActive()
            return ClockRead.Refused(cause)
        } ?: return ClockRead.Absent
        return runCatchingCancellable { cbor.decodeFromByteArray(stateSerializer, bytes) }
            .fold(onSuccess = { ClockRead.Found(it) }, onFailure = { ClockRead.Undecodable(it) })
    }

    private fun arm(read: ClockRead.Landed): ClockRecovery {
        lock.withLock {
            state = when (read) {
                is ClockRead.Found -> state.joinedWith(read.entry, read.entry.authorFor(replica) ?: freshAuthor)
                ClockRead.Absent, is ClockRead.Undecodable -> state.withoutEntry(freshAuthor)
            }
        }
        return when (read) {
            is ClockRead.Undecodable -> {
                logger.warn(read.cause) { "otel.causal.clock: corrupt store entry, starting fresh" }
                ClockRecovery.Undecodable(read.cause)
            }
            ClockRead.Absent, is ClockRead.Found -> ClockRecovery.Recovered
        }
    }

    /**
     * Durably persist the current `(seq, frontier)` to [store]. Call after a batch of
     * [tick]s is durably exported so a restart never re-mints a used dot.
     *
     * Answers [ClockPersist.Unrecovered] with no write until a [recover] read has landed: writing
     * then would replace a durable high-water mark this clock never saw. A store that refuses the
     * write still throws, as [DurableStore.write] does.
     */
    public suspend fun persist(store: DurableStore): ClockPersist {
        val snapshot = lock.withLock {
            when (val current = state) {
                is ClockState.Unread, is ClockState.Unrecovered -> null
                is ClockState.Armed -> PersistedClock(
                    current.seq,
                    current.frontier,
                    StoredAuthor(replica, current.author).takeIf { current.author != replica },
                )
            }
        } ?: return ClockPersist.Unrecovered
        store.write(STORE_KEY, cbor.encodeToByteArray(stateSerializer, snapshot))
        return ClockPersist.Persisted
    }
}

/** What [WarpCausalClock.recover] found. */
public sealed interface ClockRecovery {
    /**
     * The read landed: the clock resumed from the store's entry, or found none and starts at `seq=0`,
     * or at the floor a landed span read already raised.
     */
    public data object Recovered : ClockRecovery

    /**
     * The entry would not decode. The clock starts at `seq=0`, or at the floor a landed span read
     * already raised, and its next persist replaces the entry.
     */
    public data class Undecodable(public val cause: Throwable) : ClockRecovery

    /**
     * The store refused the read. A clock whose read had not landed still mints and persists
     * nothing; one whose read had landed keeps minting, since this process wrote every `seq` the
     * store can hold.
     */
    public data class Refused(public val cause: Throwable) : ClockRecovery
}

/** What [WarpCausalClock.tick] did. */
public sealed interface ClockTick {
    /** A fresh dot, carried in [stamp]. */
    public data class Minted(public val stamp: CausalStamp) : ClockTick

    /** No recovery read has landed, because it was refused or never made, so it minted nothing. */
    public data object Unrecovered : ClockTick

    /**
     * Every dot is used: `seq` is `Long.MAX_VALUE`, so it minted nothing. An honest clock never gets
     * here. A floor raised from a stored span that claims this replica's last dot does (#3407), and
     * the clock then stays exhausted, so a [WarpSpanExporter] saves every later span unstamped, and
     * counts each export that wanted a dot as a failed clock turn in its [WarpSpanExporter.health].
     */
    public data object Exhausted : ClockTick
}

/** What [WarpCausalClock.persist] did. */
public sealed interface ClockPersist {
    /** The clock's `(seq, frontier)` was written. */
    public data object Persisted : ClockPersist

    /** No recovery read has landed, because it was refused or never made, so it wrote nothing. */
    public data object Unrecovered : ClockPersist
}

/**
 * What the clock knows about the dots already used. A sealed type rather than a flag beside `seq`,
 * so every path that mints, persists or meets a refused read has to say what it does in each case.
 *
 * Only a landed read reaches [Armed], and only [Armed] mints or persists. So a clock that holds a
 * `seq` has read the durable one and minted only above it, and as the only writer of the clock's
 * key it is at least as high as the store. A refused read then teaches it nothing, and demoting it
 * would strand a dot already handed to a span whose turn is still waiting to persist. [Unread] and
 * [Unrecovered] behave alike; they differ only in whether a refusal has been reported yet, and so in
 * whether there is a backoff window to skip the next read inside.
 */
private sealed interface ClockState {
    val frontier: Set<Dot>

    fun observed(remote: Set<Dot>): ClockState = when (this) {
        is Unread -> copy(frontier = frontier + remote)
        is Unrecovered -> copy(frontier = frontier + remote)
        is Armed -> copy(frontier = frontier + remote)
    }

    /** The frontier is dropped, and so is the durable one a first read would bring back. */
    fun cleared(): ClockState = when (this) {
        is Unread -> copy(frontier = emptySet(), frontierCleared = true)
        is Unrecovered -> copy(frontier = emptySet(), frontierCleared = true)
        is Armed -> copy(frontier = emptySet())
    }

    /**
     * A refused read, whose [cause] the window's skipped turns report: [Unread] becomes [Unrecovered]
     * with a first window, [Unrecovered] lengthens its window by one refusal, and an [Armed] clock is
     * left alone, since it holds no window to lengthen.
     */
    fun refused(cause: Throwable): ClockState = when (this) {
        is Unread -> Unrecovered(frontier, frontierCleared, floor, RefusedReadBackoff.after(null, cause))
        is Unrecovered -> copy(backoff = RefusedReadBackoff.after(backoff, cause))
        is Armed -> this
    }

    /** Every dot up to [usedSeq] is used. Raises, never lowers: `max`, on every arm. */
    fun floored(usedSeq: Long): ClockState = when (this) {
        is Unread -> copy(floor = maxOf(floor, usedSeq))
        is Unrecovered -> copy(floor = maxOf(floor, usedSeq))
        is Armed -> copy(seq = maxOf(seq, usedSeq))
    }

    /**
     * Fold in the store's [entry]. An [Armed] clock never moves backwards, so a stale or racing read
     * cannot wind it below a dot it already minted. A clock that has not read yet takes the entry's
     * `seq`, and its frontier joins the one held here, unless a clear dropped the frontier since. It
     * mints under [author] from then on; an [Armed] clock keeps its own.
     */
    fun joinedWith(entry: PersistedClock, author: ReplicaId): Armed = when (this) {
        is Armed -> if (entry.seq <= seq) this else copy(seq = entry.seq, frontier = entry.frontier + frontier)
        is Unread -> Armed(author, maxOf(entry.seq, floor), if (frontierCleared) frontier else entry.frontier + frontier)
        is Unrecovered -> Armed(author, maxOf(entry.seq, floor), if (frontierCleared) frontier else entry.frontier + frontier)
    }

    /** A read that found no usable entry: a clock that has not read yet starts at its floor, `seq=0` without one. */
    fun withoutEntry(author: ReplicaId): Armed = when (this) {
        is Armed -> this
        is Unread -> Armed(author, floor, frontier)
        is Unrecovered -> Armed(author, floor, frontier)
    }

    /**
     * No read has landed or been refused yet: the state a clock is constructed in. [floor] is the
     * highest dot a read of the stored spans found used, kept for the read that arms the clock.
     */
    data class Unread(override val frontier: Set<Dot>, val frontierCleared: Boolean, val floor: Long) : ClockState

    /**
     * A read was refused before any landed, so the durable high-water mark is unknown and nothing may
     * be minted or persisted. [frontier] collects what [WarpCausalClock.observe] saw meanwhile, and
     * [floor] what a read of the stored spans found used.
     *
     * [backoff] is the window a [WarpSpanExporter]'s turns skip this clock's read inside (#3436).
     * Only a refused read reaches this state, so it always has one. Every refused read lengthens it,
     * [WarpCausalClock.recover]'s included, and the read that lands drops it with this state. An
     * [Armed] clock has no window, so none can outlive a landed read. This class never skips a read
     * itself, so [WarpCausalClock.recover] always reads.
     */
    data class Unrecovered(
        override val frontier: Set<Dot>,
        val frontierCleared: Boolean,
        val floor: Long,
        val backoff: RefusedReadBackoff,
    ) : ClockState

    /** Every dot of [author]'s up to [seq] is used and nothing above it is: the next one minted is `seq + 1`. */
    data class Armed(val author: ReplicaId, val seq: Long, override val frontier: Set<Dot>) : ClockState

    companion object {
        val initial: ClockState = Unread(emptySet(), frontierCleared = false, floor = 0L)
    }
}

/** One recovery read: refused, so worth retrying, or [Landed] on what the store holds. */
private sealed interface ClockRead {
    data class Refused(val cause: Throwable) : ClockRead

    /** The read reached the store. Only a refusal is worth retrying. */
    sealed interface Landed : ClockRead

    data object Absent : Landed

    data class Undecodable(val cause: Throwable) : Landed

    data class Found(val entry: PersistedClock) : Landed
}

/**
 * Serialized clock state: the high-water [seq], the causal [frontier], and the [author] `seq` counts for.
 *
 * [author] is left out for a clock that counts under its plain replica, as every build before #4769 did, so such an
 * entry reads the same in both. An older build cannot decode an entry that has it: it starts from the floor the stored
 * spans give, and loses the frontier. The author is not under a key of its own, as the log's is, because an older build
 * that lost the entry and began again would leave that key behind, and nothing in the entry would show it.
 */
@Serializable
private data class PersistedClock(val seq: Long, val frontier: Set<Dot>, val author: StoredAuthor? = null) {
    /** Who goes on counting from [seq] for [replica], or `null` when the entry is another replica's. */
    fun authorFor(replica: ReplicaId): ReplicaId? = when (author?.replica) {
        null -> replica
        replica -> author.author
        else -> null
    }
}
