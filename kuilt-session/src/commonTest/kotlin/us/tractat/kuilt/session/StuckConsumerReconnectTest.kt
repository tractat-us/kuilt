@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A joiner comes back over a new connection although a subscriber of one of its channels has stopped
 * collecting (#4334).
 *
 * Such a subscriber holds the room's reader in one delivery for good. A [MuxClientLoom] handle gives
 * each connection a stream of its own, and the host's answer to the new Hello is on the new one, so a
 * reader that waited for the subscriber would never read it.
 */
class StuckConsumerReconnectTest {

    @Test
    fun `a joiner whose channel subscriber is stuck resumes over a new connection`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val dispatcher = coroutineContext[ContinuationInterceptor]!!
            val source = InMemoryConnectionSource()
            val serverLoom = MuxServerLoom(
                source = source,
                scope = backgroundScope,
                selfId = PeerId("server"),
                authorizer = RoomAuthorizer.AllowAll,
                dispatcher = dispatcher,
                random = Random(13L),
            )
            val hostRoom = SeamRoom(
                seam = serverLoom.host(Pattern(TABLE)),
                role = SessionRole.Host,
                memberName = TABLE,
                scope = backgroundScope,
                clock = virtualClock(),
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
                    return hubMesh(LinkMemory(PeerId("client")), listOf(clientConn), dispatcher, Random(++dials))
                }
            }
            val client = MuxClientLoom(base, Rendezvous.New(Pattern("base")), backgroundScope) { TABLE }
            val joinerRoom = SeamRoom(
                seam = client.join(InMemoryTag(TABLE)),
                role = SessionRole.Joiner,
                memberName = "client",
                scope = backgroundScope,
                clock = virtualClock(),
                device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device),
                heartbeatConfig = CONFIG,
                reweave = { client.join(InMemoryTag(TABLE)) },
            ).also { it.start() }
            hostRoom.roster.first { it.size == 1 }
            joinerRoom.roster.first { it.isNotEmpty() }
            val heard = mutableListOf<String>()
            backgroundScope.launch { joinerRoom.incoming.collect { heard += it.payload.decodeToString() } }
            val stuck = joinerRoom.channel(CHANNEL)
            backgroundScope.launch { stuck.incoming.collect { awaitCancellation() } }
            runCurrent()
            val hostView = hostRoom.channel(CHANNEL)
            repeat(FRAMES) { hostView.broadcast(byteArrayOf(1)) }
            hostRoom.broadcast("before".encodeToByteArray())
            runCurrent()
            val heardWhileStuck = heard.toList()
            val log = EventLog(joinerRoom, backgroundScope)
            val mark = log.mark()

            client.closeBase()
            advanceTimeBy(CONFIG.reconnectWindow + 1.seconds)
            hostRoom.broadcast("now".encodeToByteArray())
            runCurrent()

            val seen = log.since(mark)
            assertAll(
                { assertEquals(emptyList(), heardWhileStuck, "rig: the subscriber holds the room's reader") },
                { assertTrue(seen.any { it is MembershipEvent.Resumed }, "the joiner resumed: $seen") },
                { assertTrue(seen.none { it is MembershipEvent.HostLost }, "the joiner kept its host: $seen") },
                { assertEquals(2, dials, "one attempt was enough") },
                { assertEquals(listOf("now"), heard, "the room reads the new connection") },
            )
        }

    private companion object {
        const val TABLE = "table-7"
        const val CHANNEL = "moves"

        /** More than the channel's buffer and its subscriber hold, so the reader is held with more behind. */
        const val FRAMES = 400
        val CONFIG = HeartbeatConfig(interval = 100.milliseconds, timeout = 600.milliseconds, reconnectWindow = 2.seconds)
    }
}
