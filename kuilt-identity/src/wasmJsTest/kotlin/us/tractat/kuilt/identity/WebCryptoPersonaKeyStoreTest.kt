@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [WebCryptoDeviceKeyStore]'s persona keys: what only this store has, beyond the persona half of the
 * conformance suite that [WebCryptoDeviceKeyStoreConformanceTest] runs over [Fixture], a fresh IndexedDB
 * database per fixture, in the browser the wasmJs tests run in, on real WebCrypto keys. [Fixture]'s
 * hooks:
 *
 * - **reopen** is a new store over the same database, as a page reload is;
 * - **snapshot** copies every record of the database, `CryptoKey`s included, and **restore** clears it
 *   and writes them back in one transaction: a `CryptoKey` survives structured clone, so the very same
 *   keys come back, as from a browser profile restored from backup;
 * - **failNextWrite** aborts the next transaction that carries a head or a new key, after its write is issued,
 *   so IndexedDB itself throws the write away and the store sees it fail. Every later fixture call
 *   checks the rig fired;
 * - **damageKey** swaps the record's signing pair for two halves of different WebCrypto pairs, so the
 *   record keeps its shape and fails the self-test;
 * - **breakLock** has `navigator.locks.request` reject for the handle's lock, as it does for a page
 *   that is no longer active; **breakListing** has `indexedDB.open` throw for the fixture's database.
 *   Both wrap the browser's own prototype method for that one name, and the repair puts it back;
 * - every store the fixture makes is a new store over the one database, holding the in-page locks
 *   every store over it in this page shares, as production's do: the device key and the persona keys
 *   share one database, as they do in production.
 */
