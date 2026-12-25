@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.algorithms.EC
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.IndexedDbDurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.JsAny
import kotlin.time.Clock

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.WebCryptoDeviceKeyStore")

/**
 * This device's key store in a browser: a WebCrypto P-256 key made **non-extractable**, so the page can
 * ask it to sign and can never read its private half, kept in IndexedDB beside the grants.
 *
 * The key pair is the `CryptoKeyPair` WebCrypto made, stored as it is: IndexedDB keeps a `CryptoKey` by
 * structured clone, private half and all, without the page ever seeing the bytes. Both live in one
 * database, `kuilt-identity-<appId>`, in its `kv` object store — the key pair under `device-key`, the
 * grants under `grants` through [IndexedDbDurableStore] — so clearing the site's data clears both and
 * the next visit is a new device. The name comes from the public half, which WebCrypto always lets the
 * page export: its raw point, compressed.
 *
 * Every tab of one browser profile on one origin shares the database and so is one device, which is
 * the point (spec Decided 30). Another profile, another browser or a private window is another device.
 *
 * ## Damage is replaced; a database that cannot answer is not
 *
 * A stored record that is not a usable key pair — not a pair of `CryptoKey`s, not ECDSA on P-256, a
 * private half that cannot sign or that could be exported, a public half that is not a P-256 point —
 * or whose private half does not sign for the name its public half gives, is overwritten with a new key,
 * with one warning in the log and no throw: the app carries on as a new device.
 *
 * Anything IndexedDB itself refuses throws [IllegalStateException] and writes nothing: a database a
 * newer page upgraded past this one (`VersionError`), a connection the browser is closing
 * (`InvalidStateError`), a full disk (`QuotaExceededError`), a browser with no IndexedDB here. So
 * does a record that is there and that the browser cannot deserialize: a `CryptoKey` wrapped by a key
 * the browser keeps elsewhere, on Apple platforms the keychain, while that one is out of reach. A
 * browser says so with a `result` of `null`, which kuilt never stores, or, in WebKit, by throwing
 * `DataCloneError` from `result`; both throw here and keep the record (#4349). Only a read that
 * **succeeds** and finds nothing under `device-key` means "no key yet". WebCrypto works the
 * same way: a fault exporting, decoding or importing the public half, or signing or verifying the
 * self-test, is WebCrypto failing, not the key, and throws too, keeping the key. Only a verify that
 * runs and answers `false` refuses the record. The grants
 * get the same rule from [IndexedDbDurableStore], whose failures are exceptions and whose `null` means
 * only "no record".
 *
 * ## Several stores, and several tabs
 *
 * Every call holds a mutex shared by every store over the same database in this page, and then the
 * browser's Web Lock of the same name, which every tab and worker of the origin shares. Both are read
 * afresh inside, so two stores, or two tabs opened at once on a first visit, are one device: the first
 * to make a key makes the only key, and neither loses the grants the other kept. Where the page has no
 * Web Locks (it is not a secure context, which also leaves it no WebCrypto) only the in-page mutex is
 * held. A store remembers the key it read, so a key another tab replaced afterwards is seen at the next
 * page load.
 *
 * Every IndexedDB connection is closed when the call that opened it returns, so this store holds none
 * between calls. The connections that read and write the key pair also close themselves when another
 * tab asks to upgrade the database. The grants connection, opened through [IndexedDbDurableStore], does
 * not, so a newer page's upgrade can wait out one grants call.
 *
 * ## Persona keys
 *
 * The same database keeps this device's persona keys: one record per handle,
 * under `persona-key/<handle>` in the same `kv` object store. A record holds a non-extractable ECDSA
 * P-256 key pair that signs, a non-extractable ECDH P-256 key pair whose public half is the
 * [PersonaDeviceKey.sealingKey], and the key's chain head: its last seq, the hash of that statement's
 * layout and its wire form. [PersonaDeviceKey.signNext] writes the head into that one record, in one
 * readwrite transaction, so a profile restored from backup rewinds key and head together.
 *
 * Every persona write, the new record, each head and each forget, opens its transaction with
 * `durability: 'strict'`, and so does every other write to the database: the device key's put and
 * delete, and the grants record through [IndexedDbDurableStore]. A readwrite transaction is `relaxed`
 * by default in every current browser, and then `complete` fires before the bytes reach the disk: a
 * power cut after `signNext` returned could roll the head back, and the next statement would fork the
 * chain. Strict makes `complete` wait for the flush. No test here can tell the two apart; the
 * conformance suite says as much. `WebCryptoStrictDurabilityTest` pins only that each write asks.
 *
 * `signNext` holds an in-page mutex and then the Web Lock [personaLockName] names, one per handle, so
 * every tab and worker of the origin takes one seq at a time per key, and two keys sign side by side.
 * Its write first checks, in the same transaction, that the record still holds the head it read: a key
 * forgotten, or a record restored, while it composed and signed makes the call throw rather than write
 * over it. A key copied into another browser profile is a second replica the lock cannot reach; its
 * statements fork, and the persona raises an alert rather than losing the key.
 *
 * A persona record is never overwritten for damage, as the device key is: a record that is not a usable
 * pair of key pairs, whose signing key fails the self-test, or that the browser cannot deserialize,
 * makes [personaKey] throw [IllegalStateException] and stays as it is, since a persona key cannot be
 * made again. [PersonaDeviceKey.lastSigned] and [PersonaDeviceKey.signNext] throw the same for a
 * record that does not deserialize. A database that does not open, a connection that drops during a call,
 * a listing that fails and a handle's Web Lock the browser refuses say nothing about one key, and throw
 * [PersonaKeyStoreUnavailableException] (#4411, #4463), with nothing written. [forget] erases
 * every persona record with the device key and the grants; [forgetPersonaKey] erases one.
 *
 * ## Changing the record means changing the version
 *
 * A change to what the `device-key`, `grants` or `persona-key/<handle>` record holds must bump the
 * IndexedDB version the database is opened at. A tab still running the old code then gets a
 * `VersionError`, which throws and keeps the key, rather than reading the new shape as damage and
 * overwriting it, or a persona record as no head. Every connection opens
 * version 1 today, the grants one inside [IndexedDbDurableStore] included, which takes no version, so
 * the bump has to reach that one too.
 *
 * @param database the IndexedDB database the key pair and the grants are kept in.
 * @param grantMedium how a call reaches the grants record; the real one opens [database] through
 *   [IndexedDbDurableStore]. A seam only so the conformance suite can make the grants record
 *   unreadable without touching the key.
 * @param inPage the in-page mutex every call holds outside the Web Lock. Production shares one per
 *   [database] through the secondary constructor; a test hands two stores two mutexes, so that only
 *   the Web Lock stands between them, as it does between two tabs.
 * @param beforeKeyIsMade called each time this store is about to make a key, and at no other time:
 *   the conformance suite's gate.
 * @param personaLocks the in-page mutexes [PersonaDeviceKey.signNext] holds outside each handle's Web
 *   Lock. Production shares [InPageLocks.SHARED]; a test hands two stores two, as [inPage] does.
 * @param headWriteRig the tests' hold on each head write: aborting one, or holding back its outcome.
 *   Production's is [HeadWriteRig.None].
 * @param clock what a kept grant's [Grant.notAfter] is judged by ([DeviceKeyStore.keepGrant]): the
 *   system clock, or a test's.
 */
