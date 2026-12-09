@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.JsFun
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [IndexedDbDurableStore.drop] erases a database wholesale, and fails loudly when it cannot (#3007).
 *
 * The erase is checked two ways, because each misses something the other sees: reading the written
 * keys back through a fresh connection shows the records are gone, and `indexedDB.databases()` shows
 * the database itself is gone rather than merely emptied.
 */
class IndexedDbDropTest {

    @Test
    fun dropErasesEveryKeyAndTheDatabaseItself() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-drop-erases"
        deleteDatabase(name)
        val first = StoreKey("first")
        val second = StoreKey("second")
        val store = IndexedDbDurableStore.open(name)
        store.write(first, byteArrayOf(1, 2))
        store.write(second, byteArrayOf(3))
        // The precondition: both records and the database exist before the drop, so an absence
        // afterwards is the drop's doing and not a write that never landed.
        val firstBefore = store.read(first)
        val secondBefore = store.read(second)
        store.close()
        val listedBefore = name in databaseNames()

        IndexedDbDurableStore.drop(name)

        val listedAfter = name in databaseNames()
        val reopened = IndexedDbDurableStore.open(name)
        val (firstAfter, secondAfter) = try {
            reopened.read(first) to reopened.read(second)
        } finally {
            reopened.close()
            deleteDatabase(name)
        }
        assertAll(
            { assertContentEquals(byteArrayOf(1, 2), firstBefore, "rig: the first key was written") },
            { assertContentEquals(byteArrayOf(3), secondBefore, "rig: the second key was written") },
            { assertTrue(listedBefore, "rig: indexedDB.databases() lists the database before the drop") },
            { assertFalse(listedAfter, "indexedDB.databases() still lists '$name' after drop") },
            { assertNull(firstAfter, "the first key survived the drop") },
            { assertNull(secondAfter, "the second key survived the drop") },
        )
    }

    @Test
    fun droppingADatabaseThatDoesNotExistSucceeds() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-drop-absent"
        deleteDatabase(name)
        check(name !in databaseNames()) { "rig: '$name' exists before the test" }

        IndexedDbDurableStore.drop(name)

        assertFalse(name in databaseNames(), "dropping an absent database created it")
    }

    /**
     * A connection still open on the database blocks the delete, and the drop must throw rather than
     * return as if it were done. IndexedDB does not cancel a blocked delete: it stays queued and runs
     * once the last connection closes, so the test closes the blocker and shows the queued delete then
     * landing — the indeterminate outcome [IndexedDbDurableStore.drop]'s KDoc promises.
     */
    @Test
    fun aDropBlockedByAnOpenConnectionThrows() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-drop-blocked"
        deleteDatabase(name)
        val key = StoreKey("held")
        val blocker = IndexedDbDurableStore.open(name)
        blocker.write(key, byteArrayOf(7))
        val heldBefore = blocker.read(key)

        val failure = try {
            IndexedDbDurableStore.drop(name)
            null
        } catch (thrown: Throwable) {
            currentCoroutineContext().ensureActive()
            thrown
        }

        blocker.close()
        // Opened after the blocked delete, so it queues behind it and sees what the delete left.
        val afterwards = IndexedDbDurableStore.open(name)
        val heldAfter = try { afterwards.read(key) } finally {
            afterwards.close()
            deleteDatabase(name)
        }
        assertAll(
            { assertContentEquals(byteArrayOf(7), heldBefore, "rig: the key was written") },
            { assertNotNull(failure, "drop returned normally while another connection held the database") },
            {
                assertTrue(
                    failure is Exception,
                    "drop threw ${failure?.let { it::class.simpleName }}, which is not an Exception: $failure",
                )
            },
            { assertTrue(failure?.message.orEmpty().startsWith("Blocked"), "unexpected failure: $failure") },
            { assertNull(heldAfter, "the queued delete did not run once the blocking connection closed") },
        )
    }

    /**
     * Where the page has no IndexedDB, `indexedDB.deleteDatabase` throws synchronously, and that throw
     * must reach the caller as an [Exception] (#3143), not as a `JsException` past its
     * `catch (e: Exception)`.
     */
    @Test
    fun dropWhereIndexedDbIsMissingThrowsAnException() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        hideIndexedDb()
        val failure = try {
            check(!indexedDbVisible()) { "rig: indexedDB is still visible after hiding it" }
            try {
                IndexedDbDurableStore.drop("kuilt-store-drop-no-indexeddb")
                null
            } catch (thrown: Throwable) {
                currentCoroutineContext().ensureActive()
                thrown
            }
        } finally {
            restoreIndexedDb()
        }

        assertAll(
            { assertTrue(indexedDbVisible(), "rig: indexedDB is visible again once restored") },
            { assertNotNull(failure, "drop must fail when the page has no IndexedDB") },
            {
                assertTrue(
                    failure is Exception,
                    "drop threw ${failure?.let { it::class.simpleName }}, which is not an Exception: $failure",
                )
            },
        )
    }
}

/** The names `indexedDB.databases()` lists for this origin. */
private suspend fun databaseNames(): Set<String> {
    val names = CompletableDeferred<Set<String>>()
    idbDatabaseNames(
        onSuccess = { joined -> names.complete(joined.split('\n').filter { it.isNotEmpty() }.toSet()) },
        onError = { message -> names.completeExceptionally(IllegalStateException(message)) },
    )
    return names.await()
}

/** List the database names, newline-joined: a `String` crosses the bridge where an array does not. */
@JsFun(
    """
    (onSuccess, onError) => {
        indexedDB.databases().then(
            (dbs) => onSuccess(dbs.map((d) => d.name).join('\n')),
            (e) => onError(String(e)),
        );
    }
    """,
)
private external fun idbDatabaseNames(onSuccess: (String) -> Unit, onError: (String) -> Unit)
