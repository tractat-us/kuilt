@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.test.assertAll
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [WebCryptoDeviceKeyStore]'s persona keys against the whole [PersonaKeyStoreConformanceSuite], over a
 * fresh IndexedDB database per fixture, in the browser the wasmJs tests run in, on real WebCrypto keys.
 *
 * - **reopen** is a new store over the same database, as a page reload is;
 * - **snapshot** copies every record of the database, `CryptoKey`s included, and **restore** clears it
 *   and writes them back in one transaction: a `CryptoKey` survives structured clone, so the very same
 *   keys come back, as from a browser profile restored from backup;
 * - **failNextWrite** aborts the next transaction that carries a head, after its put has been issued,
 *   so IndexedDB itself throws the write away and the store sees it fail. Every later fixture call
 *   checks the rig fired;
 * - every store the fixture makes, **deviceKeyStore**'s on every call included, is a new store over the
 *   one database, holding the in-page locks every store over it in this page shares, as production's
 *   do: the device key and the persona keys share one database, as they do in production.
 */
class WebCryptoPersonaKeyStoreConformanceTest : PersonaKeyStoreConformanceSuite() {
    override suspend fun newFixture(): PersonaKeyStoreFixture = Fixture(freshDatabase())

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

    private class Fixture(private val database: String) : PersonaKeyStoreFixture {
        private var armed = false

        override suspend fun newStore(): PersonaKeyStore = store()

        override suspend fun reopen(): PersonaKeyStore {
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
        }

        override suspend fun deviceKeyStore(): DeviceKeyStore = store()

        private fun store(): WebCryptoDeviceKeyStore = WebCryptoDeviceKeyStore(
            database,
            IndexedDbGrantMedium(database),
            WebCryptoDeviceKeyStore.mutexFor(database),
            beforeKeyIsMade = {},
            abortHeadWrite = {
                val abort = armed
                armed = false
                abort
            },
        )

        /** A rig armed and never reached by a head write would leave its property green by absence. */
        private fun checkRig() = check(!armed) { "rig: failNextWrite was armed but no head write came" }
    }
}

/** A persona-tagged layout carrying [seq] and [prev], as a statement's dot and `prev` would. */
private fun personaLayout(seq: Long, prev: StatementHash?): ByteArray =
    Layout.encode("kuilt/persona-webcrypto-test", 1, listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (7 - it))).toByte() }, prev?.bytes ?: ByteArray(0)))

/** What a `wire` might build: the layout, then the signer's point and the signature. */
private fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
    layout + signature.signer.compressedPoint() + signature.value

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
