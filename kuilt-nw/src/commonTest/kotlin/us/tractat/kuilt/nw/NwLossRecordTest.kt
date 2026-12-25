package us.tractat.kuilt.nw

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a seam keeps about peers it has lost, and that it does not grow with every peer that has come and gone (#4368). */
class NwLossRecordTest {
    private fun peer(n: Int) = PeerId("peer-$n")
    private fun link(n: Int) = NwConnectionId("link-$n")

    @Test
    fun aLinkThatWasOpenIsRememberedUntilItIsSettled() {
        val record = NwLossRecord(cap = 4)
        record.lost(peer(1), live = link(1), unsettled = setOf(link(2), link(3)))
        record.lost(peer(2), live = link(4), unsettled = setOf(link(2)))
        val before = record.wasOpen(peer(1), link(2)) to record.wasOpen(peer(2), link(3))
        record.settled(link(2))

        assertAll(
            { assertEquals(true to false, before) },
            { assertFalse(record.wasOpen(peer(1), link(2))) },
            { assertTrue(record.wasOpen(peer(1), link(3))) },
            { assertEquals(1, record.peersWithOpenLinks, "nothing is left of the second peer") },
        )
    }

    @Test
    fun theLostLinksOfAPeerComeOutOnceOldestFirst() {
        val record = NwLossRecord(cap = 4)
        listOf(1, 2, 3).forEach { record.lost(peer(1), live = link(it), unsettled = emptySet()) }
        record.settled(link(2)) // every lost link is settled, and its place still matters

        assertAll(
            { assertEquals(listOf(link(1), link(2), link(3)), record.takeLostLinks(peer(1))) },
            { assertEquals(emptyList(), record.takeLostLinks(peer(1))) },
        )
    }

    @Test
    fun pastTheCapThePeerLostLongestAgoIsForgotten() {
        val record = NwLossRecord(cap = 2)
        listOf(1, 2, 1, 3).forEach { record.lost(peer(it), live = link(it), unsettled = setOf(link(9))) }

        assertAll(
            { assertFalse(record.wasOpen(peer(2), link(9))) },
            { assertTrue(record.wasOpen(peer(1), link(9)), "it was lost again since") },
            { assertTrue(record.wasOpen(peer(3), link(9))) },
            { assertEquals(emptyList(), record.takeLostLinks(peer(2))) },
            { assertEquals(listOf(link(1), link(1)), record.takeLostLinks(peer(1))) },
            { assertEquals(2, record.peersWithOpenLinks) },
        )
    }
}
