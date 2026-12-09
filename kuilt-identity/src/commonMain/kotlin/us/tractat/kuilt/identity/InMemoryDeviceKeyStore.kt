package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * A [DeviceKeyStore] that keeps everything in memory, and forgets everything with the process.
 *
 * Its key is made in software on the first [deviceKey] call and is gone when the process ends, so a
 * device using this store is a new device every time the app starts: nothing it was granted, and no
 * seat it held, can be recognised after a restart. Its persona keys are made in software too, and are
 * gone with the process, so a persona minted on this store cannot be signed for after a restart. That
 * is right for tests and for an app that has chosen not to be recognised; an app that wants to be
 * remembered uses a platform store.
 *
 * Safe under a multi-threaded dispatcher. One [Mutex] guards the device key and the grants, and is
 * held across the first key's generation, so concurrent first calls wait for that one key rather than
 * each making their own. One atomicfu lock guards the persona records and is never held across a
 * suspension. [PersonaDeviceKey.signNext] takes a per-handle in-flight gate under that lock, so one call
 * at a time per key composes and signs, with the suspending work outside the lock; every key object for
 * one handle shares the gate.
 *
 * **On virtual time, give it a clock.** Keeping a grant drops the held ones that have run out
 * ([DeviceKeyStore.keepGrant]), and `InMemoryDeviceKeyStore()` judges that by the system clock. A test
 * on virtual time dates its passes near 0 (or at a fixed date years back), so to the system clock they
 * ran out long ago. One pass at a time is safe, since a kept pass is never dropped for its own date,
 * but keep a second pass in another slot and the first is gone: a test holding passes in two slots, for
 * two rooms, two hosts or a device and a persona, sees them dropped as expired. Build the store with
 * `InMemoryDeviceKeyStore(clock)`, on a clock that reads the test's virtual time.
 */
