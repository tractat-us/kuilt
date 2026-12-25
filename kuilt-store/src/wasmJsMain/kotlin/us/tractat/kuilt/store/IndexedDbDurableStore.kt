@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
@file:Suppress("FunctionName")

package us.tractat.kuilt.store

import kotlinx.coroutines.CompletableDeferred
import kotlin.JsFun
import kotlin.js.JsAny

/**
 * A [DurableStore] backed by the browser's IndexedDB.
 *
 * Each store instance owns a named IDB database with one object store
 * (`"kv"`) that maps string keys to binary values (`Uint8Array`).
 *
 * **Durability contract:** [write], [delete] and [clear] suspend until their IDB
 * transaction fires its `complete` event, not the request's `onsuccess`. Every
 * readwrite transaction here is opened with `durability: 'strict'`, and that is
 * what makes `complete` the durability point. A readwrite transaction is
 * `relaxed` by default in every current browser, and a relaxed `complete` fires
 * once the change reaches the operating system's buffer, before the disk: a power
 * cut or OS crash just after [write] returned could still roll it back. Strict
 * makes `complete` wait for the flush. A browser that does not know the option
 * ignores it, and is then as durable as its own `complete`. No test can observe
 * the flush; `IndexedDbStrictDurabilityTest` pins only that the option is passed.
 * A crash before `complete` does **not** guarantee the write survived.
 *
 * Cancelling [write] abandons the await; it does not abort the IndexedDB transaction.
 * The transaction may complete after the caller observes cancellation.
 *
 * **Failures are `Exception`s.** Every failure — an IndexedDB request error, a
 * transaction abort, and a JavaScript exception thrown *synchronously* by
 * `indexedDB.open` or `db.transaction` (a `SecurityError`, a `TypeError` where
 * the page has no IndexedDB, an `InvalidStateError` on a closing connection) —
 * surfaces as an [Exception] whose message starts with the DOM error's name.
 * The synchronous ones are caught inside each bridge function, because one that
 * crossed the bridge would arrive as a Kotlin/Wasm `JsException`, which extends
 * [Throwable] and not [Exception], and so passes straight through a caller's
 * `catch (e: Exception)` (#3143).
 *
 * **Usage:** call [IndexedDbDurableStore.open] to obtain a ready-to-use
 * instance.  The returned store has already opened the underlying IDB
 * database and is ready for reads and writes.  Call [close] when done.
 * To erase every record, call [clear]. To remove the database itself, [close] every connection to
 * it and call [IndexedDbDurableStore.drop].
 *
 * @param dbName The IndexedDB database name. Use a stable, app-specific
 *   name in production.  Tests should use unique names per test so that
 *   runs do not share state.
 */
public class IndexedDbDurableStore private constructor(private val db: JsAny) : DurableStore {

