@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A record that is there and that the browser cannot deserialize is an error, never "no record"
 * (#4349). IndexedDB keeps a `CryptoKey` wrapped by a key the browser holds elsewhere, on Apple
 * platforms the keychain; while that one is out of reach the record is listed and does not read
 * back. A browser says so in one of two ways, and each test runs one of them on the real database:
 *
 * - **`null`:** the request succeeds and its `result` is `null`. The rig stores a literal `null`
 *   under the key, which IndexedDB keeps and hands back as `null`, while a key with no record gives
 *   `undefined`. kuilt never stores `null`, so `null` can only mean this.
 * - **a throwing `result`:** WebKit throws `DataCloneError` from the request's `result` getter. The
 *   rig wraps `IDBObjectStore.prototype.get` to mark the requests for one key of one database, and
 *   `IDBRequest.prototype.result` to throw that error for a marked request, then puts both back. Every
 *   other request, the grants record's included, reads as it did. A real WebKit with the keychain
 *   out of reach is not run here: this is the getter's documented behaviour, not one observed.
 *
 * Without the fix the first arm makes [DeviceKeyStore.deviceKey] overwrite the stored key and
 * [PersonaKeyStore.personaKey] answer "none"; the second leaves the read waiting for ever, as no
 * callback runs.
 */
class WebCryptoUndeserializableRecordTest {
    @Test
    fun aDeviceKeyThatReadsBackAsNullThrowsAndIsNotOverwritten() = runTest {
        assertTheDeviceKeyIsKept(::nullRecord)
    }

    @Test
    fun aDeviceKeyWhoseReadThrowsThrowsAndIsNotOverwritten() = runTest {
        assertTheDeviceKeyIsKept(::throwingResult)
    }

    @Test
    fun aPersonaKeyThatReadsBackAsNullIsRefusedByEveryReadAndKept() = runTest {
        assertThePersonaKeyIsKept(::nullRecord)
    }

    @Test
    fun aPersonaKeyWhoseReadThrowsIsRefusedByEveryReadAndKept() = runTest {
        assertThePersonaKeyIsKept(::throwingResult)
    }

    @Test
    fun aForgetKeepingAPersonaKeepsNoPassOverADeviceKeyThatReadsBackAsNull() = runTest {
        assertAForgetKeepsNoPass(::nullRecord)
    }

    @Test
    fun aForgetKeepingAPersonaKeepsNoPassOverADeviceKeyWhoseReadThrows() = runTest {
        assertAForgetKeepsNoPass(::throwingResult)
    }

    /**
     * A forget keeping a persona reads the device key to judge which passes name it. A key that does
     * not deserialize is one that does not read back, so which passes name it cannot be told: the
     * forget keeps none, and erases the key rather than throwing or waiting, since forget is how a
     * device in that state starts again.
     *
     * The pass is a host's for the kept persona, so it names neither the device key nor anything
     * erased: read as no key ([ErasedDeviceKey.None]) or as some other known key, it would survive.
     */
    private suspend fun assertAForgetKeepsNoPass(rigged: suspend (String, String) -> UndeserializableRead) {
        val database = freshDatabase()
        val first = store(database)
        first.deviceKey()
        val persona = PersonaId.of(StatementHash.of(byteArrayOf(1)))
        val host = DeviceKey.generate()
        val pass = Grant.issue(
            host,
            GrantAuthority.Key(host.id),
            GrantSubject.Persona(persona),
            GrantScope.AnyRoomOfIssuer,
            ISSUED_AT,
            Grant.NO_EXPIRY,
        )
        first.keepGrant(pass)
        val heldBefore = store(database).grants()
        val keep = setOf(KeptPersona(persona, emptySet(), emptySet()))
        val (outcome, fired, _) = rigged(database, WebCryptoDeviceKeyStore.DEVICE_KEY).around {
            val failure = thrownBy { store(database).forget(keep) }
            failure to rawState(database, WebCryptoDeviceKeyStore.DEVICE_KEY)
        }
        val (failure, after) = outcome
        val heldAfter = store(database).grants()

        assertAll(
            { assertEquals(listOf(pass), heldBefore, "precondition: the kept persona's pass is held") },
            { assertTrue(fired > 0, "rig: the read of the device key did not deserialize") },
            { assertEquals(null, failure, "the forget completes") },
            { assertEquals(ABSENT, after, "and the device key is erased") },
            { assertEquals(emptyList(), heldAfter, "no pass is kept: which ones named the key cannot be told") },
        )
    }

    private suspend fun assertTheDeviceKeyIsKept(rigged: suspend (String, String) -> UndeserializableRead) {
        val database = freshDatabase()
        val original = store(database).deviceKey().id
        var made = 0
        val (failure, fired, untouched) = rigged(database, WebCryptoDeviceKeyStore.DEVICE_KEY).around {
            thrownBy { WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) { made++ }.deviceKey() }
        }
        val afterwards = store(database).deviceKey().id

        assertAll(
            { assertTrue(fired > 0, "rig: the read of the device key did not deserialize") },
            { assertIs<IllegalStateException>(failure, "a key that is there and does not deserialize throws: $failure") },
            { assertEquals(0, made, "no key is made") },
            { assertTrue(untouched, "the record is left as it was") },
            { assertEquals(original, afterwards, "and once it reads again it is the same device") },
        )
    }

    private suspend fun assertThePersonaKeyIsKept(rigged: suspend (String, String) -> UndeserializableRead) {
        val database = freshDatabase()
        val key = store(database).newPersonaKey()
        key.signNext({ seq, _ -> layoutOf(seq) }, { layout, _ -> layout })
        val held = assertNotNull(store(database).personaKey(key.handle), "precondition: the key reads back")
        val headBefore = assertNotNull(held.lastSigned(), "precondition: it has a head")
        var composed = 0
        val (failures, fired, untouched) = rigged(database, WebCryptoDeviceKeyStore.PERSONA_KEY_PREFIX + key.handle.value).around {
            Triple(
                thrownBy { store(database).personaKey(key.handle) },
                thrownBy { held.lastSigned() },
                thrownBy {
                    held.signNext({ seq, _ ->
                        composed++
                        layoutOf(seq)
                    }, { layout, _ -> layout })
                },
            )
        }
        val (refused, headRefused, signRefused) = failures
        val back = store(database).personaKey(key.handle)
        val headAfter = back?.lastSigned()

        assertAll(
            { assertTrue(fired > 0, "rig: the read of the persona record did not deserialize") },
            { assertIs<IllegalStateException>(refused, "personaKey refuses it with IllegalStateException: $refused") },
            { assertIs<IllegalStateException>(headRefused, "and so does a held key's lastSigned: $headRefused") },
            { assertIs<IllegalStateException>(signRefused, "and its signNext: $signRefused") },
            { assertEquals(0, composed, "signNext composes nothing for a head it cannot read") },
            { assertTrue(untouched, "the record is left as it was") },
            { assertEquals(key.id, back?.id, "once it reads again it is the same key") },
            { assertContentEquals(headBefore, headAfter, "with the same head") },
        )
    }

    private fun store(database: String) = WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) {}
}

