@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the Welcome has to be handled while the wait tells the room its new time, on another thread.
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.runConcurrencyStress
import us.tractat.kuilt.test.testCapability
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Bytes come from the host all the time, so the joiner's room tells a new time at each look (#3620). Once it has said `Resumed` or
 * `Readmitted`, no `WindowOpened` of that outage may follow: an app would show a countdown that nothing ends.
 *
 * The gap has no consumer code in it to park a thread on, so this samples it. With the announcement outside the room's lock it found
 * between 6 and 107 late ones in 3,200 outages, in each of four runs.
 */
class WindowMovedAfterResumedConcurrencyTest {
    @Test
    fun `no new time follows the end of the outage`() = runConcurrencyStress(cap = 120.seconds) { stage ->
        val seen = mutableListOf<Seen>()
        repeat(BATCHES) { batch ->
            stage.at("batch $batch of $BATCHES")
            seen += coroutineScope { List(AT_ONCE) { async { manyOutages() } }.awaitAll() }
        }
        println("window-moved: late=${seen.sumOf { it.late }} moved=${seen.sumOf { it.moved }}")
        check(seen.sumOf { it.moved } > 0) { "rig: no window ever moved" }
        assertEquals(0, seen.sumOf { it.late }, "a WindowOpened came after the outage had ended")
    }

    /** How often `WindowOpened` came after the end of an outage, and how often again during one. */
    private class Seen(val late: Int, val moved: Int)

    private suspend fun manyOutages(): Seen {
        val scope = RealThreadTestScope(Dispatchers.Default)
        try {
            val fabric = InMemoryRoomFabric(scope, Dispatchers.Default)
            SeamRoom(
                seam = fabric.serverLoom.host(Pattern(TABLE)),
                role = SessionRole.Host,
                memberName = TABLE,
                scope = scope,
                clock = Clock.System::now,
                device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
                heartbeatConfig = HOST,
                roomId = RoomId("room-1"),
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
            ).start()
            var dials = 0
            val base = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam {
                    if (dials > 0) delay(Random.nextLong(3))
                    return fabric.clientSeam(PeerId("client"), Random(++dials))
                }
            }
            val client = MuxClientLoom(base, Rendezvous.New(Pattern("base")), scope) { TABLE }
            val seam = Busy(client.join(InMemoryTag(TABLE)))
            val room = SeamRoom(
                seam = seam,
                role = SessionRole.Joiner,
                memberName = "client",
                scope = scope,
                clock = Clock.System::now,
                device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device),
                heartbeatConfig = JOINER,
                reweave = { client.join(InMemoryTag(TABLE)); seam },
            ).also { it.start() }
            room.roster.first { it.isNotEmpty() }
            val events = CopyOnWriteArrayList<MembershipEvent>()
            scope.launch { room.events.collect { events += it } }
            delay(20.milliseconds)
            repeat(OUTAGES) { n ->
                client.closeBase()
                while (events.count { it.ends } <= n) delay(1.milliseconds)
                delay(10.milliseconds)
            }
            scope.assertNoneEscaped()
            return count(events)
        } finally {
            scope.cancel()
        }
    }

    private fun count(events: List<MembershipEvent>): Seen {
        var open = false
        var late = 0
        var during = 0
        for (event in events) {
            when {
                event is MembershipEvent.Partitioned -> open = true
                event.ends -> open = false
                event is MembershipEvent.WindowOpened -> if (open) during++ else late++
            }
        }
        return Seen(late, moved = during - OUTAGES)
    }

    private val MembershipEvent.ends
        get() = this is MembershipEvent.Resumed || this is MembershipEvent.Readmitted || this is MembershipEvent.HostLost

    /** More has come from the host each time it is asked. */
    private class Busy(under: Seam) : Seam by under {
        private val arrived = AtomicLong()

        override fun arrivedFrom(peer: PeerId): Long? = arrived.addAndGet(4096)
    }

    private companion object {
        const val TABLE = "table-7"
        const val BATCHES = 5
        const val AT_ONCE = 16
        const val OUTAGES = 40
        val HOST = HeartbeatConfig(interval = 500.milliseconds, timeout = 1500.milliseconds, reconnectWindow = 5.seconds)

        /** It looks every millisecond. */
        val JOINER = HOST.copy(reconnectWindow = 6.milliseconds, resumeTimeout = 1.seconds)
    }
}
