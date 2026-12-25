@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalVersionOverloading::class, us.tractat.kuilt.quilter.QuilterInternalApi::class)

package us.tractat.kuilt.warp

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.checkReplicationTimeUnderTestDispatcher

private val logger = KotlinLogging.logger("us.tractat.kuilt.warp.BobbinExchange")

/** Mux-channel tag for the `GSet<BobbinMeta>` manifest Quilter. */
private const val CHANNEL_MANIFEST: Byte = 0x10

/** Mux-channel tag for on-demand fetch request/response frames. */
private const val CHANNEL_FETCH: Byte = 0x11

/**
 * Wire messages that travel on [CHANNEL_FETCH].
 *
 * [Request] is broadcast by a peer that wants the bytes for a known hash.
 * [Response] is unicast back to the requester by any peer that holds those bytes.
 *
 * **Never put [ByteArray] in a CRDT** — referential equality defeats anti-entropy.
 * Kernel bytes travel exclusively on this raw fetch channel.
 */
@Serializable
internal sealed class FetchMessage {
    @Serializable
    internal data class Request(val hash: BobbinHash) : FetchMessage()

    @Serializable
    internal data class Response(val hash: BobbinHash, val bytes: ByteArray) : FetchMessage() {
        // ByteArray equality is referential by default — override so data class equals is structural.
        override fun equals(other: Any?): Boolean =
            other is Response && hash == other.hash && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * hash.hashCode() + bytes.contentHashCode()
    }
}

/** Reads a peer's [FetchMessage]; throws on a malformed frame. */
internal fun decodeFetchMessage(swatch: Swatch): FetchMessage =
    swatch.decode(BoundedCbor(Cbor), serializer<FetchMessage>())

/**
 * Lazy-bobbin exchange over a [Seam].
 *
 * **What it does.** Peers share a `GSet<BobbinMeta>` manifest that is gossiped
 * eagerly via a [Quilter], so every peer knows which bobbins (content-addressed byte
 * blobs) exist across the mesh. The actual bytes are fetched **on demand**: a peer
 * that lacks a bobbin broadcasts a [FetchMessage.Request], suspends until a
 * [FetchMessage.Response] arrives from a peer that holds the bytes, verifies the
 * content hash, caches the bytes in the local [Creel], and returns them.
 *
 * **Single-collection.** [BobbinExchange] takes sole ownership of [seam.incoming]
 * via the internal [MuxSeam] (ADR-034). Do not collect [seam.incoming] elsewhere.
 *
 * **Thread-safety.** Shared mutable state (the in-flight request map) is guarded by
 * an explicit [kotlinx.atomicfu.locks.ReentrantLock]. No `suspend` calls are made
 * inside the locked section. Correct under a multi-threaded dispatcher.
 *
 * **Exception discipline.** Best-effort sends use [runCatchingCancellable] so that
 * [kotlinx.coroutines.CancellationException] is never swallowed.
 *
 * @param seam The [Seam] over which the manifest is gossiped and fetch messages travel.
 *   [BobbinExchange] takes sole ownership of [Seam.incoming] via the internal [MuxSeam].
 * @param creel The local content-addressed byte store shared with the caller. The
 *   exchange populates it on every successful [fetch].
 * @param scope Coroutine scope for all background jobs. Required — no default.
 * @param quilterConfig Tuning for the internal manifest [Quilter]. In tests pass a
 *   short-cadence config with [QuilterConfig.expectVirtualTime] `= true`.
 * @param replicationClock The monotonic time the manifest [Quilter] times peer eviction, the dominated-digest
 *   backstop and its stale-digest skip on. Never pass a wall clock. Production leaves the default,
 *   [MonotonicMillis.System]. Under a `TestDispatcher` construction throws
 *   while this is still the default, so a test must pass
 *   `MonotonicMillis { testScheduler.currentTime }`. The manifest's peer-selection `Random` is
 *   seeded from this peer's id, so it needs no injection.
 *
 * @see Creel
 * @see BobbinHash
 */