internal class WebCryptoDeviceKeyStore(
    private val database: String,
    private val grantMedium: GrantMedium,
    private val inPage: Mutex,
    private val beforeKeyIsMade: suspend () -> Unit,
    private val personaLocks: InPageLocks = InPageLocks.SHARED,
    private val headWriteRig: HeadWriteRig = HeadWriteRig.None,
    private val clock: Clock = Clock.System,
) : DeviceKeyStore {
    /** A store holding the mutex every store over [database] in this page shares, reading [clock]. */
    constructor(database: String, grantMedium: GrantMedium, clock: Clock = Clock.System, beforeKeyIsMade: suspend () -> Unit) :
        this(database, grantMedium, mutexFor(database), beforeKeyIsMade, clock = clock)

    /** Read and written only inside [exclusively] or as a plain read: wasmJs runs one thread per page. */
    private var key: DeviceKey? = null

    /** Guarded by [inPage]: one warning per store for an unreadable grants record. */
    private var warnedAboutGrants = false

    override suspend fun deviceKey(): DeviceKey = key ?: exclusively { key ?: readOrMake().also { key = it } }

    override suspend fun grants(): List<Grant> = exclusively { grantMedium.use { readGrants(it).grants } }

    /**
     * Under the in-page mutex and the Web Lock: rewrites the grants record to the passes [keep] keeps, or
     * deletes it when none is kept, then deletes every persona record not kept, then the key pair, each
     * in its own IndexedDB transaction that has reached `complete` before the next starts, which is the
     * commit [IndexedDbDurableStore.write] waits for too; then drops the key this store read. A record
     * already gone is deleted again without complaint, so a second forget passes. Which passes name the
     * device key is read from the database afresh: a pair that fails its read-back keeps no pass.
     */
    override suspend fun forget(keep: Set<KeptPersona>): Unit = forgettingDevice {
        exclusively {
            grantMedium.use { grants ->
                val kept = if (keep.isEmpty()) StoredGrants.EMPTY else readGrants(grants).keptThrough(keep, erasedKey())
                if (kept.isEmpty) grants.delete(GRANTS) else grants.write(GRANTS, kept.encode())
            }
            forgetEveryPersonaKey(keep.flatMap { it.handles }.toSet())
            idbCall<Unit>("deleting the device key") { onSuccess, onError ->
                idbPutValue(database, DEVICE_KEY, null, { onSuccess(Unit) }, onError)
            }
            key = null
        }
    }

    override suspend fun keepGrant(grant: Grant): Unit = keep(grant, fresh = false)

    @IdentityInternalApi
    override suspend fun keepFreshGrant(grant: Grant): Unit = keep(grant, fresh = true)

    private suspend fun keep(grant: Grant, fresh: Boolean): Unit = exclusively {
        grantMedium.use { grants ->
            val current = readGrants(grants)
            val next = current.keeping(grant, clock.now().toEpochMilliseconds(), fresh)
            if (next !== current) grants.write(GRANTS, next.encode())
        }
    }

    override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>): Unit = exclusively {
        grantMedium.use { grants ->
            val current = readGrants(grants)
            val next = current.forgetting(persona, keys)
            if (next !== current) grants.write(GRANTS, next.encode())
        }
    }

    // ── Persona keys ──────────────────────────────────────────────────────────

    override suspend fun newPersonaKey(): PersonaDeviceKey {
        val signing = generateKeyPair()
        val id = nameOf(publicKeyOf(signing)) ?: throw IllegalStateException(
            "kuilt-identity: WebCrypto made a P-256 key whose public half is not a P-256 point",
        )
        val sealing = cryptoCall<JsAny>("generating a P-256 sealing key") { onSuccess, onError -> subtleGenerateSealingPair(onSuccess, onError) }
        val sealingPoint = compressedPointOf(publicKeyOf(sealing)) ?: throw IllegalStateException(
            "kuilt-identity: WebCrypto made a P-256 sealing key whose public half is not a P-256 point",
        )
        val handle = PersonaKeyHandle.random()
        personaCall<Unit>("keeping a new persona key") { onSuccess, onNoDatabase, onError ->
            idbAddValue(database, recordKey(handle), newPersonaRecord(signing, sealing), { onSuccess(Unit) }, onNoDatabase, onError)
        }
        return WebCryptoPersonaKey(handle, WebCryptoDeviceKey(id, privateKeyOf(signing)), PersonaSealingKey(sealingPoint))
    }

    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
        val stored = readPersonaRecord(handle) ?: return null
        if (!isPersonaRecord(stored)) throw damaged(handle, "it is not a persona key record")
        val signing = when (val read = readBack(signingPairOf(stored))) {
            is WebCryptoRead.Usable -> read.key
            is WebCryptoRead.Refused -> throw damaged(handle, "its signing key: ${read.reason}")
        }
        val sealingPair = sealingPairOf(stored)
        if (!isUsableSealingPair(sealingPair)) {
            throw damaged(handle, "its sealing key is not a non-extractable ECDH P-256 key pair that may derive bits")
        }
        val sealing = compressedPointOf(publicKeyOf(sealingPair))
            ?: throw damaged(handle, "its sealing key's public half is not an uncompressed P-256 point")
        return WebCryptoPersonaKey(handle, signing, PersonaSealingKey(sealing))
    }

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
        val keys = listPersonaRecords("listing the persona keys")
        return keys.split('\n').filter { it.isNotEmpty() }.mapNotNull { key ->
            val value = key.removePrefix(PERSONA_KEY_PREFIX)
            if (HANDLE.matches(value)) {
                PersonaKeyHandle(value)
            } else {
                null.also { logger.warn { "kuilt-identity: IndexedDB database \"$database\" holds \"$key\", which names no persona key; it is left alone" } }
            }
        }
    }

    /**
     * Deletes [handle]'s record in one strictly durable transaction that has reached `complete` before
     * this returns. Takes no lock: a [PersonaDeviceKey.signNext] in flight on the handle finds the record
     * gone when it comes to write its head, and throws rather than writing it back.
     */
    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
        personaCall<Unit>("forgetting persona key ${handle.value}") { onSuccess, onNoDatabase, onError ->
            idbDeleteStrictly(database, recordKey(handle), { onSuccess(Unit) }, onNoDatabase, onError)
        }
    }

    /**
     * Deletes every record under the persona key prefix but those of the handles in [keep], a damaged
     * one and one that names no handle included, each in one strictly durable transaction that has
     * reached `complete`. Never reads a record. Like [forgetPersonaKey] it takes no Web Lock: a [PersonaDeviceKey.signNext] in flight
     * finds its record gone when it comes to write its head, and throws.
     */
    private suspend fun forgetEveryPersonaKey(keep: Set<PersonaKeyHandle>) {
        val keys = listPersonaRecords("listing the persona keys to forget them")
        val kept = keep.map { recordKey(it) }.toSet()
        keys.split('\n').filter { it.isNotEmpty() && it !in kept }.forEach { key ->
            personaCall<Unit>("forgetting $key") { onSuccess, onNoDatabase, onError ->
                idbDeleteStrictly(database, key, { onSuccess(Unit) }, onNoDatabase, onError)
            }
        }
    }

    /** Every persona record's key, joined by newlines. Any failure to list them is the store's. */
    private suspend fun listPersonaRecords(doing: String): String = personaCall(doing) { onSuccess, onNoDatabase, _ ->
        idbKeysWithPrefix(database, PERSONA_KEY_PREFIX, onSuccess, onError = onNoDatabase)
    }

    /** [handle]'s record, or `null` when there is none. A record the browser cannot deserialize throws. */
    private suspend fun readPersonaRecord(handle: PersonaKeyHandle): JsAny? =
        when (val stored = readPersona(database, recordKey(handle), "reading persona key ${handle.value}")) {
            StoredRecord.Absent -> null
            is StoredRecord.Present -> stored.value
            is StoredRecord.Undeserializable -> throw damaged(handle, "the browser cannot deserialize it (${stored.reason})")
        }

    /** The head [stored] keeps, or `null` before the first statement. */
    private fun headOf(handle: PersonaKeyHandle, stored: JsAny): PersonaHead? {
        if (!isPersonaRecord(stored)) throw damaged(handle, "it is not a persona key record")
        val seq = recordSeq(stored).toLongOrNull() ?: throw damaged(handle, "its seq is not a number")
        if (seq == 0L) return null
        val hash = recordHash(stored) ?: throw damaged(handle, "it has a seq and no hash")
        val wire = recordWire(stored) ?: throw damaged(handle, "it has a seq and no statement")
        return PersonaHead(seq, StatementHash(hash.toByteArray()), wire)
    }

    private fun recordKey(handle: PersonaKeyHandle): String = PERSONA_KEY_PREFIX + handle.value

    private fun damaged(handle: PersonaKeyHandle, reason: String) = IllegalStateException(
        "kuilt-identity: the persona key under handle ${handle.value} in IndexedDB database \"$database\" cannot be used: " +
            "$reason. It is kept as it is, never overwritten.",
    )

    /** A key's head as its record keeps it: the last seq, that layout's hash, and the wire, still a `Uint8Array`. */
    private class PersonaHead(val seq: Long, val hash: StatementHash, val wire: JsAny)

    /**
     * One handle's key as this store hands it out. It signs with [signer]'s `CryptoKey`; its head is
     * always read from IndexedDB, so every object for one handle, in any tab, agrees.
     */
    private inner class WebCryptoPersonaKey(
        override val handle: PersonaKeyHandle,
        private val signer: WebCryptoDeviceKey,
        override val sealingKey: PersonaSealingKey,
    ) : PersonaDeviceKey {
        override val id: DidKey get() = signer.id

        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = signer.sign(message)

        override suspend fun lastSigned(): ByteArray? {
            val stored = readPersonaRecord(handle) ?: return null
            return headOf(handle, stored)?.wire?.toByteArray()
        }

        /**
         * Holds the handle's in-page lock and then its Web Lock, which every tab and worker of the origin
         * shares, so one call at a time per key across the whole browser profile. The head is read
         * inside, and written back in one transaction that first checks the stored head is still the one
         * read: a key forgotten, or a profile restored, while this call composed and signed makes the
         * write, and so the call, fail rather than write over it.
         *
         * A caller cancelled once that write is issued still waits, with the lock held, for IndexedDB to
         * decide it. A committed head returns its statement, and the cancellation lands at the caller's
         * next suspension; a refused one throws. So a cancellation never leaves the head moved past a
         * statement nobody was given.
         */
        override suspend fun signNext(
            compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
            wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
        ): SignedNext {
            val lock = personaLockName(database, handle)
            return personaLocks.mutex(lock).withLock {
                withWebLock(lock, { PersonaKeyStoreUnavailableException(it) }) {
                    val stored = readPersonaRecord(handle) ?: throw forgotten()
                    val head = headOf(handle, stored)
                    val seq = (head?.seq ?: 0L) + 1
                    check(seq > 0) { "kuilt-identity: persona key ${handle.value} has signed its last seq" }
                    val layout = compose(seq, head?.hash).copyOf()
                    val signature = signer.asStatementSigner().sign(layout)
                    val bytes = wire(layout.copyOf(), signature)
                    // Shielded: once the transaction is issued, IndexedDB decides it whether or not this
                    // caller is cancelled. Waiting for that answer, with the Web Lock still held, is what
                    // lets the call return a statement whose head committed, or throw with none stored.
                    withContext(NonCancellable) { keepHead(seq, head, layout, bytes) }
                    SignedNext(layout, signature)
                }
            }
        }

        /** Writes the head after [head] in one transaction, and waits for IndexedDB to decide it. */
        private suspend fun keepHead(seq: Long, head: PersonaHead?, layout: ByteArray, bytes: ByteArray) {
            personaCall<Unit>("keeping persona key ${handle.value}'s head") { onSuccess, onNoDatabase, onError ->
                idbReplaceHead(
                    database,
                    recordKey(handle),
                    expectedSeq = (head?.seq ?: 0L).toString(),
                    expectedHash = head?.hash?.bytes?.toUint8Array(),
                    seq = seq.toString(),
                    hash = StatementHash.of(layout).bytes.toUint8Array(),
                    wire = bytes.toUint8Array(),
                    abort = headWriteRig.abort(),
                    onComplete = { headWriteRig.settle { onSuccess(Unit) } },
                    onNoDatabase = { error -> headWriteRig.settle { onNoDatabase(error) } },
                    onError = { error -> headWriteRig.settle { onError(error) } },
                )
            }
        }

        override fun toString(): String = "WebCryptoPersonaKey(${handle.value}, ${id.value})"

        private fun forgotten() = IllegalStateException("kuilt-identity: persona key ${handle.value} has been forgotten")
    }

    private suspend fun <T> exclusively(block: suspend () -> T): T = inPage.withLock { withWebLock(database, block = block) }

    /**
     * The key pair the database holds, as a forget keeping personas judges its passes by. Under both
     * locks. A record the browser cannot deserialize does not read back, so it keeps no pass.
     */
    private suspend fun erasedKey(): ErasedDeviceKey = when (val stored = readStored(database, DEVICE_KEY, "reading the device key to forget it")) {
        StoredRecord.Absent -> ErasedDeviceKey.None
        is StoredRecord.Undeserializable -> ErasedDeviceKey.Unreadable
        is StoredRecord.Present -> when (val read = readBack(stored.value)) {
            is WebCryptoRead.Usable -> ErasedDeviceKey.Known(read.key.id)
            is WebCryptoRead.Refused -> ErasedDeviceKey.Unreadable
        }
    }

    private suspend fun readOrMake(): DeviceKey = when (val stored = readStored(database, DEVICE_KEY, "reading the device key")) {
        StoredRecord.Absent -> make()
        is StoredRecord.Undeserializable -> throw IllegalStateException(
            "kuilt-identity: the device key in IndexedDB database \"$database\" is there and the browser cannot " +
                "deserialize it (${stored.reason}). It is kept as it is, never overwritten: a key the browser " +
                "wraps with one it keeps elsewhere reads again once that one is back.",
        )
        is StoredRecord.Present -> when (val read = readBack(stored.value)) {
            is WebCryptoRead.Usable -> read.key
            is WebCryptoRead.Refused -> make().also {
                logger.warn {
                    "kuilt-identity: the device key in IndexedDB database \"$database\" cannot be used: ${read.reason}. " +
                        "It is overwritten with a new key, so this device is a new device to every room it returns to."
                }
            }
        }
    }

    private suspend fun make(): DeviceKey {
        beforeKeyIsMade()
        val pair = generateKeyPair()
        val id = nameOf(publicKeyOf(pair)) ?: throw IllegalStateException(
            "kuilt-identity: WebCrypto made a P-256 key whose public half is not a P-256 point",
        )
        idbCall<Unit>("writing the device key") { onSuccess, onError ->
            idbPutValue(database, DEVICE_KEY, pair, { onSuccess(Unit) }, onError)
        }
        return WebCryptoDeviceKey(id, privateKeyOf(pair))
    }

    private suspend fun readGrants(grants: DurableStore): StoredGrants.Record {
        val record = grants.read(GRANTS) ?: return StoredGrants.EMPTY
        return StoredGrants.decode(record) ?: StoredGrants.EMPTY.also {
            if (!warnedAboutGrants) {
                warnedAboutGrants = true
                logger.warn {
                    "kuilt-identity: the grants kept in IndexedDB database \"$database\" cannot be read and are " +
                        "dropped; this device returns to each room as an ordinary admission until it is granted again."
                }
            }
        }
    }

    internal companion object {
        /** The record the key pair is kept under, in the database's `kv` object store. */
        const val DEVICE_KEY: String = "device-key"

        /** The [StoreKey] the grants record is kept under, beside the key pair. */
        val GRANTS: StoreKey = StoreKey("grants")

        private val registryLock = reentrantLock()

        /** One mutex per database for the life of the page; a handful of entries. */
        private val mutexes = HashMap<String, Mutex>()

        /** The Web Lock, and in-page lock, one persona key's [PersonaDeviceKey.signNext] holds. */
        fun personaLockName(database: String, handle: PersonaKeyHandle): String = "$database/$PERSONA_KEY_PREFIX${handle.value}"

        /** Where a persona key's record is kept, in the database's `kv` object store. */
        const val PERSONA_KEY_PREFIX: String = "persona-key/"

        fun mutexFor(database: String): Mutex = registryLock.withLock { mutexes.getOrPut(database) { Mutex() } }
    }
}