    public companion object {
        /** Open (or create) the IndexedDB database and return a ready store. */
        public suspend fun open(dbName: String): IndexedDbDurableStore {
            val deferred = CompletableDeferred<JsAny>()
            idbOpen(
                dbName,
                onSuccess = { db -> deferred.complete(db) },
                onError = { msg -> deferred.completeExceptionally(IndexedDbException(msg)) },
            )
            return IndexedDbDurableStore(deferred.await())
        }

        /**
         * Delete the IndexedDB database [dbName] and every record in it, so that
         * `indexedDB.databases()` no longer lists it. Dropping a database that does not exist
         * succeeds.
         *
         * It takes the records no index names, as [IndexedDbDurableStore.clear] does, and the
         * database's name with them. To erase a store that another tab may hold open, such as on a
         * device wipe, use [IndexedDbDurableStore.clear]: a drop has to wait for that tab.
         *
         * **Close every connection first**, this store's own included: call
         * [IndexedDbDurableStore.close] on every store open on [dbName], in this page and in any
         * other tab. IndexedDB will not delete a database another connection holds. When one does,
         * this call **throws** an [Exception] whose message starts with `Blocked`, rather than
         * returning as if the database were gone.
         *
         * A blocked drop has an **indeterminate outcome**, like a [IndexedDbDurableStore.write] that
         * throws. IndexedDB does not cancel the delete: it stays queued and runs as soon as the last
         * connection closes, which may be long after this call has thrown. Until it runs, an
         * [IndexedDbDurableStore.open] of the same name from this page waits behind it, then opens
         * an empty database. Dropping again once the blocker has closed completes normally either way.
         *
         * **It may wait before it answers.** When the browser has frozen the tab that holds the
         * connection, Chrome sends nothing, so this call suspends until that tab wakes, and then throws
         * `Blocked`, or closes, and then completes. A second drop queued behind a blocked one suspends
         * until the connection closes. Bound the call if you can't wait.
         *
         * Every other failure throws an [Exception] too, under the same rule as the rest of this
         * class: a JavaScript error, including the synchronous throw where the page has no
         * IndexedDB, never crosses the bridge as a `JsException`.
         */
        public suspend fun drop(dbName: String) {
            val deferred = CompletableDeferred<Unit>()
            idbDeleteDatabase(
                dbName,
                onSuccess = { deferred.complete(Unit) },
                onError = { msg -> deferred.completeExceptionally(IndexedDbException(msg)) },
            )
            deferred.await()
        }
    }

    override suspend fun read(key: StoreKey): ByteArray? {
        val deferred = CompletableDeferred<JsAny?>()
        idbGet(
            db,
            key.name,
            onSuccess = { value -> deferred.complete(value) },
            onError = { msg -> deferred.completeExceptionally(IndexedDbException(msg)) },
        )
        val result = deferred.await() ?: return null
        return uint8ArrayToByteArray(result)
    }

    override suspend fun write(key: StoreKey, bytes: ByteArray) {
        val jsBytes = byteArrayToUint8Array(bytes)
        val deferred = CompletableDeferred<Unit>()
        // Suspend until `oncomplete` of a strictly durable transaction: the IDB durability point.
        idbPut(
            db,
            key.name,
            jsBytes,
            onComplete = { deferred.complete(Unit) },
            onError = { msg -> deferred.completeExceptionally(IndexedDbException(msg)) },
        )
        deferred.await()
    }

    override suspend fun delete(key: StoreKey) {
        val deferred = CompletableDeferred<Unit>()
        idbDelete(
            db,
            key.name,
            onComplete = { deferred.complete(Unit) },
            onError = { msg -> deferred.completeExceptionally(IndexedDbException(msg)) },
        )
        deferred.await()
    }

    /**
     * Erase every record in this store, those no index of yours names included, and suspend until
     * the erase is durable. The store stays open and usable, and so does every other connection.
     *
     * It is one IndexedDB transaction, so it erases every record or, if it throws, none. Unlike
     * [IndexedDbDurableStore.drop] it needs no other tab to close its connection, and once it returns
     * or throws nothing of it is left queued. The empty database stays, so `indexedDB.databases()`
     * still lists its name.
     *
     * **A write from another tab lands on one side or the other.** IndexedDB runs the readwrite
     * transactions of a database one at a time, in the order they started, whichever tab started them:
     * - a write already queued when the clear starts runs first, and the clear erases it;
     * - a write that starts after the clear does runs after it, and **stays**, even when it started
     *   before this call returned.
     *
     * So a clear does not stop writers. To leave the store empty, have every tab stop writing first.
     *
     * **It waits for a transaction already running**, another tab's included, with no time limit. An
     * idle tab holds up nothing, even one the browser has frozen. A tab frozen in the middle of a read
     * or a write does, until it wakes or closes.
     *
     * **A clear you stop waiting for is still queued, for as long as this page lives.** Cancelling
     * abandons the await and does not stop the erase, as with [write]. An erase that runs late still
     * keeps its place, so it takes no write that started after it. But if the page closes or reloads
     * first, the erase may never run and the records stay. A wipe that has to finish needs a durable
     * note of its own, so that the next launch can clear again.
     */
    public suspend fun clear() {
        val deferred = CompletableDeferred<Unit>()
        idbClear(
            db,
            onComplete = { deferred.complete(Unit) },
            onError = { msg -> deferred.completeExceptionally(IndexedDbException(msg)) },
        )
        deferred.await()
    }

