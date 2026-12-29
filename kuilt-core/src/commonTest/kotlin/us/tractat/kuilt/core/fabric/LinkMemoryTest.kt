package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class LinkMemoryTest {
    private val ann = PeerId("ann")

    @Test
    fun eachIdHasItsOwn() {
        val memories = LinkMemories()
        val mine = memories.of(ann)
        assertAll(
            { assertSame(mine, memories.of(ann)) },
            { assertEquals(ann, mine.selfId) },
            { assertEquals(PeerId("bob"), memories.of(PeerId("bob")).selfId) },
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
}
