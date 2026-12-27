@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the probe needs the host to drop out of peers, and the seam to tear and heal, between two looks of the resume, which a test dispatcher never schedules.
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.runConcurrencyStress
import us.tractat.kuilt.test.testCapability
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [StuckConsumerReconnectTest] on real threads (#4334).
 *
 * The host can drop out of `peers` before the seam says it is torn, and the re-weave then heals the
 * seam before anyone has seen it torn. Virtual time never runs that schedule. A reader that went by the
 * seam's state to know that its stream had ended lost about one joiner in ten here.
 */
class StuckReconnectConcurrencyTest {

    @Test
    fun `every joiner with a stuck channel subscriber resumes over its new connection`() = runConcurrencyStress(cap = 120.seconds) { stage ->
        val endings = mutableListOf<String>()
        repeat(BATCHES) { batch ->
            stage.at("batch $batch of $BATCHES")
            endings += coroutineScope { List(AT_ONCE) { async { dropAndResume() } }.awaitAll() }
        }

        assertEquals(mapOf("Resumed" to BATCHES * AT_ONCE), endings.groupingBy { it }.eachCount())
    }

    private suspend fun dropAndResume(): String {
        val scope = RealThreadTestScope(Dispatchers.Default)
        try {
            val source = InMemoryConnectionSource()
            val hostRoom = SeamRoom(
                seam = MuxServerLoom(
                    source, scope, PeerId("server"), RoomAuthorizer.AllowAll, dispatcher = Dispatchers.Default, random = Random(13L),
                ).host(Pattern(TABLE)),
                role = SessionRole.Host,
                memberName = TABLE,
                scope = scope,
                clock = Clock.System::now,
                device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
                heartbeatConfig = CONFIG,
                roomId = RoomId("room-1"),
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
            ).also { it.start() }
            var dials = 0
            val base = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam {
                    val (serverConn, clientConn) = connectionPair()
                    source.offer(serverConn)
                    return hubMesh(LinkMemory(PeerId("client")), listOf(clientConn), Dispatchers.Default, Random(++dials))
                }
            }
            val client = MuxClientLoom(base, Rendezvous.New(Pattern("base")), scope) { TABLE }
            val joinerRoom = SeamRoom(
                seam = client.join(InMemoryTag(TABLE)),
                role = SessionRole.Joiner,
                memberName = "client",
                scope = scope,
                clock = Clock.System::now,
                device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device),
                heartbeatConfig = CONFIG,
                reweave = { client.join(InMemoryTag(TABLE)) },
            ).also { it.start() }
            hostRoom.roster.first { it.size == 1 }
            joinerRoom.roster.first { it.isNotEmpty() }
            val stuck = joinerRoom.channel(CHANNEL)
            scope.launch { stuck.incoming.collect { awaitCancellation() } }
            delay(SUBSCRIBED)
            val hostView = hostRoom.channel(CHANNEL)
            repeat(FRAMES) { hostView.broadcast(byteArrayOf(1)) }
            delay(SUBSCRIBED)

            client.closeBase()
            val ending = when (val end = joinerRoom.events.first { it is MembershipEvent.Resumed || it is MembershipEvent.HostLost }) {
                is MembershipEvent.Resumed -> "Resumed"
                else -> "$end"
            }
            scope.assertNoneEscaped()
            return ending
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val TABLE = "table-7"
        const val CHANNEL = "moves"
        const val FRAMES = 400
        const val BATCHES = 5
        const val AT_ONCE = 40
        val SUBSCRIBED = 50.milliseconds
        val CONFIG = HeartbeatConfig(interval = 500.milliseconds, timeout = 1500.milliseconds, reconnectWindow = 5.seconds)
    }
}