class WebCryptoPersonaKeyStoreTest {
    /**
     * Two stores that share no in-page lock, as two tabs share none, signing on one key at once, take
     * consecutive seqs in one chain: the handle's Web Lock alone orders them.
     *
     * The witness is the browser's own lock manager. The first compose holds until
     * `navigator.locks.query()` shows the other store's request waiting on the handle's lock. With the
     * lock it is: one held, one pending. Without it nothing holds or waits on that name, so the rig
     * reds however the two calls happen to interleave.
     */
    @Test
    fun signNextTakesTheWebLock() = runTest {
        val database = freshDatabase()
        val handle = WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) {}.newPersonaKey().handle
        val lockName = WebCryptoDeviceKeyStore.personaLockName(database, handle)
        val stores = List(2) { WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database), Mutex(), {}, InPageLocks()) }
        val calls = mutableListOf<Pair<Long, StatementHash?>>()
        var whileComposing: WebLockState? = null
        val signed = stores.map { store ->
            async {
                val key = assertNotNull(store.personaKey(handle), "each store reads the key")
                key.signNext(
                    { seq, prev ->
                        calls += seq to prev
                        if (calls.size == 1) whileComposing = awaitAWaiter(lockName)
                        personaLayout(seq, prev)
                    },
                    ::wireOf,
                )
            }
        }.awaitAll()
        val witness = assertNotNull(whileComposing, "rig: a compose ran")
        val first = signed.first { it.layout.contentEquals(personaLayout(1, null)) }
        val second = signed.first { it !== first }
        val head = WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) {}.personaKey(handle)?.lastSigned()

        assertAll(
            { assertEquals(1, witness.held, "rig: the store composing holds the handle's Web Lock") },
            { assertEquals(1, witness.pending, "rig: and the other store is waiting on it") },
            { assertEquals(listOf(1L, 2L), calls.map { it.first }, "the two calls take seq 1 then 2") },
            { assertNull(calls[0].second, "the first names no prev") },
            { assertEquals(StatementHash.of(first.layout), calls[1].second, "the second names the first") },
            { assertContentEquals(wireOf(second.layout, second.signature), head, "the head is the second's") },
        )
    }

    /**
     * A caller cancelled while its head write is in flight either gets its statement back or leaves the
     * head where it was, and the handle's Web Lock stays held until IndexedDB has decided the write.
     *
     * The rig holds back the outcome of the head write: IndexedDB has committed it, and the store has
     * not heard yet. The caller is cancelled there. A store that stopped waiting would throw the
     * cancellation with the head already moved, a seq spent on a statement nobody holds, and would let
     * go of the lock before the write settled.
     */
    @Test
    fun cancelledDuringTheHeadWriteKeepsTheContract() = runTest {
        val database = freshDatabase()
        val parked = CompletableDeferred<() -> Unit>()
        val rig = object : HeadWriteRig {
            override fun abort(): Boolean = false

            override fun settle(deliver: () -> Unit) {
                check(parked.complete(deliver)) { "rig: one head write only" }
            }
        }
        val store = WebCryptoDeviceKeyStore(
            database,
            IndexedDbGrantMedium(database),
            WebCryptoDeviceKeyStore.mutexFor(database),
            beforeKeyIsMade = {},
            headWriteRig = rig,
        )
        val key = store.newPersonaKey()
        val lockName = WebCryptoDeviceKeyStore.personaLockName(database, key.handle)
        var returned: SignedNext? = null
        val caller = launch { returned = key.signNext({ seq, prev -> personaLayout(seq, prev) }, ::wireOf) }
        val deliver = parked.await()
        caller.cancel()
        // Real time, so a caller that does not wait for IndexedDB has unwound and let go of the lock.
        realDelay(UNWIND_MS)
        val whileParked = webLockState(lockName)
        deliver()
        caller.join()
        val head = WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) {}.personaKey(key.handle)?.lastSigned()
        val kept = returned

        assertAll(
            { assertTrue(caller.isCancelled, "precondition: the caller was cancelled") },
            { assertEquals(1, whileParked.held, "the handle's Web Lock is held until the head write settles") },
            {
                if (kept != null) {
                    assertContentEquals(wireOf(kept.layout, kept.signature), head, "the statement returned is the head")
                } else {
                    assertNull(head, "no statement was returned, so the head is where it was")
                }
            },
        )
    }

    /**
     * A read that fails with an error that names nothing is the record's fault when the same connection still
     * answers, and the database's when it does not (#4463). A browser gives both the same `UnknownError`.
     */
    @Test
    fun aFailedReadIsTheDatabasesFaultOnlyWhenTheConnectionIsGone(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val database = freshDatabase()
        val fixture = Fixture(database)
        val store = fixture.newStore()
        val key = store.newPersonaKey()
        val outcomes = listOf("dropped", "aborted", "well").map { connection ->
            val undo = failReads(database, WebCryptoDeviceKeyStore.PERSONA_KEY_PREFIX + key.handle.value, connection)
            val read = thrownBy { store.personaKey(key.handle) }
            val head = thrownBy { key.lastSigned() }
            undoRig(undo)
            read to head
        }
        val back = fixture.reopen().personaKey(key.handle)?.id
        val (dropped, aborted, well) = outcomes

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(dropped.first, "personaKey on a lost connection: ${dropped.first}") },
            { assertIs<PersonaKeyStoreUnavailableException>(dropped.second, "lastSigned on a lost connection: ${dropped.second}") },
            { assertIs<PersonaKeyStoreUnavailableException>(aborted.first, "personaKey in an aborted transaction: ${aborted.first}") },
            { assertIs<PersonaKeyStoreUnavailableException>(aborted.second, "lastSigned in an aborted transaction: ${aborted.second}") },
            { assertIs<IllegalStateException>(well.first, "personaKey on a working one: ${well.first}") },
            { assertIs<IllegalStateException>(well.second, "lastSigned on a working one: ${well.second}") },
            { assertEquals(key.id, back, "and the key is as it was") },
        )
    }

    /** A connection that drops during any write is the database's failure, with nothing written (#4463). */
    @Test
    fun aConnectionDroppedDuringAWriteIsTheDatabasesFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val database = freshDatabase()
        val store = Fixture(database).newStore()
        val key = store.newPersonaKey()
        val calls = listOf<Triple<String, String, suspend () -> Unit>>(
            Triple("signNext", "put") { key.signNext({ seq, prev -> personaLayout(seq, prev) }, ::wireOf) },
            Triple("newPersonaKey", "add") { store.newPersonaKey() },
            Triple("newPersonaKey", "transaction") { store.newPersonaKey() },
            Triple("forgetPersonaKey", "delete") { store.forgetPersonaKey(key.handle) },
        )
        val failures = calls.map { (call, method, run) ->
            val undo = dropConnectionDuring(database, method)
            "$call, dropped in $method" to thrownBy(run).also { undoRig(undo) }
        }
        val listed = store.personaKeyHandles()
        val head = store.personaKey(key.handle)?.lastSigned()

        assertAll(
            *failures.map { (what, failure) -> { assertTrue(failure is PersonaKeyStoreUnavailableException, "$what: $failure") } }.toTypedArray(),
            { assertEquals(listOf(key.handle), listed, "no key was made or erased") },
            { assertNull(head, "and no head kept") },
        )
    }

    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e
    }

    internal class Fixture(private val database: String) : PersonaKeyStoreFixture {
        private var armed = false

        /** The half of [failNextWrite] that meets a new key's record, while it is armed. */
        private var adds: JsAny? = null

        override suspend fun newStore(): DeviceKeyStore = store()

        override suspend fun reopen(): DeviceKeyStore {
            checkRig()
            return store()
        }

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            checkRig()
            val records = idbCall<JsAny>("copying the database") { onSuccess, onError -> copyRecords(database, onSuccess, onError) }
            return PersonaKeyStoreBackup {
                idbCall<Unit>("restoring the database") { onSuccess, onError -> restoreRecords(database, records, { onSuccess(Unit) }, onError) }
            }
        }

        override fun failNextWrite() {
            check(!armed) { "rig: failNextWrite armed twice" }
            armed = true
            adds = abortNextAdd(database) { disarm() }
        }

        /**
         * Puts one non-extractable pair's public half beside another's private half as the record's
         * signing key, both made by WebCrypto: the record keeps its shape and fails only the self-test,
         * the deepest check a read-back makes, as a private half that no longer signs for its name would.
         */
        override suspend fun damageKey(handle: PersonaKeyHandle) {
            val key = WebCryptoDeviceKeyStore.PERSONA_KEY_PREFIX + handle.value
            val stored = readValue(database, key)
            val record = checkNotNull(stored) { "rig: there is no record under $handle to damage" }
            val mismatched = pairOf(publicKeyOf(generateKeyPair()), privateKeyOf(generateKeyPair()))
            idbCall<Unit>("damaging the record") { onSuccess, onError ->
                idbPutValue(database, key, withSigning(record, mismatched), { onSuccess(Unit) }, onError)
            }
        }

        /**
         * Stores a literal `null` as the record, on the real database: it stays listed, and every read
         * of it gets back `null`, as a browser answers for a record it cannot deserialize, a `CryptoKey`
         * whose wrapping key is out of reach (#4349). A record with no value gives `undefined`, so the
         * two stay apart. The other way a browser says it, a throwing `result`, is
         * [WebCryptoUndeserializableRecordTest]'s.
         */
        override suspend fun makeUnreadable(handle: PersonaKeyHandle) {
            putNullRecord(database, WebCryptoDeviceKeyStore.PERSONA_KEY_PREFIX + handle.value)
        }

        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val undo = refuseWebLock(WebCryptoDeviceKeyStore.personaLockName(database, handle))
            return PersonaKeyStoreRepair { undoRig(undo) }
        }

        override suspend fun breakListing(): PersonaKeyStoreRepair {
            val undo = refuseDatabase(database)
            return PersonaKeyStoreRepair { undoRig(undo) }
        }

        /** IndexedDB discards the transaction that deletes the record, so the record stays. */
        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val undo = abortDeletes(database, WebCryptoDeviceKeyStore.PERSONA_KEY_PREFIX + handle.value)
            return PersonaKeyStoreRepair { undoRig(undo) }
        }

        /** IndexedDB has no state that answers reads and refuses every write; [breakErase] refuses one. */
        override suspend fun refuseChanges(): PersonaKeyStoreRepair? = null

        /**
         * One database holds every key. It opens, and each connection to it drops while a read is under way
         * (#4463); [breakListing] is the database that does not open.
         */
        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair {
            val undo = dropConnectionDuring(database, "get")
            return PersonaKeyStoreRepair { undoRig(undo) }
        }

        private fun store(): WebCryptoDeviceKeyStore = WebCryptoDeviceKeyStore(
            database,
            IndexedDbGrantMedium(database),
            WebCryptoDeviceKeyStore.mutexFor(database),
            beforeKeyIsMade = {},
            headWriteRig = object : HeadWriteRig {
                override fun abort(): Boolean {
                    val abort = armed
                    disarm()
                    return abort
                }

                override fun settle(deliver: () -> Unit) = deliver()
            },
        )

        private fun disarm() {
            armed = false
            adds?.let(::undoRig)
            adds = null
        }

        /** A rig armed and never reached by a write would leave its property green by absence. */
        private fun checkRig() = check(!armed) { "rig: failNextWrite was armed but no write came" }
    }
}

