@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.gossip.FullFanout
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.gossip.RandomKRegular
import us.tractat.kuilt.gossip.TopologyPolicy
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FaultySeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A room over a [GossipSeam] in which nobody says a thing (#4853). Its own heartbeats are all that shows who is there, and the overlay
 * runs heartbeats of the same kind, which it keeps to itself.
 */
class SilentRoomOverGossipTest {
    @Test
    fun itStaysWholeWhenEveryMemberIsANeighbour() = staysWhole { FullFanout }

    /** Each overlay picks 4 of the 5 others, and does not watch the last. The room does. */
    @Test
    fun itStaysWholeWhenTheOverlayPicksSomeNeighbours() = staysWhole { RandomKRegular(Random(it)) }

    @Test
    fun aMemberThatGoesSilentIsFoundAsSoonAsWithoutTheOverlay() = foundAsSoon { FullFanout }

    @Test
    fun soItIsWhenTheOverlayPicksSomeNeighbours() = foundAsSoon { RandomKRegular(Random(it)) }

    private fun foundAsSoon(topology: (Int) -> TopologyPolicy) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun lost(topology: ((Int) -> TopologyPolicy)?): List<String> {
            val table = table(topology)
            val seen = table.losses()
            val at = testScheduler.currentTime
            table.links.last().partition()
            delay(2.minutes)
            return seen.map { (time, what) -> "${(time - at) / 1000}s $what" }.sorted()
        }
        val without = lost(null)
        val with = lost(topology)
        assertAll(
            { assertEquals(listOf(14, 74), without.map { it.substringBefore('s').toInt() }.distinct().sorted(), "rig: found, one second after it was last heard") },
            { assertEquals(without, with) },
        )
    }

    private fun staysWhole(topology: (Int) -> TopologyPolicy) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val table = table(topology)
        val seen = table.losses()
        delay(5.minutes)
        assertEquals(emptyList(), seen)
    }

    private class Table(val rooms: List<SeamRoom>, val links: List<FaultySeam>, private val scope: TestScope) {
        fun losses(): List<Pair<Long, String>> {
            val seen = mutableListOf<Pair<Long, String>>()
            rooms.forEachIndexed { n, room ->
                scope.backgroundScope.launch {
                    room.events.collect {
                        val against = it is MembershipEvent.Partitioned || it is MembershipEvent.HostLost || it is MembershipEvent.Left
                        if (against) seen += scope.testScheduler.currentTime to "${it::class.simpleName} at $n"
                    }
                }
            }
            return seen
        }
    }

    private suspend fun TestScope.table(topology: ((Int) -> TopologyPolicy)?): Table {
        val loom = InMemoryLoom()
        val links = List(MEMBERS) { FaultySeam(if (it == 0) loom.host(Pattern("table")) else loom.join(InMemoryTag("table")), backgroundScope) }
        val seams = links.mapIndexed { n, link ->
            if (topology == null) link else GossipSeam(link, Random(n), clock(), topology = topology(n), jitter = Duration.ZERO..Duration.ZERO).also { it.start(backgroundScope) }
        }
        seams.filterIsInstance<GossipSeam>().forEach { overlay -> overlay.activePeers.first { it.isNotEmpty() } }
        val rooms = seams.mapIndexed { n, seam -> room(n, seam) }
        rooms.forEach { room -> room.roster.first { it.size == MEMBERS - 1 } }
        delay(1.seconds)
        return Table(rooms, links, this)
    }

    private suspend fun TestScope.room(n: Int, seam: Seam): SeamRoom = SeamRoom(
        seam = seam,
        role = if (n == 0) SessionRole.Host else SessionRole.Joiner,
        memberName = "member $n",
        scope = backgroundScope,
        clock = clock(),
        device = RoomDevice.of(fakeKeyStore(n), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        roomId = if (n == 0) RoomId("room-1") else null,
        admission = if (n == 0) HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()) else null,
    ).also { it.start() }

    private fun TestScope.clock(): () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

    private companion object {
        const val MEMBERS = 6
    }
}