    /** Close the underlying IDB database connection. */
    public fun close() {
        idbClose(db)
    }
}

/** Wraps an IndexedDB error message from the JS layer. */
internal class IndexedDbException(message: String) : Exception(message)

// ── IDB helper bridge functions ───────────────────────────────────────────────
//
// Each function accepts only types that cross the Kotlin/Wasm boundary:
// primitives, String, JsAny, and function types. Kotlin lambdas are
// accepted as @JsFun function-type parameters.
//
// js() is used only inside top-level bridge functions (one expression per
// function body), which is the only form supported by Kotlin/Wasm.
//
// Every call that can throw synchronously sits inside a try/catch that hands
// the error to `onError`, and so to an IndexedDbException: a JS throw left to
// cross the bridge would surface as a JsException, which is not an Exception
// (#3143). A bridge added here needs the same.

/**
 * Open (or upgrade) the IDB database at [dbName].
 *
 * Creates the `"kv"` object store on first open (or version upgrade).
 * Calls [onSuccess] with the `IDBDatabase` object, or [onError] with
 * an error message string.
 */
@JsFun(
    """
    (dbName, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.open(dbName, 1);
        } catch (e) {
            onError(describe(e));
            return;
        }
        req.onupgradeneeded = (e) => {
            const db = e.target.result;
            if (!db.objectStoreNames.contains('kv')) {
                db.createObjectStore('kv');
            }
        };
        req.onsuccess = (e) => onSuccess(e.target.result);
        req.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'open error');
    }
    """,
)
private external fun idbOpen(
    dbName: String,
    onSuccess: (JsAny) -> Unit,
    onError: (String) -> Unit,
)

/**
 * Read the value under [key] from the `"kv"` store.
 *
 * Calls [onSuccess] with the stored [JsAny] (a `Uint8Array`), or `null`
 * if the key is absent. Calls [onError] with an error message on failure.
 */
@JsFun(
    """
    (db, key, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = db.transaction('kv', 'readonly').objectStore('kv').get(key);
        } catch (e) {
            onError(describe(e));
            return;
        }
        req.onsuccess = (e) => onSuccess(e.target.result !== undefined ? e.target.result : null);
        req.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'get error');
    }
    """,
)
private external fun idbGet(
    db: JsAny,
    key: String,
    onSuccess: (JsAny?) -> Unit,
    onError: (String) -> Unit,
)

/**
 * Durably store [value] (a `Uint8Array`) under [key] in the `"kv"` store.
 *
 * Calls [onComplete] after the transaction's `oncomplete` event. The
 * transaction is opened with `durability: 'strict'`, which is what makes
 * that event the IDB durability point. Calls [onError] if the transaction aborts.
 */
@JsFun(
    """
    (db, key, value, onComplete, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
            tx.oncomplete = () => onComplete();
            tx.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'put error');
            tx.onabort = (e) => onError(e.target.error ? describe(e.target.error) : 'put aborted');
            tx.objectStore('kv').put(value, key);
        } catch (e) {
            onError(describe(e));
        }
    }
    """,
)
private external fun idbPut(
    db: JsAny,
    key: String,
    value: JsAny,
    onComplete: () -> Unit,
    onError: (String) -> Unit,
)

/**
 * Delete the entry under [key] from the `"kv"` store.
 *
 * Calls [onComplete] after the `oncomplete` event of a transaction opened with
 * `durability: 'strict'`, so the delete has reached the disk.
 * No-op if the key is absent. Calls [onError] if the transaction aborts.
 */