/**
 * One coroutine mutex per lock name, for the life of the page: the in-page half of a lock whose other
 * half is the Web Lock of the same name. Production shares [SHARED]; a test hands two stores two
 * registries, so that only the Web Lock stands between them, as it does between two tabs. One entry per
 * persona key this page has signed with, never removed: a handful.
 */
internal class InPageLocks {
    private val lock = reentrantLock()
    private val mutexes = HashMap<String, Mutex>()

    fun mutex(name: String): Mutex = lock.withLock { mutexes.getOrPut(name) { Mutex() } }

    companion object {
        val SHARED: InPageLocks = InPageLocks()
    }
}

/**
 * A test's hold on a [WebCryptoDeviceKeyStore]'s head writes. Production's is [None], which aborts
 * nothing and delivers every outcome at once.
 */
internal interface HeadWriteRig {
    /** Asked once per head write: `true` aborts that transaction after its put is issued. */
    fun abort(): Boolean

    /**
     * Given the delivery of a head write's outcome, once IndexedDB has decided it: the rig calls
     * [deliver] when it pleases, so a test can hold a write that has committed and not yet reported.
     */
    fun settle(deliver: () -> Unit)

    object None : HeadWriteRig {
        override fun abort(): Boolean = false

        override fun settle(deliver: () -> Unit): Unit = deliver()
    }
}

