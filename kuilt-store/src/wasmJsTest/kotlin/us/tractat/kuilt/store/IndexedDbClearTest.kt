package us.tractat.kuilt.store

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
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
     * The three calls start in one JavaScript turn, so all three transactions are queued before any has
     * run, and only the order they started in separates the two writes.
     */
    @Test
    fun clearErasesAWriteQueuedBeforeItAndKeepsOneQueuedAfterIt() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val name = "kuilt-store-clear-order"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        val otherTab = IndexedDbDurableStore.open(name)
        try {
            val earlier = launch(start = CoroutineStart.UNDISPATCHED) { otherTab.write(first, byteArrayOf(1)) }
            val clearing = launch(start = CoroutineStart.UNDISPATCHED) { store.clear() }
            val later = launch(start = CoroutineStart.UNDISPATCHED) { otherTab.write(second, byteArrayOf(2)) }
            val allQueued = earlier.isActive && later.isActive
            joinAll(earlier, clearing, later)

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