@JsFun(
    """
    (db, key, onComplete, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
            tx.oncomplete = () => onComplete();
            tx.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'delete error');
            tx.onabort = (e) => onError(e.target.error ? describe(e.target.error) : 'delete aborted');
            tx.objectStore('kv').delete(key);
        } catch (e) {
            onError(describe(e));
        }
    }
    """,
)
private external fun idbDelete(
    db: JsAny,
    key: String,
    onComplete: () -> Unit,
    onError: (String) -> Unit,
)

/**
 * Delete every entry in the `"kv"` store.
 *
 * Calls [onComplete] after the `oncomplete` event of a transaction opened with
 * `durability: 'strict'`, so the erase has reached the disk. Calls [onError] if the
 * transaction aborts.
 */
@JsFun(
    """
    (db, onComplete, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const tx = db.transaction('kv', 'readwrite', { durability: 'strict' });
            tx.oncomplete = () => onComplete();
            tx.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'clear error');
            tx.onabort = (e) => onError(e.target.error ? describe(e.target.error) : 'clear aborted');
            tx.objectStore('kv').clear();
        } catch (e) {
            onError(describe(e));
        }
    }
    """,
)
private external fun idbClear(
    db: JsAny,
    onComplete: () -> Unit,
    onError: (String) -> Unit,
)

/**
 * Delete the IDB database at [dbName].
 *
 * Calls [onSuccess] once the database is gone (or never existed). Calls [onError] on a request
 * error, on a synchronous throw, and on `blocked` — another connection still holds the database.
 * `blocked` is not terminal in IndexedDB: the delete stays queued, and its `success` may still fire
 * later, after [onError] has already settled the caller's await.
 */
@JsFun(
    """
    (dbName, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        let req;
        try {
            req = indexedDB.deleteDatabase(dbName);
        } catch (e) {
            onError(describe(e));
            return;
        }
        req.onsuccess = () => onSuccess();
        req.onerror = (e) => onError(e.target.error ? describe(e.target.error) : 'deleteDatabase error');
        req.onblocked = () => onError(
            'Blocked: another connection to IndexedDB database "' + dbName + '" is still open; ' +
            'the delete stays queued and runs once every connection closes',
        );
    }
    """,
)
private external fun idbDeleteDatabase(
    dbName: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
)

/**
 * Close the IDB database connection.
 *
 * After calling this, no further operations may be performed on the
 * database object.
 */
@JsFun("(db) => db.close()")
private external fun idbClose(db: JsAny)

// ── ByteArray ↔ Uint8Array helpers ───────────────────────────────────────────
//
// Kotlin/Wasm cannot pass ByteArray directly across the JS boundary.
// We bridge through JS Uint8Array: allocate by size, set byte-by-byte,
// and read byte-by-byte on the return path.

/** Allocate a new JS `Uint8Array` of [length] bytes. */
@JsFun("(length) => new Uint8Array(length)")
private external fun newUint8Array(length: Int): JsAny

/** Write [byte] at [index] in a `Uint8Array` [view]. */
@JsFun("(view, index, byte) => { view[index] = byte & 0xff; }")
private external fun uint8ArraySet(view: JsAny, index: Int, byte: Byte)

/** Return the length of a `Uint8Array` [view]. */
@JsFun("(view) => view.length")
private external fun uint8ArrayLength(view: JsAny): Int

/** Read a byte at [index] from a `Uint8Array` [view] as a signed byte. */
@JsFun("(view, index) => (view[index] << 24 >> 24)")
private external fun uint8ArrayGet(view: JsAny, index: Int): Byte

private fun byteArrayToUint8Array(bytes: ByteArray): JsAny {
    val view = newUint8Array(bytes.size)
    for (i in bytes.indices) uint8ArraySet(view, i, bytes[i])
    return view
}

private fun uint8ArrayToByteArray(view: JsAny): ByteArray {
    val length = uint8ArrayLength(view)
    return ByteArray(length) { i -> uint8ArrayGet(view, i) }
}