/** A persona key handle as a record key carries it. */
private val HANDLE = Regex("[0-9a-f]{32}")

/** How a [WebCryptoDeviceKeyStore] call reaches the grants record: open, run [use]'s block, close. */
internal interface GrantMedium {
    suspend fun <T> use(block: suspend (DurableStore) -> T): T
}

/** The real [GrantMedium]: [database] through [IndexedDbDurableStore], one connection per call. */
internal class IndexedDbGrantMedium(private val database: String) : GrantMedium {
    override suspend fun <T> use(block: suspend (DurableStore) -> T): T {
        val store = IndexedDbDurableStore.open(database)
        try {
            return block(store)
        } finally {
            store.close()
        }
    }
}

/**
 * What a stored record turned out to be. [readBack] answers [Refused] only for what the record holds;
 * an IndexedDB or WebCrypto call that fails throws.
 */
internal sealed interface WebCryptoRead {
    class Usable(val key: WebCryptoDeviceKey) : WebCryptoRead

    /** Not a usable key, and [reason] says why in words that carry no key material. */
    class Refused(val reason: String) : WebCryptoRead {
        override fun toString(): String = "Refused($reason)"
    }
}

/**
 * The key [stored] holds, checked as a key this store would have made and against the name its own
 * public half gives — never one derived from the private half: sign [SELF_TEST] with the private half
 * and verify it under the name, through the point [decompress] computes from the name, so through the
 * on-curve check every other device applies to it.
 *
 * Refused: a record that is not a pair of ECDSA P-256 `CryptoKey`s with a non-extractable private half
 * that may sign and an exportable public half; a public half whose raw export is not an uncompressed
 * point, or a name whose point is not on P-256; and a signature WebCrypto, having run, says does not
 * verify. Thrown: WebCrypto failing to export, decode or import the public half, to sign, or to verify,
 * which says nothing about the record. [DidKey.verify] is not the check here for that reason: it
 * answers `false` for a provider that failed, and a store that read that `false` as a bad key would
 * overwrite a good one on a transient browser fault.
 */
internal suspend fun readBack(stored: JsAny): WebCryptoRead {
    if (!isUsableKeyPair(stored)) {
        return WebCryptoRead.Refused("it is not a non-extractable ECDSA P-256 key pair that may sign")
    }
    val id = nameOf(publicKeyOf(stored))
        ?: return WebCryptoRead.Refused("its public half is not an uncompressed P-256 point")
    val point = decompress(id.compressedPoint())
        ?: return WebCryptoRead.Refused("its name, ${id.value}, is not a point on P-256")
    val key = WebCryptoDeviceKey(id, privateKeyOf(stored))
    val signature = key.sign(SELF_TEST)
    val named = cryptoCall<JsAny>("importing the public key its name gives") { onSuccess, onError ->
        subtleImportRawPublicKey(point.toUint8Array(), onSuccess, onError)
    }
    val verifies = cryptoCall<Boolean>("verifying the self-test") { onSuccess, onError ->
        subtleVerify(named, signature.toUint8Array(), SELF_TEST.toUint8Array(), onSuccess, onError)
    }
    if (!verifies) {
        return WebCryptoRead.Refused("its private half does not sign for the name its public half gives, ${id.value}")
    }
    return WebCryptoRead.Usable(key)
}

/**
 * The `did:key` [publicKey] names: its raw `0x04 ‖ x ‖ y` export, decoded and compressed through
 * cryptography-kotlin. `null` only when the export is not 65 bytes led by `0x04`, which is what the
 * record holds.
 *
 * @throws IllegalStateException when WebCrypto cannot export the public half, or the decoder fails on
 *   the point it exported: a `CryptoKey` holds a point WebCrypto already accepted, so a refusal there is
 *   WebCrypto failing, not the record.
 */
internal suspend fun nameOf(publicKey: JsAny): DidKey? = compressedPointOf(publicKey)?.let(DidKey::ofCompressedPoint)

/**
 * The 33-byte compressed point of [publicKey], an ECDSA or ECDH P-256 public key: its raw export,
 * decoded and compressed through cryptography-kotlin. `null` and throws as [nameOf].
 */
