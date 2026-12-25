@file:OptIn(ExperimentalCoroutinesApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.JsFun
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [IndexedDbDurableStore.clear] erases every record while other connections stay open, which is what
 * [IndexedDbDurableStore.drop] cannot do.
 *
 * A second connection stands for another tab: IndexedDB orders transactions by database, not by page.
 */
class IndexedDbClearTest {
    private val first = StoreKey("first")
    private val second = StoreKey("second")

    @Test
    fun clearErasesEveryRecordWhileAnotherConnectionStaysOpen() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-clear-erases"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        val otherTab = IndexedDbDurableStore.open(name)
        try {
            store.write(first, byteArrayOf(1))
            otherTab.write(second, byteArrayOf(2))
            // The precondition: both records are there, so an absence afterwards is the clear's doing.
            val before = listOf(store.read(first), store.read(second))

            store.clear()

            val after = listOf(otherTab.read(first), otherTab.read(second))
            otherTab.write(second, byteArrayOf(3))
            val rewritten = store.read(second)
            assertAll(
                { assertTrue(before.all { it != null }, "rig: both records were written") },
                { assertTrue(after.all { it == null }, "a record survived the clear: ${after.map { it?.toList() }}") },
                { assertContentEquals(byteArrayOf(3), rewritten, "both connections must still work after a clear") },
            )
        } finally {
            store.close()
            otherTab.close()
            deleteDatabase(name)
        }
    }

    /**
     * The calls start in one JavaScript turn, so all their transactions are queued before any has
     * run, and only the order they started in separates the writes. The later one rewrites a key the
     * earlier ones wrote: a clear that listed the keys and deleted them in a second transaction would
     * take it.
     */
    @Test
    fun clearErasesAWriteQueuedBeforeItAndKeepsOneQueuedAfterIt() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-clear-order"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        val otherTab = IndexedDbDurableStore.open(name)
        try {
            val earlier = launch(start = CoroutineStart.UNDISPATCHED) { otherTab.write(first, byteArrayOf(1)) }
            val earlierToo = launch(start = CoroutineStart.UNDISPATCHED) { otherTab.write(second, byteArrayOf(1)) }
            val clearing = launch(start = CoroutineStart.UNDISPATCHED) { store.clear() }
            val later = launch(start = CoroutineStart.UNDISPATCHED) { otherTab.write(second, byteArrayOf(2)) }
            val allQueued = earlier.isActive && earlierToo.isActive && later.isActive
            joinAll(earlier, earlierToo, clearing, later)

            val earlierRecord = store.read(first)
            val laterRecord = store.read(second)
            assertAll(
                { assertTrue(allQueued, "rig: a write had finished before the clear was queued behind it") },
                { assertNull(earlierRecord, "the write queued before the clear survived it") },
                { assertContentEquals(byteArrayOf(2), laterRecord, "the clear took a write queued after it") },
            )
        } finally {
            store.close()
            otherTab.close()
            deleteDatabase(name)
        }
    }

    /**
     * [IndexedDbDurableStore.clear] returns on the transaction's `complete` and not on the request's
     * `success`, which comes first and promises nothing yet. The caller runs unconfined, so it resumes
     * inside the callback that answered it and sees the transaction as it was at that moment.
     */
    @Test
    fun clearReturnsOnlyOnceItsTransactionHasCompleted() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-clear-complete"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        val ended = CompletableDeferred<Unit>()
        val rig = watchReadwrite(name, abort = false) { ended.complete(Unit) }
        try {
            var endWhenItReturned: String? = null
            val clearing = launch(UnconfinedTestDispatcher(testScheduler)) {
                store.clear()
                endWhenItReturned = transactionEnd(rig)
            }
            ended.await()
            clearing.join()

            assertEquals("complete", endWhenItReturned, "how the transaction stood when clear returned")
        } finally {
            stopWatching(rig)
            store.close()
            deleteDatabase(name)
        }
    }

    /**
     * The rig aborts the transaction once the clear request has succeeded, as a commit the disk refuses
     * does, so no request error fires and only the `abort` event tells. The outcome is read a turn after
     * that event: a clear that never answers then reads as no outcome, not as a test that hangs.
     */
    @Test
    fun clearThrowsWhenItsTransactionAbortsAndErasesNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-clear-abort"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        store.write(first, byteArrayOf(1))
        val ended = CompletableDeferred<Unit>()
        val rig = watchReadwrite(name, abort = true) { ended.complete(Unit) }
        try {
            var outcome: Result<Unit>? = null
            val clearing = launch(UnconfinedTestDispatcher(testScheduler)) {
                outcome = try {
                    store.clear()
                    Result.success(Unit)
                } catch (thrown: Throwable) {
                    currentCoroutineContext().ensureActive()
                    Result.failure(thrown)
                }
            }
            ended.await()
            clearing.cancelAndJoin()

            val end = transactionEnd(rig)
            val kept = store.read(first)
            assertAll(
                { assertEquals("abort", end, "rig: the transaction was aborted") },
                { assertNotNull(outcome, "clear had not answered after its transaction aborted") },
                { assertTrue(outcome?.exceptionOrNull() is Exception, "clear must throw an Exception: $outcome") },
                { assertContentEquals(byteArrayOf(1), kept, "an aborted clear must keep the record") },
            )
        } finally {
            stopWatching(rig)
            store.close()
            deleteDatabase(name)
        }
    }

    /** `db.transaction` throws synchronously on a closed connection, and that must arrive as an [Exception] (#3143). */
    @Test
    fun clearOnAClosedStoreThrowsAnExceptionAndErasesNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-clear-closed"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        store.write(first, byteArrayOf(1))
        store.close()

        val failure = try {
            store.clear()
            null
        } catch (thrown: Throwable) {
            currentCoroutineContext().ensureActive()
            thrown
        }

        val reopened = IndexedDbDurableStore.open(name)
        val kept = try { reopened.read(first) } finally {
            reopened.close()
            deleteDatabase(name)
        }
        assertAll(
            { assertNotNull(failure, "clear returned normally on a closed store") },
            { assertTrue(failure is Exception, "clear threw something that is not an Exception: $failure") },
            { assertContentEquals(byteArrayOf(1), kept, "a clear that threw must have erased nothing here") },
        )
    }
}