/** A record made to not deserialize, and the way back. */
internal class UndeserializableRead(
    /** How many reads of the record the rig answered. */
    private val fired: suspend () -> Int,
    /** Whether the record is still in the state the rig left it, so nothing wrote over it. */
    private val untouched: suspend () -> Boolean,
    /** Puts the record back as it was before the rig. */
    private val restore: suspend () -> Unit,
) {
    /** Runs [block] with the rig in place, measures the rig, then puts the record back. */
    suspend fun <T> around(block: suspend () -> T): Rigged<T> {
        try {
            val result = block()
            return Rigged(result, fired(), untouched())
        } finally {
            restore()
        }
    }

    /** What [around]'s block returned, and the rig as it stood after it. */
    data class Rigged<T>(val result: T, val fired: Int, val untouched: Boolean)
}

/**
 * Stores a literal `null` under [key] of [database], which every read then gets back as `null`, as a
 * browser answers for a record it cannot deserialize. [UndeserializableRead.around] puts the original
 * record back. Reads and writes of [key] are counted as [throwingResult]'s are, nothing thrown, and
 * the record is untouched when no write was issued and it still holds `null`.
 */
internal suspend fun nullRecord(database: String, key: String): UndeserializableRead {
    val original = checkNotNull(rawGet(database, key)) { "rig: there is no record under $key to make unreadable" }
    putNullRecord(database, key)
    val rig = rigReads(database, key, throws = false)
    return UndeserializableRead(
        fired = { rigReadsAnswered(rig) },
        untouched = { rigWrites(rig) == 0 && rawState(database, key) == NULL },
        restore = {
            restoreReads(rig)
            rawPut(database, key, original)
        },
    )
}

