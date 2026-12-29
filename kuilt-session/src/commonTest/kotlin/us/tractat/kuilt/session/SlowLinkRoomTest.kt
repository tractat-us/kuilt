@file:OptIn(ExperimentalCoroutinesApi::class, TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.LWWRegister
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val KIB = 1024

/**
 * A room of two over one slow link, with the heartbeat's default settings. While one large frame is on its way nothing else gets
 * through, no ping and no pong. Nobody may be given up for that (#3620).
 */
class SlowLinkRoomTest {
    @Test
    fun aJoinerKeepsItsHostWhileALargeFrameArrivesAt200KiBPerSecond() = aLargeFrameLosesNobody(kibPerSecond = 200)

    @Test
    fun aJoinerKeepsItsHostWhileALargeFrameArrivesAt32KiBPerSecond() = aLargeFrameLosesNobody(kibPerSecond = 32)

    @Test
    fun aJoinerGetsALargeFirstStateOverASlowLink() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (h, j) = seams(40 * KIB)
        val host = room(h, SessionRole.Host)
        val joiner = room(j, SessionRole.Joiner)
        val losses = losses(host, joiner)
        replicate(host, LWWRegister.empty<String>().set(ReplicaId("host"), 1L, "x".repeat(4 * KIB * KIB)))
        val there = replicate(joiner, LWWRegister.empty())
        delay(130.seconds)
        assertEquals(emptyList(), losses, "nobody is given up")
        assertEquals(4 * KIB * KIB, there.state.value.value?.length, "the joiner has the state")
    }

    private fun aLargeFrameLosesNobody(kibPerSecond: Int) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (h, j) = seams(kibPerSecond * KIB)
        val host = room(h, SessionRole.Host)
        val joiner = room(j, SessionRole.Joiner)
        joiner.roster.first { it.isNotEmpty() }
        val losses = losses(host, joiner)
        val from = host.channel("blob")
        val to = joiner.channel("blob")
        val arrived = mutableListOf<Int>()
        backgroundScope.launch { to.incoming.collect { arrived += it.payloadSize } }
        val size = checkNotNull(from.maxPayloadBytes)
        val takes: Duration = (size / KIB / kibPerSecond).seconds
        delay(1.seconds)
        backgroundScope.launch { from.sendTo(joiner.selfId, ByteArray(size)) }
        delay(takes / 2)
        assertEquals(emptyList(), arrived, "the frame is still on its way")
        delay(takes / 2 + 30.seconds)
        assertEquals(emptyList(), losses, "nobody is given up")
        assertEquals(listOf(size), arrived, "the frame is through")
    }

    /** What either room said against the other, with the second at which it said so. */
    private fun TestScope.losses(vararg rooms: Room): List<String> {
        val seen = mutableListOf<String>()
        rooms.forEach { room ->
            backgroundScope.launch {
                room.events.collect {
                    val against = it is MembershipEvent.Partitioned || it is MembershipEvent.HostLost || it is MembershipEvent.Left
                    if (against) seen += "${currentTime / 1000}s ${it::class.simpleName} at ${room.selfId.value}"
                }
            }
        }
        return seen
    }

    private fun TestScope.replicate(room: Room, initial: LWWRegister<String>) = RoomReplicator(
        room = room,
        id = "state",
        initial = initial,
        stateSerializer = LWWRegister.serializer(String.serializer()),
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(room.selfId.value.length),
    )

    private suspend fun TestScope.room(seam: Seam, role: SessionRole): SeamRoom = SeamRoom(
        seam = seam,
        role = role,
        memberName = role.name,
        scope = backgroundScope,
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        device = RoomDevice.of(fakeKeyStore(role.ordinal), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        roomId = if (role == SessionRole.Host) RoomId("room-1") else null,
        admission = if (role == SessionRole.Host) HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()) else null,
    ).also { it.start() }

    /** The two ends of one paced link that carries [bytesPerSecond] each way. */
    private suspend fun TestScope.seams(bytesPerSecond: Int): Pair<Seam, Seam> {
        val (left, nearLeft) = steppedConnectionPair(KIB * KIB)
        val (nearRight, right) = steppedConnectionPair(KIB * KIB)
        fun carry(from: Connection, to: Connection) = backgroundScope.launch {
            from.incoming.collect {
                delay(1.seconds * (it.size.toDouble() / bytesPerSecond))
                if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
            }
        }
        carry(nearLeft, nearRight)
        carry(nearRight, nearLeft)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val a = async { greeted(left, PeerId("a"), dispatcher, emptySet()) }
        val b = async { greeted(right, PeerId("b"), dispatcher, emptySet()) }
        return a.await() to b.await()
    }
}
