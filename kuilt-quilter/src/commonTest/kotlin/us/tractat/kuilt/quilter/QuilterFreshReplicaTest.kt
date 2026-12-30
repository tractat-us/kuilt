@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes

private val CODEC = QuiltCodec(ORSet.serializer(String.serializer()))

/** A `Quilter` that is given no replica id writes under a new one, so what an earlier one wrote is never named again (#4821). */
class QuilterFreshReplicaTest {

    private val restarting = PeerId("phone")

    @Test
    fun `two ids of one peer differ and begin with its own`() {
        val ids = List(1_000) { freshReplicaId(restarting).value }
        assertAll(
            { assertEquals(1_000, ids.toSet().size, "each is new") },
            { assertEquals(emptyList(), ids.filterNot { Regex("phone#[0-9a-z]{14}").matches(it) }, "in one form") },
        )
    }

    /** The first half of a UUID holds four fixed bits, and two of them would fix these bits of the first seven digits. */
    @Test
    fun `no bit of the random part is fixed`() {
        val firstHalves = List(1_000) { freshReplicaId(restarting).value.substringAfterLast('#').take(7).toLong(36) }
        assertEquals(setOf(0L, 1L, 2L, 3L), firstHalves.map { (it shr 12) and 3L }.toSet())
    }

    @Test
    fun `ids are ordered as their peers are`() {
        val peers = listOf("p", "p-1", "p1", "p10", "p2", "pa", "q").map(::PeerId)
        val ids = peers.map(::freshReplicaId)
        assertEquals(ids, ids.sorted())
    }

    /** A room takes a peer id of any length, and a [JsonCrdt] no replica id over 256 bytes. */
    @Test
    fun `an id for a peer with a very long one is short enough to write a document`() {
        val names = listOf("p".repeat(60_000), "é".repeat(200), "x" + "é".repeat(200), "xx" + "\uD83D\uDE00".repeat(100), "xyz" + "語".repeat(100), "p".repeat(127) + "\uD83D\uDE00")
        val ids = names.map { freshReplicaId(PeerId(it)) }
        assertAll(
            { assertEquals(List(names.size) { true }, names.zip(ids) { name, id -> name.startsWith(id.value.substringBeforeLast('#')) }, "begins with the peer's") },
            { assertEquals(listOf(143, 143, 142, 141, 141, 142), ids.map { it.value.encodeToByteArray().size }, "bytes") },
        )
    }

    @Test
    fun `an id for a peer of 128 bytes holds the whole of it`() {
        assertEquals("p".repeat(128), freshReplicaId(PeerId("p".repeat(128))).value.substringBeforeLast('#'))
    }

    @Test
    fun `a peer that starts again writes under another id`() = runTest {
        val loom = InMemoryLoom()
        val host = quilterOn(loom.host(Pattern("list")), 1)
        val first = start(loom, run = 1)
        first.mutate { it.add(first.replica, "milk") }
        testScheduler.advanceTimeBy(2.minutes)
        assertEquals(setOf("milk"), host.state.value.elements, "rig: the host has the first write")
        stop(first)

        val second = start(loom, run = 2)
        second.mutate { it.add(second.replica, "eggs") }
        testScheduler.advanceTimeBy(10.minutes)

        assertAll(
            { assertNotEquals(first.replica, second.replica) },
            { assertEquals(setOf("milk", "eggs"), host.state.value.elements, "at the host") },
            { assertEquals(setOf("milk", "eggs"), second.state.value.elements, "at the peer") },
        )
    }

    /** Each start is back before the last would be evicted, so eviction finds only the newest id of the peer. */
    @Test
    fun `a digest does not grow with each start of a peer`() = runTest {
        assertEquals(2, digestAfterStarts(others = 0).entries.size, "the host, and the phone as it is now")
    }

    @Test
    fun `nor does it in a room of four`() = runTest {
        assertEquals(4, digestAfterStarts(others = 2).entries.size, "the four as they are now")
    }

    /**
     * One member is linked to the phone two minutes later than the host is. By then the host has forgotten the id before, which
     * that member's digests still name. So the host must not take it back from them, or neither of the two ever lets it go.
     */
    @Test
    fun `nor does it where one member hears of each start later than another`() = runTest {
        val loom = InMemoryLoom()
        val hostSeam = DigestSeam(loom.host(Pattern("list")))
        val host = quilterOn(hostSeam, 1)
        val lateSeam = LateSeam(loom.join(InMemoryTag("late")), restarting)
        val late = quilterOn(lateSeam, 2)
        host.mutate { it.add(host.replica, "host") }
        late.mutate { it.add(late.replica, "late") }
        repeat(STARTS) { run ->
            lateSeam.hide()
            val phone = start(loom, run)
            phone.mutate { it.add(phone.replica, "item-$run") }
            testScheduler.advanceTimeBy(2.minutes)
            lateSeam.show()
            testScheduler.advanceTimeBy(3.minutes)
            stop(phone)
            lateSeam.show()
        }
        testScheduler.advanceTimeBy(60.minutes)

        val items = List(STARTS) { "item-$it" }.toSet() + "host" + "late"
        assertAll(
            { assertEquals(setOf(host.replica, late.replica), hostSeam.lastSeen.entries.keys, "in the host's digest") },
            { assertEquals(items, host.state.value.elements, "at the host") },
            { assertEquals(items, late.state.value.elements, "at the other member") },
        )
    }

