package us.tractat.kuilt.raft

import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The keys a member keeps its log under, and the client id that a member makes for itself (#4572).
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Under another key a member finds no log and no vote, and can vote twice in one term. A
 * member that does not know the `auto:` form keeps every such id for good.
 */
class RaftNamesGoldenVectorTest {

    // wire vectors: the names in a member's log
    @Test
    fun theKeys() = assertAll(
        { assertEquals("raft/meta", DurableStoreRaftStorage.META_KEY.name) },
        { assertEquals("raft/log", DurableStoreRaftStorage.LOG_KEY.name) },
        { assertEquals("raft/snapshot", DurableStoreRaftStorage.SNAPSHOT_KEY.name) },
    )

    @Test
    fun aMembersOwnClientId() = assertEquals("auto:n1-0001020304050607", ClientId.auto(NodeId("n1"), Counting()).value)
    // end of wire vectors

    /** Gives the bytes 0, 1, 2 and so on. */
    private class Counting : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { for (i in fromIndex until toIndex) it[i] = i.toByte() }
    }
}