internal suspend fun compressedPointOf(publicKey: JsAny): ByteArray? {
    val raw = cryptoCall<JsAny>("exporting the public key") { onSuccess, onError -> subtleExportRaw(publicKey, onSuccess, onError) }
        .toByteArray()
    if (raw.size != UNCOMPRESSED_POINT_BYTES || raw[0] != UNCOMPRESSED) return null
    val ecdsa = algorithms().ecdsa
    val compressed = try {
        ecdsa.publicKeyDecoder(EC.Curve.P256).decodeFromByteArray(EC.PublicKey.Format.RAW, raw)
            .encodeToByteArray(EC.PublicKey.Format.RAW.Compressed)
    } catch (e: CancellationException) {
        // My own cancellation propagates; one the provider minted while this job is alive is WebCrypto
        // failing, like every other failure below.
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("kuilt-identity: WebCrypto failed decoding a public key (${e::class.simpleName})")
    } catch (e: Error) {
        throw e
    } catch (e: Throwable) {
        // Throwable, not Exception: a WebCrypto rejection arrives on wasmJs as a bare JsException.
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("kuilt-identity: WebCrypto failed decoding a public key (${e::class.simpleName})")
    }
    return compressed
}

/**
 * A key WebCrypto holds and will not hand over: it signs through `crypto.subtle.sign`, whose ECDSA
 * output is already the 64-byte raw `r ‖ s` [DeviceKey.sign] promises. Holds a `CryptoKey`, never key
 * bytes.
 */
internal class WebCryptoDeviceKey(override val id: DidKey, internal val privateKey: JsAny) : DeviceKey {
    @IdentityInternalApi
    override suspend fun sign(message: ByteArray): ByteArray {
        val signature = cryptoCall<JsAny>("signing") { onSuccess, onError ->
            subtleSign(privateKey, message.toUint8Array(), onSuccess, onError)
        }.toByteArray()
        check(signature.size == RAW_SIGNATURE_BYTES) {
            "kuilt-identity: WebCrypto returned a ${signature.size}-byte ECDSA signature, not raw r ‖ s"
        }
        return signature
    }

    override fun toString(): String = "WebCryptoDeviceKey(${id.value})"
}

/**
 * This device's key store in the browser: a non-extractable WebCrypto key in the IndexedDB database
 * `kuilt-identity-<appId>`, with the grants beside it. Opening it again with the same [appId] after a
 * reload is the same device, and so is every tab of the origin; calling it twice gives two stores that
 * are one device.
 *
 * The private half cannot leave the browser: WebCrypto made it non-extractable, so no script on the
 * page, this library's included, can export it, and a browser does not sync IndexedDB between
 * machines. Clearing the site's data deletes the key, and the next visit is a new device.
 *
 * A damaged record is overwritten with a new key, with a warning, and the app carries on as a new
 * device. An IndexedDB that cannot answer right now — a database a newer page upgraded, a closing
 * connection, a full disk — a key that is there and that the browser cannot deserialize, or a
 * WebCrypto call that rejects makes [DeviceKeyStore.deviceKey] throw [IllegalStateException] and
 * keeps the key.
 *
 * Needs a secure context (`https:` or `localhost`), where WebCrypto and Web Locks exist; elsewhere the
 * first [DeviceKeyStore.deviceKey] throws [IllegalStateException]. Works in a page and in a worker.
 * Nothing touches IndexedDB until the first call.
 *
 * @param appId one segment naming the app: letters, digits, `.`, `_` and `-`, and neither `.` nor `..`,
 *   the same rule as every other platform's `platform`, so one id works everywhere.
 * @throws IllegalArgumentException when [appId] is not one such segment.
 */
public fun DeviceKeyStore.Companion.platform(appId: String): DeviceKeyStore {
    require(APP_ID.matches(appId) && appId != "." && appId != "..") {
        "appId must be one segment of letters, digits, '.', '_' and '-', and not '.' or '..': \"$appId\""
    }
    val database = "kuilt-identity-$appId"
    return WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) {}
}

private val APP_ID = Regex("[A-Za-z0-9._-]+")

/** What the self-test signs: fixed, since it proves only that the key signs for its name. */
private val SELF_TEST = "kuilt-identity device-key self-test".encodeToByteArray()

private const val UNCOMPRESSED_POINT_BYTES = 65
private const val UNCOMPRESSED: Byte = 0x04
private const val RAW_SIGNATURE_BYTES = 64

/** A new non-extractable P-256 signing pair, as WebCrypto's `CryptoKeyPair`. */
internal suspend fun generateKeyPair(): JsAny =
    cryptoCall<JsAny>("generating a P-256 key") { onSuccess, onError -> subtleGenerateKeyPair(onSuccess, onError) }

// ── Awaiting the bridges ──────────────────────────────────────────────────────

/**
 * Runs an IndexedDB bridge and awaits its callback. A failure throws [IllegalStateException] carrying
 * the DOM error's name and message: text about the database, never key material.
 */
internal suspend fun <T> idbCall(doing: String, start: (onSuccess: (T) -> Unit, onError: (String) -> Unit) -> Unit): T {
    val result = CompletableDeferred<T>()
    start({ result.complete(it) }, { result.completeExceptionally(IllegalStateException("kuilt-identity: IndexedDB failed $doing ($it)")) })
    return result.await()
}

/**
 * [idbCall] for a persona key call that must tell the database's failure from a record's: a failure the
 * bridge hands to `onNoDatabase` throws [PersonaKeyStoreUnavailableException] with the same text. The
 * database is where every persona key is, so a database that does not open, opens no transaction, or drops
 * its connection part way, says nothing about one key.
 */
private suspend fun <T> personaCall(
    doing: String,
    start: (onSuccess: (T) -> Unit, onNoDatabase: (String) -> Unit, onError: (String) -> Unit) -> Unit,
): T {
    val result = CompletableDeferred<T>()
    start(
        { result.complete(it) },
        { result.completeExceptionally(PersonaKeyStoreUnavailableException("kuilt-identity: IndexedDB failed $doing ($it)")) },
        { result.completeExceptionally(IllegalStateException("kuilt-identity: IndexedDB failed $doing ($it)")) },
    )
    return result.await()
}

/**
 * What one read of a record found: no record, a value, or a record that is there and that the browser
 * cannot deserialize, which is neither of the others and never "no record".
 */
internal sealed interface StoredRecord {
    data object Absent : StoredRecord

    class Present(val value: JsAny) : StoredRecord

    /** [reason] is the browser's error, or says the record read back as `null`: text, never key material. */
    class Undeserializable(val reason: String) : StoredRecord
}

/** Reads [key] of [database] through [idbGetValue]. A failed IndexedDB call throws, as [idbCall] says. */
internal suspend fun readStored(database: String, key: String, doing: String): StoredRecord =
    idbCall(doing) { onSuccess, onError -> readInto(database, key, onSuccess, onNoDatabase = onError, onError) }

/** [readStored] for a persona key's record: a database that does not open throws as [personaCall] says. */
private suspend fun readPersona(database: String, key: String, doing: String): StoredRecord =
    personaCall(doing) { onSuccess, onNoDatabase, onError -> readInto(database, key, onSuccess, onNoDatabase, onError) }