    /** It gets what the phone wrote in the host's whole states, and forgets no peer, so nothing would ever take an id out of its digest. */
    @Test
    fun `nor does it at a member that has no link to the phone`() = runTest {
        val loom = InMemoryLoom()
        val hostSeam = DigestSeam(loom.host(Pattern("list")))
        val host = quilterOn(hostSeam, 1)
        val farSeam = LateSeam(loom.join(InMemoryTag("far")), restarting)
        val farDigests = DigestSeam(farSeam)
        val far = quilterOn(farDigests, 2)
        host.mutate { it.add(host.replica, "host") }
        far.mutate { it.add(far.replica, "far") }
        repeat(STARTS) { run ->
            farSeam.hide()
            val phone = start(loom, run)
            phone.mutate { it.add(phone.replica, "item-$run") }
            testScheduler.advanceTimeBy(4.minutes)
            stop(phone)
        }
        testScheduler.advanceTimeBy(60.minutes)

        val items = List(STARTS) { "item-$it" }.toSet() + "host" + "far"
        assertAll(
            { assertEquals(setOf(host.replica, far.replica), hostSeam.lastSeen.entries.keys, "in the host's digest") },
            { assertEquals(setOf(host.replica, far.replica), farDigests.lastSeen.entries.keys, "in the far member's digest") },
            { assertEquals(items, far.state.value.elements, "at the far member") },
        )
    }

    /** The vector in the host's last digest, after a phone has started [STARTS] times and each member has written. */
    private suspend fun TestScope.digestAfterStarts(others: Int): VersionVector {
        val loom = InMemoryLoom()
        val hostSeam = DigestSeam(loom.host(Pattern("list")))
        val host = quilterOn(hostSeam, 1)
        val members = listOf(host) + List(others) { quilterOn(loom.join(InMemoryTag("other-$it")), 2 + it) }
        members.forEachIndexed { index, member -> member.mutate { it.add(member.replica, "member-$index") } }
        repeat(STARTS) { run ->
            val phone = start(loom, run)
            phone.mutate { it.add(phone.replica, "item-$run") }
            testScheduler.advanceTimeBy(2.minutes)
            if (run < STARTS - 1) stop(phone)
        }
        testScheduler.advanceTimeBy(20.minutes)
        assertEquals(STARTS + members.size, host.state.value.elements.size, "rig: the host heard every start")
        return hostSeam.lastSeen
    }

    private suspend fun TestScope.start(loom: InMemoryLoom, run: Int): Quilter<ORSet<String>> {
        val seam = loom.weave(Rendezvous.Existing(InMemoryTag("run-$run"), selfId = restarting))
        return quilterOn(seam, seed = 100 + run).also { seams[it] = seam }
    }

    private val seams = mutableMapOf<Quilter<*>, Seam>()

    private suspend fun stop(quilter: Quilter<*>) {
        quilter.close()
        seams.getValue(quilter).close()
    }

    private fun TestScope.quilterOn(seam: Seam, seed: Int): Quilter<ORSet<String>> = Quilter(
        seam = seam,
        initial = ORSet.empty(),
        valueSerializer = CODEC.stateSerializer,
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed),
    )

    /** Keeps the vector of the last digest that [delegate] sent. */
    private class DigestSeam(private val delegate: Seam) : Seam by delegate {
        var lastSeen: VersionVector = VersionVector.EMPTY
            private set

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            (CODEC.decode(payload) as? QuiltMessage.VectorDigest)?.let { lastSeen = it.seen }
            delegate.sendTo(peer, payload)
        }
    }

    /** A link that does not carry what [phone] sends, nor list it, while it is hidden. */
    private class LateSeam(private val delegate: Seam, private val phone: PeerId) : Seam by delegate {
        private var hidden = false
        override val peers = MutableStateFlow(Roster(delegate.selfId, delegate.peers.value))
        override val incoming: Flow<Swatch> = delegate.incoming.filterNot { hidden && it.sender == phone }

        fun hide() {
            hidden = true
            peers.value = Roster(selfId, delegate.peers.value - phone)
        }

        fun show() {
            hidden = false
            peers.value = Roster(selfId, delegate.peers.value)
        }
    }

    private companion object {
        const val STARTS = 8
    }
}
