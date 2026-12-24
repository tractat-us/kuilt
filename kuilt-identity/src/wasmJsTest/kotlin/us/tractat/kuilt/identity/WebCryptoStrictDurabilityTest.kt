@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every readwrite transaction [WebCryptoDeviceKeyStore] opens on its database asks for
 * `durability: 'strict'` (#3997): the device key's put and delete, each persona record, and the
 * grants record it writes through `IndexedDbDurableStore`.
 *
 * A readwrite transaction is `relaxed` by default in every current browser, and then `complete`
 * fires before the bytes reach the disk. A power cut after the key was made could then lose it, and
 * the device would come back under another name.
 *
 * **What this pins, and what it cannot.** No test in a page can tell a flushed write from a buffered
 * one. What it can see is the request: the rig wraps `IDBDatabase.prototype.transaction`, records
 * the `durability` every readwrite call on this test's database passed, and puts the original back
 * in a `finally`. Each phase's list is compared whole, so a phase whose rig saw no transaction reads
 * as `[]`, not green.
 */
class WebCryptoStrictDurabilityTest {

    @Test
    fun everyReadwriteTransactionOnTheDatabaseIsStrictlyDurable() = runTest {
        val database = freshDatabase()
        val store = WebCryptoDeviceKeyStore(database, IndexedDbGrantMedium(database)) {}

        val making = recording(database) { store.deviceKey() }
        val persona = recording(database) { store.newPersonaKey() }
        val forgetting = recording(database) { store.forget() }

        assertAll(
            { assertEquals(listOf("strict"), making, "making the device key: its put") },
            { assertEquals(listOf("strict"), persona, "a new persona key: its record's put") },
            {
                assertEquals(
                    listOf("strict", "strict", "strict"),
                    forgetting,
                    "forget: the grants delete, the persona record's delete, the device key's delete",
                )
            },
        )
    }

    private suspend fun recording(database: String, block: suspend () -> Unit): List<String> {
        val recorder = recordReadwriteDurability(database)
        try {
            block()
            return recordedDurabilities(recorder).split(',').filter { it.isNotEmpty() }
        } finally {
            stopRecording(recorder)
        }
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