private fun readInto(
    database: String,
    key: String,
    onSuccess: (StoredRecord) -> Unit,
    onNoDatabase: (String) -> Unit,
    onError: (String) -> Unit,
) = idbGetValue(
    database,
    key,
    onSuccess = { found -> onSuccess(found?.let(StoredRecord::Present) ?: StoredRecord.Absent) },
    onUndeserializable = { reason -> onSuccess(StoredRecord.Undeserializable(reason)) },
    onNoDatabase = onNoDatabase,
    onError = onError,
)

/**
 * Runs a WebCrypto bridge and awaits its callback. A failure throws [IllegalStateException] carrying
 * only the DOM error's name, as every provider call in this module does.
 */
private suspend fun <T> cryptoCall(doing: String, start: (onSuccess: (T) -> Unit, onError: (String) -> Unit) -> Unit): T {
    val result = CompletableDeferred<T>()
    start({ result.complete(it) }, { result.completeExceptionally(IllegalStateException("kuilt-identity: WebCrypto failed $doing ($it)")) })
    return result.await()
}

/**
 * Runs [block] holding the Web Lock [name], which every tab and worker of the origin shares, or holds
 * nothing where the page has no Web Locks. The lock is released when [block] returns or throws, and
 * a lock granted after this coroutine was cancelled is released at once rather than held forever. A
 * request the browser refuses throws what [failed] makes of the text, with [block] not run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun <T> withWebLock(
    name: String,
    failed: (message: String) -> Throwable = { IllegalStateException(it) },
    block: suspend () -> T,
): T {
    val held = CompletableDeferred<JsAny?>()
    webLockRequest(
        name,
        onHeld = { release -> if (!held.complete(release)) release?.let(::callRelease) },
        onError = { held.completeExceptionally(failed("kuilt-identity: the Web Lock \"$name\" failed ($it)")) },
    )
    val release = try {
        held.await()
    } catch (e: CancellationException) {
        // Cancelled first, so a lock granted later finds `complete` refused and releases itself in onHeld;
        // granted already, the release is ours to call.
        held.cancel()
        if (held.isCompleted && !held.isCancelled) held.getCompleted()?.let(::callRelease)
        throw e
    }
    try {
        return block()
    } finally {
        release?.let(::callRelease)
    }
}

// ── Bridges ───────────────────────────────────────────────────────────────────
//
// Every call that can throw synchronously sits inside a try/catch that hands the error to `onError`: a
// JS throw left to cross the bridge would arrive as a JsException, which is not an Exception (#3143).
// So does every read of a request's `result` inside an event handler, where a throw would end the
// handler with no callback run (#4349); `idbGetValue` hands that one to `onUndeserializable`.
// Every IndexedDB connection is closed before its callback runs, and on another tab's upgrade.
// In each persona key write, `lost` says whether the connection dropped: it opens no other transaction. It is asked before the bridge closes the connection itself.

/**
 * Reads [key]: [onSuccess] with the value, or with `null` where there is no record (`undefined`);
 * [onUndeserializable] where the record is there and the browser cannot deserialize it, which it says
 * with a `result` of `null`, never stored here, or by throwing from `result`, as WebKit does with
 * `DataCloneError`; [onNoDatabase] where the database does not open, or opens no
 * transaction; [onError] where the read of this record fails.
 *
 * A browser can close a connection while a read is under way, and that is the database's failure, not the
 * record's (#4463). The read then fails with `AbortError`, which is about its transaction and never about the
 * record, or in WebKit with the `UnknownError` that a value it cannot read from disk also gives. So any other error is put to the same connection: it is asked for
 * the key alone, without the value. An answer makes it the record's failure ([onError]); none makes it the
 * database's ([onNoDatabase]).
 *
 * A throw from `result` left uncaught would end the
 * event handler with no callback run and the connection open, and the caller would wait for ever
 * (#4349). It is caught instead, so no timeout bounds the read: IndexedDB always fires `success` or
 * `error` on a get, and a timeout could only turn a slow read into a failure.
 */
@JsFun(
    """
    (dbName, key, onSuccess, onUndeserializable, onNoDatabase, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) { onNoDatabase(describe(e)); return; }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
        };
        req.onerror = (e) => onNoDatabase(e.target.error ? describe(e.target.error) : 'open error');
        req.onblocked = () => {};
        req.onsuccess = (e) => {
            const db = e.target.result;
            db.onversionchange = () => db.close();
            let get;
            try {
                get = db.transaction('kv', 'readonly').objectStore('kv').get(key);
            } catch (err) { db.close(); onNoDatabase(describe(err)); return; }
            get.onsuccess = (ev) => {
                let v;
                try {
                    v = ev.target.result;
                } catch (err) { db.close(); onUndeserializable(describe(err)); return; }
                db.close();
                if (v === undefined) onSuccess(null);
                else if (v === null) onUndeserializable('the record reads back as null');
                else onSuccess(v);
            };
            get.onerror = (ev) => {
                const error = ev.target.error, why = error ? describe(error) : 'get error';
                const settle = (answer) => { db.close(); answer(why); };
                if (error && error.name === 'AbortError') { settle(onNoDatabase); return; }
                try {
                    const alive = db.transaction('kv', 'readonly').objectStore('kv').getKey(key);
                    alive.onsuccess = () => settle(onError);
                    alive.onerror = () => settle(onNoDatabase);
                } catch (closed) { settle(onNoDatabase); }
            };
        };
    }
    """,
)
internal external fun idbGetValue(
    dbName: String,
    key: String,
    onSuccess: (JsAny?) -> Unit,
    onUndeserializable: (String) -> Unit,
    onNoDatabase: (String) -> Unit,
    onError: (String) -> Unit,
)

/**
 * Stores [value] under [key], or deletes it where [value] is `null`, calling [onComplete] once the
 * transaction commits. The transaction is opened with `durability: 'strict'`, so the commit is the flush.
 */
@JsFun(
    """
    (dbName, key, value, onComplete, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) { onError(describe(e)); return; }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
        };
        req.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'open error');
        req.onsuccess = (e) => {
            const db = e.target.result;
            db.onversionchange = () => db.close();
            try {
                const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
                tx.oncomplete = () => { db.close(); onComplete(); };
                tx.onerror = (ev) => { db.close(); onError(ev.target.error ? describe(ev.target.error) : 'put error'); };
                tx.onabort = (ev) => { db.close(); onError(ev.target.error ? describe(ev.target.error) : 'put aborted'); };
                if (value === null) tx.objectStore('kv').delete(key); else tx.objectStore('kv').put(value, key);
            } catch (err) { db.close(); onError(describe(err)); }
        };
    }
    """,
)
internal external fun idbPutValue(dbName: String, key: String, value: JsAny?, onComplete: () -> Unit, onError: (String) -> Unit)

@JsFun(
    """
    (onSuccess, onError) => {
        try {
            crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign', 'verify'])
                .then((pair) => onSuccess(pair), (e) => onError(e && e.name ? e.name : String(e)));
        } catch (e) { onError(e && e.name ? e.name : String(e)); }
    }
    """,
)
private external fun subtleGenerateKeyPair(onSuccess: (JsAny) -> Unit, onError: (String) -> Unit)

@JsFun(
    """
    (key, onSuccess, onError) => {
        try {
            crypto.subtle.exportKey('raw', key)
                .then((buffer) => onSuccess(new Uint8Array(buffer)), (e) => onError(e && e.name ? e.name : String(e)));
        } catch (e) { onError(e && e.name ? e.name : String(e)); }
    }
    """,
)
private external fun subtleExportRaw(key: JsAny, onSuccess: (JsAny) -> Unit, onError: (String) -> Unit)

