package us.tractat.kuilt.session.election

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ElectHostTest {
    @Test
    fun `elects the lowest PeerId by value`() {
        val peers = setOf(PeerId("ccc"), PeerId("aaa"), PeerId("bbb"))
        assertEquals(PeerId("aaa"), electHost(peers))
    }

    @Test
    fun `single peer elects itself`() {
        assertEquals(PeerId("solo"), electHost(setOf(PeerId("solo"))))
    }

    @Test
    fun `empty set fails fast`() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { electHost(emptySet()) } },
            { assertFailsWith<IllegalArgumentException> { electHost(emptySet(), emptyMap()) } },
        )
    }

    @Test
    fun `a higher priority wins and a tie falls to the lowest id`() {
        val peers = setOf(PeerId("aaa"), PeerId("bbb"), PeerId("ccc"), PeerId("ddd"))
        assertAll(
            { assertEquals(PeerId("ccc"), electHost(peers, mapOf(PeerId("ccc") to 1))) },
            { assertEquals(PeerId("bbb"), electHost(peers, mapOf(PeerId("bbb") to 2, PeerId("ddd") to 2))) },
            { assertEquals(PeerId("aaa"), electHost(peers, emptyMap())) },
            { assertEquals(electHost(peers), electHost(peers, peers.associateWith { 7 })) },
        )
    }

    @Test
    fun `a peer missing from the priorities counts as zero`() {
        val peers = setOf(PeerId("aaa"), PeerId("bbb"))
        assertAll(
            { assertEquals(PeerId("aaa"), electHost(peers, mapOf(PeerId("bbb") to 0))) },
            { assertEquals(PeerId("bbb"), electHost(peers, mapOf(PeerId("bbb") to 1))) },
            { assertEquals(PeerId("bbb"), electHost(peers, mapOf(PeerId("bbb") to 1, PeerId("zzz") to 9))) },
        )
    }

    /** The answer depends on what the set and the map hold, never on the order they were built in. */
    @Test
    fun `every insertion order elects the same host`() {
        val ids = listOf("ddd", "bbb", "aaa", "ccc").map(::PeerId)
        val priorities = mapOf(PeerId("bbb") to 3, PeerId("ddd") to 3, PeerId("ccc") to 1)
        val orders = permutations(ids)
        val hosts = orders.map { order ->
            val inOrder = LinkedHashMap<PeerId, Int>()
            order.forEach { id -> priorities[id]?.let { inOrder[id] = it } }
            electHost(LinkedHashSet(order), inOrder)
        }
        assertAll(
            { assertEquals(24, orders.size) },
            { assertEquals(setOf(PeerId("bbb")), hosts.toSet()) },
        )
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items) else items.indices.flatMap { i -> permutations(items - items[i]).map { listOf(items[i]) + it } }
}
