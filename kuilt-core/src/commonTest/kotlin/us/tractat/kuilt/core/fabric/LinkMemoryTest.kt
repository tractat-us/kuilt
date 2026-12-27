package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class LinkMemoryTest {
    private val memory = LinkMemory(PeerId("me"))
    private val ann = PeerId("ann")

    @Test
    fun eachPeerLetGoCountsOnce() {
        val before = memory.drops
        repeat(3) { memory.dropped() }
        assertEquals(listOf(0L, 3L), listOf(before, memory.drops))
    }

    /** A living far end echoes what it was told before, which is less than the count or the same. */
    @Test
    fun onlyAnEchoAboveTheCountMovesIt() {
        repeat(4) { memory.dropped() }
        val after = listOf(0L, 3L, 4L, 7L, 7L).map { echo ->
            told(ann, heard = echo)
            memory.drops
        }
        assertEquals(listOf(4L, 4L, 4L, 8L, 8L), after)
    }

    @Test
    fun theHighestCountOfEachPeerIsKept() {
        told(ann, drops = 7)
        told(ann, drops = 2)
        told(PeerId("bob"), drops = 1)
        assertEquals(listOf(7L, 1L, 0L), listOf(ann, PeerId("bob"), PeerId("carl")).map(memory::heardFrom))
    }

    /** A far end can name any count. */
    @Test
    fun theCountStopsAtTheTop() {
        told(ann, heard = Long.MAX_VALUE)
        val echoed = memory.drops
        memory.dropped()
        assertEquals(listOf(Long.MAX_VALUE, Long.MAX_VALUE), listOf(echoed, memory.drops))
    }

    @Test
    fun thePeerHeardFromLongestAgoFallsOut() {
        val peers = List(1_025) { PeerId("$it") }
        peers.take(1_024).forEach { told(it, drops = 1) }
        told(peers[0], drops = 1)
        told(peers[1_024], drops = 1)
        assertEquals(listOf(1L, 0L, 1L, 1L), listOf(0, 1, 2, 1_024).map { memory.heardFrom(peers[it]) })
    }

    @Test
    fun eachIdHasItsOwn() {
        val memories = LinkMemories()
        val mine = memories.of(ann)
        mine.dropped()
        val other = memories.of(PeerId("bob"))
        assertAll(
            { assertSame(mine, memories.of(ann)) },
            { assertEquals(ann, mine.selfId) },
            { assertEquals(0, other.drops, "nothing of one shows in the other") },
        )
    }

    @Test
    fun theIdAskedForLongestAgoFallsOut() {
        val memories = LinkMemories()
        val ids = List(1_025) { PeerId("$it") }
        val first = ids.take(1_024).map(memories::of)
        memories.of(ids[0])
        memories.of(ids[1_024])
        assertAll(
            { assertSame(first[0], memories.of(ids[0]), "asked for since") },
            { assertNotSame(first[1], memories.of(ids[1])) },
        )
    }

    private fun told(peer: PeerId, drops: Long = 0, heard: Long = 0) =
        memory.told(peer, ReplaceableSettings(ByteArray(ReplaceableSettings.NONCE_BYTES), drops, heard))
}