@JsFun(
    """
    (key, data, onSuccess, onError) => {
        try {
            crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, key, data)
                .then((buffer) => onSuccess(new Uint8Array(buffer)), (e) => onError(e && e.name ? e.name : String(e)));
        } catch (e) { onError(e && e.name ? e.name : String(e)); }
    }
    """,
)
private external fun subtleSign(key: JsAny, data: JsAny, onSuccess: (JsAny) -> Unit, onError: (String) -> Unit)

/** Imports a 65-byte uncompressed P-256 point as an ECDSA public key that may verify. */
@JsFun(
    """
    (point, onSuccess, onError) => {
        try {
            crypto.subtle.importKey('raw', point, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['verify'])
                .then((key) => onSuccess(key), (e) => onError(e && e.name ? e.name : String(e)));
        } catch (e) { onError(e && e.name ? e.name : String(e)); }
    }
    """,
)
private external fun subtleImportRawPublicKey(point: JsAny, onSuccess: (JsAny) -> Unit, onError: (String) -> Unit)

/**
 * Whether [signature] verifies over [data] under [key]: [onSuccess] with WebCrypto's answer once the
 * verify has run, [onError] when it rejected, which is no answer at all.
 */
@JsFun(
    """
    (key, signature, data, onSuccess, onError) => {
        try {
            crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, key, signature, data)
                .then((ok) => onSuccess(ok === true), (e) => onError(e && e.name ? e.name : String(e)));
        } catch (e) { onError(e && e.name ? e.name : String(e)); }
    }
    """,
)
private external fun subtleVerify(key: JsAny, signature: JsAny, data: JsAny, onSuccess: (Boolean) -> Unit, onError: (String) -> Unit)

/**
 * Whether [value] is a key pair this store would have made: two `CryptoKey`s, ECDSA on P-256, an
 * exportable public half and a non-extractable private half that may sign.
 */
@JsFun(
    """
    (value) => {
        try {
            if (typeof CryptoKey === 'undefined' || value === null || typeof value !== 'object') return false;
            const pub = value.publicKey, priv = value.privateKey;
            if (!(pub instanceof CryptoKey) || !(priv instanceof CryptoKey)) return false;
            const p256 = (k) => k.algorithm && k.algorithm.name === 'ECDSA' && k.algorithm.namedCurve === 'P-256';
            return pub.type === 'public' && priv.type === 'private' && p256(pub) && p256(priv)
                && pub.extractable === true && priv.extractable === false && priv.usages.includes('sign');
        } catch (e) { return false; }
    }
    """,
)
private external fun isUsableKeyPair(value: JsAny): Boolean

// ── Persona key records ───────────────────────────────────────────────────────
//
// A persona key's record, under `persona-key/<handle>` in the `kv` object store, is one object:
// `{ signing, sealing, seq, hash, wire }`. `signing` is a non-extractable ECDSA P-256 `CryptoKeyPair`,
// `sealing` a non-extractable ECDH P-256 one; `seq` is the last seq as a decimal string, `"0"` before the
// first statement; `hash` the 32-byte SHA-256 of that statement's layout and `wire` its wire form, both
// `Uint8Array`s, or both `null` at seq 0. Every write of it is one put in one readwrite transaction.

/** A new non-extractable P-256 ECDH pair, as WebCrypto's `CryptoKeyPair`: a persona key's sealing key. */
@JsFun(
    """
    (onSuccess, onError) => {
        try {
            crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits'])
                .then((pair) => onSuccess(pair), (e) => onError(e && e.name ? e.name : String(e)));
        } catch (e) { onError(e && e.name ? e.name : String(e)); }
    }
    """,
)
private external fun subtleGenerateSealingPair(onSuccess: (JsAny) -> Unit, onError: (String) -> Unit)

/** A persona key's first record: both key pairs, and no head. */
@JsFun("(signing, sealing) => ({ signing: signing, sealing: sealing, seq: '0', hash: null, wire: null })")
private external fun newPersonaRecord(signing: JsAny, sealing: JsAny): JsAny

/**
 * Whether [value] has a persona key record's shape: two key pair objects and a consistent head. The key
 * pairs themselves are checked apart, by [readBack] and [isUsableSealingPair].
 */
@JsFun(
    """
    (value) => {
        try {
            if (value === null || typeof value !== 'object') return false;
            if (value.signing === null || typeof value.signing !== 'object') return false;
            if (value.sealing === null || typeof value.sealing !== 'object') return false;
            if (typeof value.seq !== 'string' || !/^(0|[1-9][0-9]{0,18})$/.test(value.seq)) return false;
            if (value.seq === '0') return value.hash === null && value.wire === null;
            return value.hash instanceof Uint8Array && value.hash.length === 32 && value.wire instanceof Uint8Array;
        } catch (e) { return false; }
    }
    """,
)
private external fun isPersonaRecord(value: JsAny): Boolean

/**
 * Whether [value] is a sealing pair this store would have made: two `CryptoKey`s, ECDH on P-256, an
 * exportable public half and a non-extractable private half that may derive bits.
 */
@JsFun(
    """
    (value) => {
        try {
            if (typeof CryptoKey === 'undefined' || value === null || typeof value !== 'object') return false;
            const pub = value.publicKey, priv = value.privateKey;
            if (!(pub instanceof CryptoKey) || !(priv instanceof CryptoKey)) return false;
            const p256 = (k) => k.algorithm && k.algorithm.name === 'ECDH' && k.algorithm.namedCurve === 'P-256';
            return pub.type === 'public' && priv.type === 'private' && p256(pub) && p256(priv)
                && pub.extractable === true && priv.extractable === false && priv.usages.includes('deriveBits');
        } catch (e) { return false; }
    }
    """,
)
private external fun isUsableSealingPair(value: JsAny): Boolean

@JsFun("(record) => record.signing")
private external fun signingPairOf(record: JsAny): JsAny

@JsFun("(record) => record.sealing")
private external fun sealingPairOf(record: JsAny): JsAny

@JsFun("(record) => record.seq")
private external fun recordSeq(record: JsAny): String

@JsFun("(record) => record.hash")
private external fun recordHash(record: JsAny): JsAny?

@JsFun("(record) => record.wire")
private external fun recordWire(record: JsAny): JsAny?

/**
 * Stores [value] under [key], which must hold nothing yet, calling [onComplete] once the transaction
 * commits, [onNoDatabase] where the database does not open or its connection drops, or [onError] where the
 * write fails.
 */
@JsFun(
    """
    (dbName, key, value, onComplete, onNoDatabase, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) { onNoDatabase(describe(e)); return; }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
        };
        req.onerror = (e) => onNoDatabase(e.target.error ? describe(e.target.error) : 'open error');
        req.onsuccess = (e) => {
            const db = e.target.result;
            db.onversionchange = () => db.close();
            const lost = () => {
                try { db.transaction('kv', 'readonly'); return false; } catch (closed) { return true; }
            };
            try {
                const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
                tx.oncomplete = () => { db.close(); onComplete(); };
                tx.onabort = () => { const gone = lost(); db.close(); (gone ? onNoDatabase : onError)(tx.error ? describe(tx.error) : 'add aborted'); };
                tx.objectStore('kv').add(value, key);
            } catch (err) { const gone = lost(); db.close(); (gone ? onNoDatabase : onError)(describe(err)); }
        };
    }
    """,
)
private external fun idbAddValue(
    dbName: String,
    key: String,
    value: JsAny,
    onComplete: () -> Unit,
    onNoDatabase: (String) -> Unit,
    onError: (String) -> Unit,
)

