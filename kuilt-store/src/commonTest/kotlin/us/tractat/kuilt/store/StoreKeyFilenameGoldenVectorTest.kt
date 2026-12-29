package us.tractat.kuilt.store

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The file that a key's value is in (#4572).
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. An app that is updated looks for its data under the new name, and finds none.
 */
class StoreKeyFilenameGoldenVectorTest {

    @Test
    fun aKeyHasOneFileName() = assertAll(
        // wire vectors: the file names of a store
        { assertBothWays("otel%2Elogs%2Eseg%2E17", "otel.logs.seg.17") },
        { assertBothWays("raft%2Flog", "raft/log") },
        { assertBothWays("device-key", "device-key") },
        { assertBothWays("%41%5F%25%20z", "A_% z") },
        { assertBothWays("caf%C3%A9", "café") },
        // end of wire vectors
    )

    private fun assertBothWays(filename: String, key: String) = assertAll(
        { assertEquals(filename, StoreKey(key).filename) },
        { assertEquals(key, decodeStoreKeyName(filename)) },
    )
}
