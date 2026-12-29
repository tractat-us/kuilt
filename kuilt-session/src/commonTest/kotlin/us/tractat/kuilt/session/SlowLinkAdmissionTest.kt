@file:OptIn(ExperimentalCoroutinesApi::class, TestOnlyKeyScheme::class, CoreInternalApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val KIB = 1024
private const val KIB_PER_SECOND = 200

/** 80 s at [KIB_PER_SECOND], more than the 30 s for an admission, the 15 s for one answer and the 60 s for a whole return. */
private const val LARGE = 16_000 * KIB

/**
 * A joiner is let into a room, or back into it, while another channel of the same slow link carries a large frame. The frame is
 * ahead of what the two say to each other, so neither may count that time as silence (#3620).
 */
class SlowLinkAdmissionTest {
    @Test
    fun aJoinerIsLetInBehindALargeFrameOfTheHost() = slowTable {
        launchLarge(from = blobOfHost)
        val room = joinerRoom()
        delay(120.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        assertEquals(1, room.roster.value.size, "the joiner is in")
    }

    @Test
    fun aJoinerIsLetInBehindALargeFrameOfItsOwn() = slowTable {
        launchLarge(from = blobOfJoiner)
        val room = joinerRoom()
        delay(120.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        assertEquals(1, room.roster.value.size, "the joiner is in")
    }

    @Test
    fun aJoinerComesBackBehindALargeFrameOfTheHost() = aReturn { blobOfHost }

    @Test
    fun aJoinerComesBackBehindALargeFrameOfItsOwn() = aReturn { blobOfJoiner }

    private fun aReturn(sender: Table.() -> Seam) = slowTable {
        val room = joinerRoom()
        room.roster.first { it.isNotEmpty() }
        delay(1.seconds)
        val lostAt = test.currentTime
        val from = sender()
        link.abort()
        from.peers.first { it.size == 1 }
        launchLarge(from)
        delay(150.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        val back = events.first { "Resumed" in it }
        assertTrue(back.substringBefore("s ").toLong() - lostAt / 1000 > 70, "the answer waited for the large frame: $events")
    }

    private fun slowTable(body: suspend Table.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Table(this).also { it.open() }.body() }

    /** A hub with a room and a second channel, and one joiner that dials it over a slow link. */
    private class Table(val test: TestScope) {
        val joinerId = PeerId("b")
        val events = mutableListOf<String>()
        lateinit var link: Connection
        lateinit var blobOfHost: Seam
        lateinit var blobOfJoiner: Seam
        private val scope = test.backgroundScope
        private val source = InMemoryConnectionSource()
        private val hub = MuxServerLoom(source, scope, PeerId("a"), RoomAuthorizer.AllowAll, dispatcher(), random = Random(0))
        private val memory = LinkMemory(joinerId)
        private var dials = 0
        private val dialer = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam {
                val (left, right) = slowLink()
                link = right
                source.offer(left)
                return peerMesh(memory, listOf(right), dispatcher(), Random(++dials))
            }
        }
        private val client = MuxClientLoom(dialer, Rendezvous.New(Pattern("base")), scope) {
            when (it) {
                is Rendezvous.New -> it.pattern.sessionName
                is Rendezvous.Existing -> (it.tag as InMemoryTag).sessionName
            }
        }

        suspend fun open() {
            room(hub.host(Pattern("table")), SessionRole.Host)
            blobOfHost = hub.host(Pattern("blob"))
            blobOfJoiner = client.host(Pattern("blob"))
            for (blob in listOf(blobOfHost, blobOfJoiner)) scope.launch { blob.incoming.collect { } }
            sayHereOnBlob()
        }

        suspend fun joinerRoom() = room(client.host(Pattern("table")), SessionRole.Joiner) { client.host(Pattern("table")) }

        /** A hub lists a client in a room once it has heard it there. */
        private suspend fun sayHereOnBlob() {
            blobOfJoiner.peers.first { it.size == 2 }
            blobOfJoiner.broadcast(byteArrayOf(1))
        }

        suspend fun launchLarge(from: Seam) {
            scope.launch { sayHereOnBlob() }
            scope.launch {
                from.peers.first { it.size == 2 }
                from.broadcast(ByteArray(LARGE))
            }
        }

        fun against() = events.filter { "Left" in it || "Lost" in it || "Failed" in it }

        private suspend fun room(seam: Seam, role: SessionRole, reweave: (suspend () -> Seam)? = null): SeamRoom {
            val hosts = role == SessionRole.Host
            val room = SeamRoom(
                seam = seam,
                role = role,
                memberName = role.name,
                scope = scope,
                clock = { Instant.fromEpochMilliseconds(test.testScheduler.currentTime) },
                device = RoomDevice.of(fakeKeyStore(role.ordinal), actAs = ActAs.Device),
                heartbeatConfig = HeartbeatConfig(),
                roomId = if (hosts) RoomId("room-1") else null,
                admission = if (hosts) HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()) else null,
                reweave = reweave,
            )
            scope.launch { room.events.collect { events += "${test.currentTime / 1000}s ${it::class.simpleName} at ${role.name}" } }
            room.start()
            return room
        }

        private fun dispatcher(): CoroutineContext = StandardTestDispatcher(test.testScheduler) + LinkTime(test.testScheduler.timeSource)

        private suspend fun slowLink(): Pair<Connection, Connection> {
            val (left, nearLeft) = steppedConnectionPair(KIB * KIB)
            val (nearRight, right) = steppedConnectionPair(KIB * KIB)
            fun carry(from: Connection, to: Connection) = scope.launch {
                from.incoming.collect {
                    delay(1.seconds * (it.size.toDouble() / (KIB_PER_SECOND * KIB)))
                    if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
                }
                to.abort()
            }
            carry(nearLeft, nearRight)
            carry(nearRight, nearLeft)
            return left to right
        }
    }
}