/**
 * Stores a literal `null` as the record under [key] of [database], which must hold one, and checks
 * the browser kept it: the record stays listed and reads back as `null`. Installs nothing.
 */
internal suspend fun putNullRecord(database: String, key: String) {
    check(rawState(database, key) == PRESENT) { "rig: there is no record under $key to make unreadable" }
    rawPut(database, key, null)
    check(rawState(database, key) == NULL) { "rig: the browser did not keep a null record under $key" }
}

/**
 * Makes every read of [key] of [database] throw `DataCloneError` from the request's `result`, as
 * WebKit does for a record it cannot deserialize, until [UndeserializableRead.around] returns. The
 * record itself is not changed: it is untouched when no `put`, `add` or `delete` of [key] was issued
 * while the rig was in place.
 */
internal suspend fun throwingResult(database: String, key: String): UndeserializableRead {
    check(rawState(database, key) == PRESENT) { "rig: there is no record under $key to make unreadable" }
    val rig = rigReads(database, key, throws = true)
    return UndeserializableRead(
        fired = { rigReadsAnswered(rig) },
        untouched = { rigWrites(rig) == 0 },
        restore = { restoreReads(rig) },
    )
}

/** What [block] threw, or `null` when it returned. A cancellation of this coroutine propagates. */
private suspend fun thrownBy(block: suspend () -> Any?): Throwable? = try {
    block()
    null
} catch (e: Throwable) {
    currentCoroutineContext().ensureActive()
    e
}

internal const val ABSENT: String = "absent"
internal const val NULL: String = "null"
internal const val PRESENT: String = "present"

/** Whether [key] of [database] holds no record ([ABSENT]), a `null` ([NULL]), or a value (`"present"`). */
internal suspend fun rawState(database: String, key: String): String = idbCall("reading the raw record") { onSuccess, onError ->
    rawRecordState(database, key, onSuccess, onError)
}

/** The value under [key] of [database], or `null` for none or a `null`; read past the store's bridges. */
internal suspend fun rawGet(database: String, key: String): JsAny? = idbCall("reading the raw record") { onSuccess, onError ->
    rawRecord(database, key, onSuccess, onError)
}

/** Stores [value] under [key] of [database] as it is, `null` included. */
internal suspend fun rawPut(database: String, key: String, value: JsAny?) {
    idbCall<Unit>("writing the raw record") { onSuccess, onError -> rawPutRecord(database, key, value, { onSuccess(Unit) }, onError) }
}

/** When the tests' passes were issued, in epoch milliseconds. */
private const val ISSUED_AT = 1_700_000_000_000L

private fun layoutOf(seq: Long): ByteArray =
    Layout.encode("kuilt/persona-undeserializable-test", 1, listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (7 - it))).toByte() }))

