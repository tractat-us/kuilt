@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.store

import kotlinx.coroutines.test.runTest
import kotlin.JsFun
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every readwrite transaction [IndexedDbDurableStore] opens asks for `durability: 'strict'` (#3997).
 *
 * A readwrite transaction is `relaxed` by default in every current browser, and then `complete`
 * fires once the change reaches the OS buffer, before it reaches the disk. Strict makes `complete`
 * wait for the flush, which is the commit [DurableStore.write] promises.
 *
 * **What this pins, and what it cannot.** No test in a page can tell a flushed write from a buffered
 * one: that needs a power cut. What it can see is the request. The rig wraps
 * `IDBDatabase.prototype.transaction` for the duration of the test, records the `durability` every
 * readwrite call on this test's database passed, and puts the original back in a `finally`. So a
 * green here says the store asks for strict on every write, delete and clear, not that the browser honours
 * it. The recorded list is compared whole, so a rig that saw no transaction reads as `[]`, not green.
 */
class IndexedDbStrictDurabilityTest {

    @Test
    fun everyWriteDeleteAndClearOpensAStrictlyDurableTransaction() = runTest {
        val name = "kuilt-store-strict-durability"
        deleteDatabase(name)
        val store = IndexedDbDurableStore.open(name)
        val recorder = recordReadwriteDurability(name)
        val recorded = try {
            store.write(StoreKey("k"), byteArrayOf(1, 2, 3))
            store.delete(StoreKey("k"))
            store.clear()
            recordedDurabilities(recorder).split(',').filter { it.isNotEmpty() }
        } finally {
            stopRecording(recorder)
            store.close()
        }

        assertEquals(listOf("strict", "strict", "strict"), recorded, "the write's, the delete's and the clear's readwrite transactions")
    }
}

/**
 * Wrap `IDBDatabase.prototype.transaction` so every `readwrite` call on database [dbName] records the
 * `durability` it was opened with, or `(none)` where it passed no options. Undo with [stopRecording].
 */
@JsFun(
    """
    (dbName) => {
        const proto = IDBDatabase.prototype;
        const original = proto.transaction;
        const calls = [];
        proto.transaction = function (names, mode, options) {
            if (this.name === dbName && mode === 'readwrite') {
                calls.push(options && options.durability !== undefined ? String(options.durability) : '(none)');
            }
            return original.apply(this, arguments);
        };
        return { calls: calls, restore: () => { proto.transaction = original; } };
    }
    """,
)
private external fun recordReadwriteDurability(dbName: String): JsAny

@JsFun("(recorder) => recorder.calls.join(',')")
private external fun recordedDurabilities(recorder: JsAny): String

@JsFun("(recorder) => recorder.restore()")
private external fun stopRecording(recorder: JsAny)