/** How long a cancelled caller is given, in real time, to unwind before the lock is looked at. */
private const val UNWIND_MS = 100

/** A persona-tagged layout carrying [seq] and [prev], as a statement's dot and `prev` would. */
private fun personaLayout(seq: Long, prev: StatementHash?): ByteArray =
    Layout.encode("kuilt/persona-webcrypto-test", 1, listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (7 - it))).toByte() }, prev?.bytes ?: ByteArray(0)))

/** What a `wire` might build: the layout, then the signer's point and the signature. */
private fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
    layout + signature.signer.compressedPoint() + signature.value

/** A copy of the persona key record [record] with [signing] as its signing key pair. */
@JsFun("(record, signing) => Object.assign({}, record, { signing: signing })")
private external fun withSigning(record: JsAny, signing: JsAny): JsAny

/** Every record of [dbName]'s `kv` store, as `{ keys, values }`, `CryptoKey`s included. */
@JsFun(
    """
    (dbName, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const open = indexedDB.open(dbName, 1);
            open.onupgradeneeded = (e) => e.target.result.createObjectStore('kv');
            open.onerror = (e) => onError(describe(e.target.error));
            open.onsuccess = (e) => {
                const db = e.target.result;
                const keys = [], values = [];
                const tx = db.transaction('kv', 'readonly');
                const cursor = tx.objectStore('kv').openCursor();
                cursor.onsuccess = (ev) => {
                    const c = ev.target.result;
                    if (c) { keys.push(c.key); values.push(c.value); c.continue(); }
                };
                tx.oncomplete = () => { db.close(); onSuccess({ keys: keys, values: values }); };
                tx.onabort = (ev) => { db.close(); onError(describe(ev.target.error)); };
            };
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun copyRecords(dbName: String, onSuccess: (JsAny) -> Unit, onError: (String) -> Unit)

/** Clears [dbName]'s `kv` store and writes [records] back, in one transaction. */
@JsFun(
    """
    (dbName, records, onDone, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const open = indexedDB.open(dbName, 1);
            open.onerror = (e) => onError(describe(e.target.error));
            open.onsuccess = (e) => {
                const db = e.target.result;
                const tx = db.transaction('kv', 'readwrite');
                const kv = tx.objectStore('kv');
                kv.clear();
                records.keys.forEach((k, i) => kv.put(records.values[i], k));
                tx.oncomplete = () => { db.close(); onDone(); };
                tx.onabort = (ev) => { db.close(); onError(describe(ev.target.error)); };
            };
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun restoreRecords(dbName: String, records: JsAny, onDone: () -> Unit, onError: (String) -> Unit)

/** Makes `navigator.locks.request` reject for the lock [name] alone, until the answer is run by [undoRig]. */
@JsFun(
    """
    (name) => {
        const proto = LockManager.prototype;
        const real = proto.request;
        proto.request = function (asked) {
            if (asked === name) return Promise.reject(new DOMException('rigged: the document is not active', 'InvalidStateError'));
            return real.apply(this, arguments);
        };
        return () => { proto.request = real; };
    }
    """,
)
private external fun refuseWebLock(name: String): JsAny

/** Makes `indexedDB.open` throw for [dbName] alone, until the answer is run by [undoRig]. */
@JsFun(
    """
    (dbName) => {
        const proto = IDBFactory.prototype;
        const real = proto.open;
        proto.open = function (asked) {
            if (asked === dbName) throw new DOMException('rigged: the database cannot be opened', 'UnknownError');
            return real.apply(this, arguments);
        };
        return () => { proto.open = real; };
    }
    """,
)
private external fun refuseDatabase(dbName: String): JsAny

/**
 * Drops the connection to [dbName] as each call of [method] is made on it, until the answer is run by
 * [undoRig]: the transaction aborts and the connection closes, which is what a browser does to a connection
 * it closes by force. For `transaction` itself the connection closes first, so the call throws.
 *
 * The connection closes as the `abort` event arrives, before the store's own handler runs. Closed in the
 * same step as the abort, WebKit never sends that event for a transaction it has not started yet (#4501);
 * when it really loses its database process it does send it, with the connection closed.
 */
@JsFun(
    """
    (dbName, method) => {
        const onDatabase = method === 'transaction';
        const proto = onDatabase ? IDBDatabase.prototype : IDBObjectStore.prototype;
        const real = proto[method];
        proto[method] = function () {
            const db = onDatabase ? this : this.transaction.db;
            if (db.name !== dbName) return real.apply(this, arguments);
            if (onDatabase) { db.close(); return real.apply(this, arguments); }
            const request = real.apply(this, arguments);
            db.addEventListener('abort', () => db.close(), { capture: true, once: true });
            this.transaction.abort();
            return request;
        };
        return () => { proto[method] = real; };
    }
    """,
)
private external fun dropConnectionDuring(dbName: String, method: String): JsAny

/**
 * Makes a read of [key] in [dbName] fail until the answer is run by [undoRig]. [connection] says how:
 * `dropped`, with an `UnknownError` on a connection that has closed, as WebKit answers when it loses its
 * database process; `aborted`, with its transaction aborted and the connection still open; `well`, with the
 * same `UnknownError` on an open connection, as a browser answers for one value it cannot read from disk.
 */
@JsFun(
    """
    (dbName, key, connection) => {
        const proto = IDBObjectStore.prototype;
        const real = proto.get;
        proto.get = function (asked) {
            const db = this.transaction.db;
            if (db.name !== dbName || asked !== key) return real.apply(this, arguments);
            if (connection === 'aborted') {
                const aborted = real.apply(this, arguments);
                this.transaction.abort();
                return aborted;
            }
            const request = {};
            if (connection === 'dropped') db.close();
            setTimeout(() => request.onerror({ target: { error: new DOMException('rigged: the read failed', 'UnknownError') } }), 0);
            return request;
        };
        return () => { proto.get = real; };
    }
    """,
)
private external fun failReads(dbName: String, key: String, connection: String): JsAny

/** Aborts each transaction of [dbName] that deletes [key], until the answer is run by [undoRig]. */
@JsFun(
    """
    (dbName, key) => {
        const proto = IDBObjectStore.prototype;
        const real = proto.delete;
        proto.delete = function (asked) {
            const request = real.apply(this, arguments);
            if (this.transaction.db.name === dbName && asked === key) this.transaction.abort();
            return request;
        };
        return () => { proto.delete = real; };
    }
    """,
)
private external fun abortDeletes(dbName: String, key: String): JsAny

/**
 * Aborts the next transaction that adds a record to [dbName], after the add is issued, and calls [onAborted].
 * [undoRig] ends the rig before one comes.
 */
@JsFun(
    """
    (dbName, onAborted) => {
        const real = IDBObjectStore.prototype.add;
        const undo = () => { IDBObjectStore.prototype.add = real; };
        IDBObjectStore.prototype.add = function (value, key) {
            const request = real.apply(this, arguments);
            if (this.transaction.db.name === dbName) { this.transaction.abort(); onAborted(); }
            return request;
        };
        return undo;
    }
    """,
)
private external fun abortNextAdd(dbName: String, onAborted: () -> Unit): JsAny

@JsFun("(undo) => undo()")
private external fun undoRig(undo: JsAny)