/**
 * Deletes [key], calling [onComplete] once the transaction has committed with strict durability,
 * [onNoDatabase] where the database does not open, opens no transaction, or drops its connection, or
 * [onError] where the delete fails.
 */
@JsFun(
    """
    (dbName, key, onComplete, onNoDatabase, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) { onNoDatabase(describe(e)); return; }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
        };
        req.onerror = (e) => onNoDatabase(e.target.error ? describe(e.target.error) : 'open error');
        req.onsuccess = (e) => {
            const db = e.target.result;
            db.onversionchange = () => db.close();
            const lost = () => {
                try { db.transaction('kv', 'readonly'); return false; } catch (closed) { return true; }
            };
            try {
                const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
                tx.oncomplete = () => { db.close(); onComplete(); };
                tx.onabort = () => { const gone = lost(); db.close(); (gone ? onNoDatabase : onError)(tx.error ? describe(tx.error) : 'delete aborted'); };
                tx.objectStore('kv').delete(key);
            } catch (err) { db.close(); onNoDatabase(describe(err)); }
        };
    }
    """,
)
private external fun idbDeleteStrictly(
    dbName: String,
    key: String,
    onComplete: () -> Unit,
    onNoDatabase: (String) -> Unit,
    onError: (String) -> Unit,
)

/**
 * Writes a new head into the persona key record under [key], in one readwrite transaction that first
 * reads the record and aborts unless it is still there with the head [expectedSeq] and [expectedHash].
 * The key pairs are carried over from the record read in that transaction. With [abort], the
 * transaction is aborted after the put is issued, so IndexedDB itself discards it: the test rig. A
 * database that does not open, or a connection that drops, goes to [onNoDatabase], any other failure to
 * [onError], and either way nothing was written.
 */
@JsFun(
    """
    (dbName, key, expectedSeq, expectedHash, seq, hash, wire, abort, onComplete, onNoDatabase, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        const same = (a, b) => {
            if (a === null || b === null) return a === b;
            if (!(a instanceof Uint8Array) || a.length !== b.length) return false;
            for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
            return true;
        };
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) { onNoDatabase(describe(e)); return; }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
        };
        req.onerror = (e) => onNoDatabase(e.target.error ? describe(e.target.error) : 'open error');
        req.onsuccess = (e) => {
            const db = e.target.result;
            db.onversionchange = () => db.close();
            const lost = () => {
                try { db.transaction('kv', 'readonly'); return false; } catch (closed) { return true; }
            };
            let why = null;
            try {
                const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
                const kv = tx.objectStore('kv');
                tx.oncomplete = () => { db.close(); onComplete(); };
                tx.onabort = () => {
                    const gone = why === null && lost();
                    db.close();
                    (gone ? onNoDatabase : onError)(why || (tx.error ? describe(tx.error) : 'head write aborted'));
                };
                const get = kv.get(key);
                get.onsuccess = () => {
                    let old;
                    try {
                        old = get.result;
                    } catch (err) {
                        why = describe(err);
                        tx.abort();
                        return;
                    }
                    if (old === undefined || old === null) {
                        why = 'NotFoundError: the persona key was forgotten while it signed';
                        tx.abort();
                        return;
                    }
                    if (old.seq !== expectedSeq || !same(old.hash === undefined ? null : old.hash, expectedHash)) {
                        why = 'InvalidStateError: the head moved while this key signed';
                        tx.abort();
                        return;
                    }
                    kv.put({ signing: old.signing, sealing: old.sealing, seq: seq, hash: hash, wire: wire }, key);
                    if (abort) {
                        why = 'AbortError: the head write was aborted (rigged)';
                        tx.abort();
                    }
                };
            } catch (err) { const gone = lost(); db.close(); (gone ? onNoDatabase : onError)(describe(err)); }
        };
    }
    """,
)
private external fun idbReplaceHead(
    dbName: String,
    key: String,
    expectedSeq: String,
    expectedHash: JsAny?,
    seq: String,
    hash: JsAny,
    wire: JsAny,
    abort: Boolean,
    onComplete: () -> Unit,
    onNoDatabase: (String) -> Unit,
    onError: (String) -> Unit,
)

/** Every key in [dbName]'s `kv` store that starts with [prefix], joined by newlines. */
@JsFun(
    """
    (dbName, prefix, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) { onError(describe(e)); return; }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
        };
        req.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'open error');
        req.onsuccess = (e) => {
            const db = e.target.result;
            db.onversionchange = () => db.close();
            let all;
            try {
                all = db.transaction('kv', 'readonly').objectStore('kv')
                    .getAllKeys(IDBKeyRange.bound(prefix, prefix + '￿'));
            } catch (err) { db.close(); onError(describe(err)); return; }
            all.onsuccess = (ev) => {
                db.close();
                onSuccess(ev.target.result.filter((k) => typeof k === 'string' && k.startsWith(prefix)).join('\n'));
            };
            all.onerror = (ev) => { db.close(); onError(ev.target.error ? describe(ev.target.error) : 'list error'); };
        };
    }
    """,
)
private external fun idbKeysWithPrefix(dbName: String, prefix: String, onSuccess: (String) -> Unit, onError: (String) -> Unit)

@JsFun("(pair) => pair.publicKey")
internal external fun publicKeyOf(pair: JsAny): JsAny

@JsFun("(pair) => pair.privateKey")
internal external fun privateKeyOf(pair: JsAny): JsAny

/**
 * Asks for the Web Lock [name] and calls [onHeld] with the function that releases it, or with `null`
 * at once where there are no Web Locks.
 */
@JsFun(
    """
    (name, onHeld, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const locks = globalThis.navigator && globalThis.navigator.locks;
            if (!locks) { onHeld(null); return; }
            locks.request(name, () => new Promise((release) => onHeld(() => release()))).catch((e) => onError(describe(e)));
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun webLockRequest(name: String, onHeld: (JsAny?) -> Unit, onError: (String) -> Unit)

@JsFun("(release) => { try { release(); } catch (e) {} }")
private external fun callRelease(release: JsAny)

// ── ByteArray ↔ Uint8Array ────────────────────────────────────────────────────

@JsFun("(length) => new Uint8Array(length)")
private external fun newUint8Array(length: Int): JsAny

@JsFun("(view, index, byte) => { view[index] = byte & 0xff; }")
private external fun uint8ArraySet(view: JsAny, index: Int, byte: Byte)

@JsFun("(view) => view.length")
private external fun uint8ArrayLength(view: JsAny): Int

@JsFun("(view, index) => (view[index] << 24 >> 24)")
private external fun uint8ArrayGet(view: JsAny, index: Int): Byte

internal fun ByteArray.toUint8Array(): JsAny {
    val view = newUint8Array(size)
    for (i in indices) uint8ArraySet(view, i, this[i])
    return view
}

internal fun JsAny.toByteArray(): ByteArray = ByteArray(uint8ArrayLength(this)) { i -> uint8ArrayGet(this, i) }