public class BobbinExchange(
    private val seam: Seam,
    public val creel: Creel,
    private val scope: CoroutineScope,
    private val quilterConfig: QuilterConfig = QuilterConfig(),
    @IntroducedAt("0.7.9") replicationClock: MonotonicMillis = MonotonicMillis.System,
) {
    init {
        checkReplicationTimeUnderTestDispatcher(
            scope = scope,
            entryPoint = "BobbinExchange",
            clockParameter = "replicationClock",
            clock = replicationClock,
        )
    }

    private val replica = ReplicaId(seam.selfId.value)

    // MuxSeam takes sole ownership of seam.incoming (ADR-034 single-collection).
    private val mux = MuxSeam(seam, scope)
    private val manifestSeam = mux.channel(CHANNEL_MANIFEST)
    private val fetchSeam = mux.channel(CHANNEL_FETCH)

    /**
     * Quilter replicating the `GSet<BobbinMeta>` manifest.
     *
     * Each local [put] or [putVariant] adds a [BobbinMeta] to this set and the delta is
     * broadcast immediately. Anti-entropy ensures eventual convergence even across late
     * joiners or dropped frames.
     */
    private val manifestQuilter: Quilter<GSet<BobbinMeta>> = Quilter(
        seam = manifestSeam,
        initial = GSet.empty(),
        valueSerializer = GSet.serializer(serializer<BobbinMeta>()),
        scope = scope,
        replica = replica,
        config = quilterConfig,
        clock = replicationClock,
        random = kotlin.random.Random(seam.selfId.value.hashCode().toLong()),
    )

    private val _manifest = MutableStateFlow<Set<BobbinMeta>>(emptySet())

    /**
     * The converged set of [BobbinMeta] entries known across the mesh — the union of every
     * peer's advertised bobbins. An entry appears here as soon as the manifest GSet delta
     * propagates; the kernel bytes may not yet be cached locally (that is the lazy part).
     *
     * Collect or snapshot this flow to discover which bobbins exist before calling [fetch].
     */
    public val manifest: StateFlow<Set<BobbinMeta>> = _manifest.asStateFlow()

    // In-flight fetches: hash → shared fetch state (one deferred + one Request) for all
    // concurrent callers of that hash. The waiter count lets the *last* caller to leave a
    // still-incomplete fetch clear the entry, so one caller's cancellation never orphans the
    // others. Guarded by [lock]; suspend calls never happen inside the locked section.
    private val lock = reentrantLock()
    private val inFlight = mutableMapOf<BobbinHash, InFlightFetch>()

    /** Shared state for all concurrent [fetch] callers of one hash. [waiters] is guarded by [lock]. */
    private class InFlightFetch {
        val deferred = CompletableDeferred<ByteArray>()
        var waiters: Int = 0
    }

    init {
        // Keep _manifest in sync with the Quilter's converged GSet.
        manifestQuilter.state
            .map { gset -> gset.elements }
            .onEach { keys -> _manifest.value = keys }
            .launchIn(scope)

        // Serve loop — single collection of fetchSeam.incoming (ADR-034).
        scope.launch {
            fetchSeam.incoming.collect { swatch ->
                val msg = runCatchingCancellable {
                    decodeFetchMessage(swatch)
                }.getOrNull() ?: return@collect
                when (msg) {
                    is FetchMessage.Request -> serveRequest(msg.hash, swatch.sender ?: return@collect)
                    is FetchMessage.Response -> completeWaiter(msg.hash, msg.bytes)
                }
            }
        }

        // Anti-entropy re-request loop: periodically re-broadcast Request for every
        // still-pending hash so that a late holder (a peer that joins or acquires the
        // bytes after the initial single-shot Request) is eventually reached.
        // Snapshot under lock, then send outside the lock (no suspend inside locked section).
        scope.launch {
            while (true) {
                delay(quilterConfig.antiEntropyInterval)
                val pending = lock.withLock { inFlight.keys.toList() }
                for (hash in pending) {
                    sendRequest(hash)
                }
            }
        }
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Stores [bytes] as a **raw** bobbin and advertises `BobbinMeta(hash, variantOf = null)`
     * on the gossiped manifest so all peers learn the hash immediately.
     */
    public fun put(bytes: ByteArray): BobbinHash {
        val hash = creel.put(bytes)
        manifestQuilter.mutate { it.add(BobbinMeta(hash, variantOf = null)) }
        return hash
    }

    /**
     * Stores [bytes] as a **compiled variant** and advertises `BobbinMeta(hash, [variantOf])`
     * so peers can discover the compiled-for-target version of the source kernel.
     */
    public fun putVariant(bytes: ByteArray, variantOf: VariantKey): BobbinHash {
        val hash = creel.put(bytes)
        manifestQuilter.mutate { it.add(BobbinMeta(hash, variantOf)) }
        return hash
    }

    /**
     * Returns the bytes for [hash].
     *
     * Returns from the local [creel] immediately if already cached. Otherwise broadcasts
     * a [FetchMessage.Request] and suspends until a [FetchMessage.Response] arrives from
     * a peer. The response bytes are verified via [Creel.putVerified] before being cached
     * and returned.
     *
     * @throws IllegalArgumentException if a received response's bytes do not hash to
     *   [hash] — indicating tampered or corrupt data.
     */
    public suspend fun fetch(hash: BobbinHash): ByteArray {
        creel.get(hash)?.let { return it }

        val (state, isNew) = claimInFlight(hash)
        if (isNew) sendRequest(hash)

        try {
            val bytes = state.deferred.await()
            creel.putVerified(hash, bytes)
            return bytes
        } finally {
            // The last waiter to leave a still-incomplete fetch clears the in-flight entry so
            // the next fetch starts fresh and re-sends a Request. A surviving concurrent waiter
            // keeps the entry alive, so one caller's cancellation never orphans the others. The
            // identity guard avoids evicting a newer entry installed by a racing fetch.
            lock.withLock {
                state.waiters--
                if (state.waiters == 0 && !state.deferred.isCompleted && inFlight[hash] === state) {
                    inFlight.remove(hash)
                }
            }
        }
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /**
     * Registers a waiter on the in-flight fetch for [hash], creating the shared
     * [InFlightFetch] if this is the first caller.
     *
     * Returns the (possibly pre-existing) [InFlightFetch] and whether it was newly created.
     * Callers send a [FetchMessage.Request] only when the state is new, preventing duplicate
     * requests when multiple callers race on the same hash. The waiter count is incremented
     * for every caller (new or joining) and decremented in [fetch]'s `finally`.
     */
    private fun claimInFlight(hash: BobbinHash): Pair<InFlightFetch, Boolean> =
        lock.withLock {
            val existing = inFlight[hash]
            if (existing != null) {
                existing.waiters++
                existing to false
            } else {
                val state = InFlightFetch().also { it.waiters = 1 }
                inFlight[hash] = state
                state to true
            }
        }

    private suspend fun sendRequest(hash: BobbinHash) {
        val payload = Cbor.encodeToByteArray(serializer<FetchMessage>(), FetchMessage.Request(hash))
        runCatchingCancellable { fetchSeam.broadcast(payload) }
            .onFailure { logger.debug { "Failed to broadcast fetch request for ${hash.value}: $it" } }
    }

    private suspend fun serveRequest(hash: BobbinHash, requester: PeerId) {
        val bytes = creel.get(hash) ?: return
        val payload = Cbor.encodeToByteArray(serializer<FetchMessage>(), FetchMessage.Response(hash, bytes))
        runCatchingCancellable { fetchSeam.sendTo(requester, payload) }
            .onFailure { logger.debug { "Failed to send fetch response for ${hash.value} to $requester: $it" } }
    }

    /**
     * Completes any pending [fetch] waiters for [hash] with the raw response [bytes].
     *
     * The deferred is removed from [inFlight] before completing it so subsequent [fetch]
     * calls after the bytes are cached hit [Creel.get] directly rather than re-joining
     * a stale in-flight entry.
     */
    private fun completeWaiter(hash: BobbinHash, bytes: ByteArray) {
        val state = lock.withLock { inFlight.remove(hash) } ?: return
        state.deferred.complete(bytes)
    }
}