@JsFun(
    """
    (dbName, key, onDone, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const open = indexedDB.open(dbName, 1);
            open.onupgradeneeded = (e) => e.target.result.createObjectStore('kv');
            open.onerror = (e) => onError(describe(e.target.error));
            open.onsuccess = (e) => {
                const db = e.target.result;
                const tx = db.transaction('kv', 'readonly');
                const kv = tx.objectStore('kv');
                const count = kv.count(key);
                const get = kv.get(key);
                tx.oncomplete = () => {
                    db.close();
                    onDone(count.result === 0 ? 'absent' : get.result === null ? 'null' : 'present');
                };
                tx.onabort = (ev) => { db.close(); onError(describe(ev.target.error)); };
            };
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun rawRecordState(dbName: String, key: String, onDone: (String) -> Unit, onError: (String) -> Unit)

@JsFun(
    """
    (dbName, key, onDone, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const open = indexedDB.open(dbName, 1);
            open.onupgradeneeded = (e) => e.target.result.createObjectStore('kv');
            open.onerror = (e) => onError(describe(e.target.error));
            open.onsuccess = (e) => {
                const db = e.target.result;
                const get = db.transaction('kv', 'readonly').objectStore('kv').get(key);
                get.onsuccess = () => { const v = get.result; db.close(); onDone(v === undefined ? null : v); };
                get.onerror = () => { db.close(); onError(describe(get.error)); };
            };
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun rawRecord(dbName: String, key: String, onDone: (JsAny?) -> Unit, onError: (String) -> Unit)

@JsFun(
    """
    (dbName, key, value, onDone, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            const open = indexedDB.open(dbName, 1);
            open.onupgradeneeded = (e) => e.target.result.createObjectStore('kv');
            open.onerror = (e) => onError(describe(e.target.error));
            open.onsuccess = (e) => {
                const db = e.target.result;
                const tx = db.transaction('kv', 'readwrite');
                tx.objectStore('kv').put(value, key);
                tx.oncomplete = () => { db.close(); onDone(); };
                tx.onabort = (ev) => { db.close(); onError(describe(ev.target.error)); };
            };
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun rawPutRecord(dbName: String, key: String, value: JsAny?, onDone: () -> Unit, onError: (String) -> Unit)

/**
 * Wraps `IDBObjectStore.prototype.get` and `IDBRequest.prototype.result`: a `get` of [key] on
 * [dbName] is marked, and reading a marked request's `result` once it is done is counted and, with
 * [throws], throws `DataCloneError`. A `put`, `add` or `delete` of [key] on [dbName] is counted too.
 * Undo with [restoreReads].
 */
@JsFun(
    """
    (dbName, key, throws) => {
        const requestProto = IDBRequest.prototype;
        const storeProto = IDBObjectStore.prototype;
        const realResult = Object.getOwnPropertyDescriptor(requestProto, 'result');
        const real = { get: storeProto.get, put: storeProto.put, add: storeProto.add, delete: storeProto.delete };
        const marked = new WeakSet();
        const rig = { firings: 0, writes: 0 };
        const ours = (store, query) => query === key && store.transaction.db.name === dbName;
        storeProto.get = function (query) {
            const request = real.get.apply(this, arguments);
            if (ours(this, query)) marked.add(request);
            return request;
        };
        storeProto.put = function (value, query) {
            if (ours(this, query)) rig.writes += 1;
            return real.put.apply(this, arguments);
        };
        storeProto.add = function (value, query) {
            if (ours(this, query)) rig.writes += 1;
            return real.add.apply(this, arguments);
        };
        storeProto.delete = function (query) {
            if (ours(this, query)) rig.writes += 1;
            return real.delete.apply(this, arguments);
        };
        Object.defineProperty(requestProto, 'result', {
            configurable: true,
            enumerable: realResult.enumerable,
            get() {
                if (marked.has(this) && this.readyState === 'done') {
                    rig.firings += 1;
                    if (throws) throw new DOMException('rigged: the record could not be deserialized', 'DataCloneError');
                }
                return realResult.get.call(this);
            },
        });
        rig.restore = () => {
            Object.defineProperty(requestProto, 'result', realResult);
            Object.assign(storeProto, real);
        };
        return rig;
    }
    """,
)
private external fun rigReads(dbName: String, key: String, throws: Boolean): JsAny

@JsFun("(rig) => rig.firings")
private external fun rigReadsAnswered(rig: JsAny): Int

@JsFun("(rig) => rig.writes")
private external fun rigWrites(rig: JsAny): Int

@JsFun("(rig) => rig.restore()")
private external fun restoreReads(rig: JsAny)