/**
 * Wrap `IDBDatabase.prototype.transaction` so each `readwrite` transaction on [dbName] records how it
 * ended, before the store's own handlers hear of it, and calls [onEnd] a turn later. When [abort], a
 * request of the rig's own, queued behind the store's, aborts the transaction. Undo with [stopWatching].
 */
@JsFun(
    """
    (dbName, abort, onEnd) => {
        const proto = IDBDatabase.prototype;
        const original = proto.transaction;
        const rig = { end: 'open', restore: () => { proto.transaction = original; } };
        proto.transaction = function (names, mode, options) {
            const tx = original.apply(this, arguments);
            if (this.name === dbName && mode === 'readwrite') {
                const ended = (how) => () => { rig.end = how; setTimeout(() => onEnd(), 0); };
                tx.addEventListener('complete', ended('complete'));
                tx.addEventListener('abort', ended('abort'));
                if (abort) queueMicrotask(() => {
                    tx.objectStore('kv').count().onsuccess = () => tx.abort();
                });
            }
            return tx;
        };
        return rig;
    }
    """,
)
private external fun watchReadwrite(dbName: String, abort: Boolean, onEnd: () -> Unit): JsAny

/** How the last watched transaction ended: `complete`, `abort`, or `open` while it has not. */
@JsFun("(rig) => rig.end")
private external fun transactionEnd(rig: JsAny): String

@JsFun("(rig) => rig.restore()")
private external fun stopWatching(rig: JsAny)