public class InMemoryDeviceKeyStore private constructor(
    private val medium: Medium,
    /** Called each time this store is about to make a key, and at no other time: the TCK's gate. */
    private val beforeKeyIsMade: suspend () -> Unit,
    private val scheme: KeyScheme,
    private val newSealingKey: suspend () -> SealingHalves,
    /** What a kept grant's [Grant.notAfter] is judged by: see [DeviceKeyStore.keepGrant]. */
    private val clock: Clock,
) : DeviceKeyStore {
    /**
     * A store whose keys, made on first use, are [DeviceKey.generate]'s, with P-256 ECDH sealing keys,
     * and which judges whether a held grant has run out by the system clock. On virtual time, use the
     * constructor that takes a clock, as the class KDoc says.
     */
    public constructor() : this(Clock.System)

    /**
     * A store as `InMemoryDeviceKeyStore()` makes, which judges whether a held grant has run out by
     * [clock] rather than the system clock: for a test on virtual time that holds passes in more than
     * one slot, with [clock] reading the test's virtual time.
     */
    public constructor(clock: Clock) : this(Medium(), {}, KeyScheme.P256, ::p256SealingKey, clock)

    /**
     * A store whose keys, made on first use, are [scheme]'s, and whose [keyScheme] is [scheme], with the
     * same grant rules as every other store. Its persona keys' sealing keys are P-256 ECDH keys from the
     * platform's provider. It takes any scheme: the opt-in is the only fence.
     */
    @IdentityInternalApi
    public constructor(scheme: KeyScheme) : this(Medium(), {}, scheme, ::p256SealingKey, Clock.System)

    /**
     * A store whose keys are [scheme]'s and whose persona keys' sealing keys are [newSealingKey]'s, which
     * must return a point distinct from every signing key's. For tests on a fake scheme, so that making a
     * persona key never waits on the platform's provider: it takes any scheme, and the opt-in is the only
     * fence.
     */
    @IdentityInternalApi
    public constructor(scheme: KeyScheme, newSealingKey: suspend () -> PersonaSealingKey) : this(scheme, newSealingKey, Clock.System)

    /**
     * The same, judging whether a held grant has run out by [clock] rather than the system clock: for a
     * fake device on virtual time.
     */
    @IdentityInternalApi
    public constructor(scheme: KeyScheme, newSealingKey: suspend () -> PersonaSealingKey, clock: Clock) :
        this(Medium(), {}, scheme, { SealingHalves(newSealingKey(), privateKey = null) }, clock)

    @IdentityInternalApi
    override val keyScheme: KeyScheme get() = scheme

    override suspend fun deviceKey(): DeviceKey = medium.device.withLock {
        medium.key ?: run {
            beforeKeyIsMade()
            scheme.generate()
        }.also { medium.key = it }
    }

    override suspend fun grants(): List<Grant> = medium.device.withLock { medium.held }

    /**
     * Drops the key and every grant under the one [Mutex], and every persona key and head with them, but
     * for what [keep] keeps; there is no medium to commit to.
     */
    override suspend fun forget(keep: Set<KeptPersona>): Unit =
        forgetJudging(keep) { medium.key?.let { ErasedDeviceKey.Known(it.id) } ?: ErasedDeviceKey.None }

    /**
     * [forget], judging which passes name the device key by [erasing] rather than by this store's own
     * key: for a fake store that answers a device key of its own and keeps its grants and persona keys
     * here, so that a pass naming the fake's key does not outlive it.
     */
    @IdentityInternalApi
    public suspend fun forget(keep: Set<KeptPersona>, erasing: DidKey): Unit = forgetJudging(keep) { ErasedDeviceKey.Known(erasing) }

    private suspend fun forgetJudging(keep: Set<KeptPersona>, deviceKey: () -> ErasedDeviceKey): Unit = medium.device.withLock {
        medium.held = medium.held.keptThrough(keep, deviceKey())
        medium.clearPersonaKeys(keep = keep.flatMap { it.handles }.toSet())
        if (keep.isEmpty()) medium.key = null
    }

    override suspend fun keepGrant(grant: Grant): Unit = medium.device.withLock { medium.held = medium.held.keeping(grant, clock.now().toEpochMilliseconds()) }

    @IdentityInternalApi
    override suspend fun keepFreshGrant(grant: Grant): Unit = medium.device.withLock { medium.held = medium.held.keeping(grant, clock.now().toEpochMilliseconds(), fresh = true) }

    override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>): Unit = medium.device.withLock { medium.held = medium.held.forgetting(persona, keys) }

    // ── Persona keys ──────────────────────────────────────────────────────────

    override suspend fun newPersonaKey(): PersonaDeviceKey {
        val key = scheme.generate()
        val sealing = newSealingKey()
        val record = Record(key, sealing, head = null)
        val handle = medium.add(record)
        return StoredPersonaKey(handle, record)
    }

    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? =
        medium.read(handle)?.let { StoredPersonaKey(handle, it.usable(handle)) }

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> = medium.handles()

    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = medium.remove(handle)

    override fun toString(): String = "InMemoryDeviceKeyStore"

    /**
     * One handle's key as this store hands it out. [record] is the record it was read from, for its
     * name and sealing key; the head is always read from [medium], so every object for one handle
     * agrees.
     */
    private inner class StoredPersonaKey(override val handle: PersonaKeyHandle, record: Record) : PersonaDeviceKey {
        private val key: DeviceKey = record.key

        override val id: DidKey get() = key.id

        override val sealingKey: PersonaSealingKey = record.sealing.publicKey

        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = key.sign(message)

        override suspend fun lastSigned(): ByteArray? = medium.read(handle)?.usable(handle)?.head?.wire()

        override suspend fun signNext(
            compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
            wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
        ): SignedNext = medium.exclusive(handle) {
            val stored = medium.read(handle)?.usable(handle) ?: throw forgotten()
            val head = stored.head
            val seq = (head?.seq ?: 0L) + 1
            check(seq > 0) { "kuilt-identity: persona key $handle has signed its last seq" }
            val layout = compose(seq, head?.hash).copyOf()
            val signature = key.asStatementSigner().sign(layout)
            val next = Head(seq, StatementHash.of(layout), wire(layout.copyOf(), signature))
            medium.replace(handle, expected = stored, with = stored.withHead(next))
            SignedNext(layout, signature)
        }

        override fun toString(): String = "InMemoryDeviceKeyStore.PersonaKey(${handle.value}, ${key.id.value})"

        private fun forgotten() = IllegalStateException("kuilt-identity: persona key $handle has been forgotten")
    }

    /** A key's chain head: its last seq, that statement's layout hash, and its wire form. */
    internal class Head(val seq: Long, val hash: StatementHash, wire: ByteArray) {
        private val wireBytes: ByteArray = wire.copyOf()

        fun wire(): ByteArray = wireBytes.copyOf()
    }

    /** A sealing key: the public half a statement names, and the private half, where this store keeps one. */
    internal class SealingHalves(val publicKey: PersonaSealingKey, val privateKey: ECDH.PrivateKey?)

    /**
     * One handle's record. Immutable, so a backup can hold it as it is. [damaged] is the conformance
     * suite's damaged record: nothing in memory can corrupt, so only [Medium.damage] sets it.
     */
    internal class Record(val key: DeviceKey, val sealing: SealingHalves, val head: Head?, val damaged: Boolean = false) {
        fun withHead(head: Head): Record = Record(key, sealing, head, damaged)

        /** This record, or a refusal when it is [damaged]: what a platform store does with one that fails its read-back. */
        fun usable(handle: PersonaKeyHandle): Record {
            check(!damaged) { "kuilt-identity: the persona key record under $handle fails its read-back" }
            return this
        }
    }

    /**
     * Where an [InMemoryDeviceKeyStore] keeps everything: the device key and the grants, guarded by
     * [device], and the persona records, heads and gates, guarded by [lock]. Every store built [over] one
     * medium sees the same keys, grants and heads, as two stores over one directory would. A public
     * constructor gives each store a medium of its own, so a store is still one process's memory.
     *
     * [lock] is never held across a suspension.
     */
    internal class Medium {
        /** Guards [key] and [held]; held across the first key's generation. */
        val device = Mutex()

        /** Guarded by [device]. */
        var key: DeviceKey? = null

        /** Guarded by [device]. */
        var held: List<Grant> = emptyList()

        private val lock = reentrantLock()
        private var records: Map<PersonaKeyHandle, Record> = emptyMap()
        private val gates = HashMap<PersonaKeyHandle, CompletableDeferred<Unit>>()
        private var failNext = false

        fun read(handle: PersonaKeyHandle): Record? = lock.withLock { records[handle] }

        fun handles(): List<PersonaKeyHandle> = lock.withLock { records.keys.toList() }

        /** Keeps [record] under a fresh handle, and returns the handle. */
        fun add(record: Record): PersonaKeyHandle = lock.withLock {
            var handle = PersonaKeyHandle.random()
            while (handle in records) handle = PersonaKeyHandle.random()
            write { records + (handle to record) }
            handle
        }

        /**
         * Writes [with] under [handle] in one write, if [expected] is still what the handle holds.
         *
         * @throws IllegalStateException when the handle has been forgotten or restored since [expected]
         *   was read, or the write fails.
         */
        fun replace(handle: PersonaKeyHandle, expected: Record, with: Record): Unit = lock.withLock {
            check(records[handle] === expected) { "kuilt-identity: persona key $handle was forgotten or restored while it signed" }
            write { records + (handle to with) }
        }

        fun remove(handle: PersonaKeyHandle): Unit = lock.withLock { write { records - handle } }

        /** Drops every persona record but those under [keep] in one write: the persona half of a [forget]. */
        fun clearPersonaKeys(keep: Set<PersonaKeyHandle>): Unit = lock.withLock { write { records.filterKeys { it in keep } } }

        /** A copy of every persona record, which [restore] puts back. */
        fun snapshot(): Map<PersonaKeyHandle, Record> = lock.withLock { records }

        fun restore(snapshot: Map<PersonaKeyHandle, Record>): Unit = lock.withLock { records = snapshot }

        /**
         * Marks the record under [handle] as one that fails its read-back, as a truncated file or a
         * corrupted Keychain item would: the test seam that lets the reference reach that state.
         */
        fun damage(handle: PersonaKeyHandle): Unit = lock.withLock {
            val record = checkNotNull(records[handle]) { "no record under $handle to damage" }
            records = records + (handle to Record(record.key, record.sealing, record.head, damaged = true))
        }

        /** Makes the next persona write throw and change nothing: a test's full disk. */
        fun failNextWrite(): Unit = lock.withLock { failNext = true }

        /** Runs [block] holding [handle]'s gate, waiting for any holder to finish first. */
        suspend fun <T> exclusive(handle: PersonaKeyHandle, block: suspend () -> T): T {
            val mine = CompletableDeferred<Unit>()
            while (true) {
                val holder = lock.withLock { gates[handle].also { if (it == null) gates[handle] = mine } }
                if (holder == null) break
                holder.await()
            }
            try {
                return block()
            } finally {
                lock.withLock { gates.remove(handle) }
                mine.complete(Unit)
            }
        }

        /** Commits [next] as the records, or throws and commits nothing. Under [lock]. */
        private inline fun write(next: () -> Map<PersonaKeyHandle, Record>) {
            if (failNext) {
                failNext = false
                throw IllegalStateException("kuilt-identity: the in-memory medium refused a write")
            }
            records = next()
        }
    }

    internal companion object {
        /**
         * A store that calls [beforeKeyIsMade] each time it is about to make a key: the conformance
         * suite's gate. Its medium is its own.
         */
        fun gatedBy(clock: Clock, beforeKeyIsMade: suspend () -> Unit): InMemoryDeviceKeyStore =
            InMemoryDeviceKeyStore(Medium(), beforeKeyIsMade, KeyScheme.P256, ::p256SealingKey, clock)

        /** A store over [medium], with real P-256 keys: the persona suite's reopen. */
        fun over(medium: Medium): InMemoryDeviceKeyStore = InMemoryDeviceKeyStore(medium, {}, KeyScheme.P256, ::p256SealingKey, Clock.System)

        /**
         * A store over [medium] whose keys are [scheme]'s. Two of these over two media restored from
         * one snapshot are two processes on one key with no lock between them.
         */
        fun over(medium: Medium, scheme: KeyScheme, newSealingKey: suspend () -> PersonaSealingKey): InMemoryDeviceKeyStore =
            InMemoryDeviceKeyStore(medium, {}, scheme, { SealingHalves(newSealingKey(), privateKey = null) }, Clock.System)
    }
}

/** A P-256 ECDH key pair from the platform's provider, its public half compressed. */
private suspend fun p256SealingKey(): InMemoryDeviceKeyStore.SealingHalves {
    val pair = providerCall(::sealingFailed) { platformProvider().get(ECDH).keyPairGenerator(EC.Curve.P256).generateKey() }
    val point = providerCall(::sealingFailed) { pair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW.Compressed) }
    return InMemoryDeviceKeyStore.SealingHalves(PersonaSealingKey(point), pair.privateKey)
}

private fun sealingFailed(failureClass: String) =
    IllegalStateException("kuilt-identity: the platform provider failed to make a P-256 sealing key ($failureClass)")
