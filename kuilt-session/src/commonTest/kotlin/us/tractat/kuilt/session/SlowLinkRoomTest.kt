@file:OptIn(ExperimentalCoroutinesApi::class, TestOnlyKeyScheme::class, CoreInternalApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.LWWRegister
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.gossip.GossipSeam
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
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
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
    fun soItDoesOverAMesh() = aLargeFrameLosesNobody(kibPerSecond = 200) { meshes(it) }

    @Test
    fun soItDoesOnAChannelOfAMux() = aLargeFrameLosesNobody(kibPerSecond = 200) { ends ->
        meshes(ends).both { MuxSeam(it, backgroundScope).channel(1) }
    }

    /** Two plies, and both links are slow. */
    @Test
    fun soItDoesOverAComposite() = aLargeFrameLosesNobody(kibPerSecond = 200) { ends ->
        val (first, second) = meshes(ends) to meshes(slowLink(200 * KIB), "a2" to "b2")
        val a = async { composite("a", first.first, second.first) }
        val b = async { composite("b", first.second, second.second) }
        a.await() to b.await()
    }

    @Test
    fun soItDoesOverAGossipOverlay() = aLargeFrameLosesNobody(kibPerSecond = 200) { ends ->
        val (a, b) = meshes(ends).both { base ->
            GossipSeam(base, Random(0), clock(), jitter = Duration.ZERO..Duration.ZERO).also { it.start(backgroundScope) }
        }
        // An overlay sends to nobody before it has seen a neighbour, and a room says Hello at once.
        a.activePeers.first { it.isNotEmpty() }
        b.activePeers.first { it.isNotEmpty() }
        a to b
    }

    /** The host's room is on a server's hub, and its guest dialled in. */
    @Test
    fun soItDoesOverAServersHub() = aLargeFrameLosesNobody(kibPerSecond = 200) { (left, right) ->
        val source = InMemoryConnectionSource()
        val hub = MuxServerLoom(source, backgroundScope, PeerId("a"), RoomAuthorizer.AllowAll, dispatcher(), random = Random(0)).host(Pattern("table"))
        source.offer(left)
        hub to NamedMux(peerMesh(PeerId("b"), listOf(right), dispatcher(), Random(1)), backgroundScope).channel("table")
    }

    @Test
    fun aJoinerGetsALargeFirstStateOverASlowLink() = aLargeFirstStateArrives(messageBytes = null)

    /** As between two browsers, whose messages are far smaller than the state (#3144). */
    @Test
    fun soItDoesInSmallMessages() = aLargeFirstStateArrives(messageBytes = 16 * KIB)

    private fun aLargeFirstStateArrives(messageBytes: Int?) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (h, j) = links(slowLink(40 * KIB, messageBytes))
        val host = room(h, SessionRole.Host)
        val joiner = room(j, SessionRole.Joiner)
        val losses = losses(host, joiner)
        replicate(host, LWWRegister.empty<String>().set(ReplicaId("host"), 1L, "x".repeat(4 * KIB * KIB)))
        val there = replicate(joiner, LWWRegister.empty())
        delay(130.seconds)
        assertEquals(emptyList(), losses, "nobody is given up")
        assertEquals(4 * KIB * KIB, there.state.value.value?.length, "the joiner has the state")
    }

    /** The heartbeats of the second room go on arriving, and they are bytes from the same device. */
    @Test
    fun aRoomThatHasDiedIsGivenUpWhileAnotherOnTheSameLinkGoesOn() = aDeadRoomBesideAHealthyOne(lostBy = 210)

    /** 10 KB/s are well over the least rate, so here it is the 10 minutes that end it. */
    @Test
    fun soItIsWhileTheOtherRoomIsBusyAllTheTime() = aDeadRoomBesideAHealthyOne(lostBy = 700) { busy ->
        while (true) {
            busy.broadcast(ByteArray(10_000))
            delay(1.seconds)
        }
    }

    /**
     * The other direction: the host sends all the time in the healthy room, so each ping in the dead one waits behind the next frame. The
     * pings that got out were read by nobody, and once enough of them lay there the whole link stood still. It took an hour. Now it may
     * take two minutes longer than with a quiet host: the one ping that is excused waits for a queue of 4 MiB, 80 s at 50 KiB/s, and the
     * detector then waits for what was queued behind it.
     */
    @Test
    fun soItIsWhileTheHostSendsAllTheTimeInTheOtherRoom() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        for ((kibPerSecond, frame) in listOf(50 to 300, 50 to 400, 50 to 550, 50 to 700, 200 to 1024)) {
            deadRoomBesideAHealthyOne(lostBy = 330, kibPerSecond, watched = 15.minutes) { host, _ ->
                while (true) if (runCatchingCancellable { host.broadcast(ByteArray(frame * KIB)) }.isFailure) awaitCancellation()
            }
        }
    }

    /** Two rooms on two channels of one link. The joiner's end of the first stops without a word. The healthy one never says a thing. */
    private fun aDeadRoomBesideAHealthyOne(lostBy: Int, traffic: suspend (Seam) -> Unit = {}) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        deadRoomBesideAHealthyOne(lostBy, kibPerSecond = KIB) { _, joiner -> traffic(joiner) }
    }

    /** [traffic] is given the healthy room's busy channel, at the host and at the joiner. */
    private suspend fun TestScope.deadRoomBesideAHealthyOne(
        lostBy: Int,
        kibPerSecond: Int,
        watched: Duration = 90.minutes,
        traffic: suspend (Seam, Seam) -> Unit,
    ) {
        val ends = meshes(slowLink(kibPerSecond * KIB)).toList()
        val (h, j) = ends.map { MuxSeam(it, backgroundScope) }
        val dying = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val hostOfDead = room(h.channel(1), SessionRole.Host)
        val dead = room(j.channel(1), SessionRole.Joiner, dying)
        val host = room(h.channel(2), SessionRole.Host)
        val joiner = room(j.channel(2), SessionRole.Joiner)
        dead.roster.first { it.isNotEmpty() }
        joiner.roster.first { it.isNotEmpty() }
        val ofTheDead = losses(hostOfDead)
        val ofTheHealthy = losses(host, joiner)
        val busy = host.channel("busy") to joiner.channel("busy")
        for (end in busy.toList()) backgroundScope.launch { end.incoming.collect { } }
        val sending = backgroundScope.launch { traffic(busy.first, busy.second) }
        delay(10.seconds)
        dying.cancel()
        val died = currentTime / 1000
        delay(watched)
        assertAll(
            { assertEquals(listOf("Partitioned", "Left"), ofTheDead.map { it.split(' ')[1] }, "died at $died s, $ofTheDead") },
            { assertTrue(ofTheDead.last().substringBefore('s').toInt() - died <= lostBy, "died at $died s, $ofTheDead") },
            { assertEquals(emptyList(), ofTheHealthy, "died at $died s") },
        )
        sending.cancel()
        ends.forEach { it.close() }
        delay(100.seconds)
    }

    /** [over] makes the two seams of the two ends of one link. By default they are the link's own. */
    private fun aLargeFrameLosesNobody(
        kibPerSecond: Int,
        over: suspend TestScope.(ends: Pair<Connection, Connection>) -> Pair<Seam, Seam> = { links(it) },
    ) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (h, j) = over(slowLink(kibPerSecond * KIB))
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

    private suspend fun TestScope.room(seam: Seam, role: SessionRole, scope: CoroutineScope = backgroundScope): SeamRoom = SeamRoom(
        seam = seam,
        role = role,
        memberName = role.name,
        scope = scope,
        clock = clock(),
        device = RoomDevice.of(fakeKeyStore(role.ordinal), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        roomId = if (role == SessionRole.Host) RoomId("room-1") else null,
        admission = if (role == SessionRole.Host) HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()) else null,
    ).also { it.start() }

    // Each of these runs on virtual time, and so do the clocks of a mesh's links.

    private fun TestScope.dispatcher(): CoroutineContext = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)

    private fun TestScope.clock(): () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

    /** The two ends of one link that carries [bytesPerSecond] each way, in messages of [messageBytes] at most. */
    private suspend fun TestScope.slowLink(bytesPerSecond: Int, messageBytes: Int? = null): Pair<Connection, Connection> {
        val (left, nearLeft) = steppedConnectionPair(KIB * KIB, maxFrameBytes = messageBytes)
        val (nearRight, right) = steppedConnectionPair(KIB * KIB, maxFrameBytes = messageBytes)
        fun carry(from: Connection, to: Connection) = backgroundScope.launch {
            from.incoming.collect {
                delay(1.seconds * (it.size.toDouble() / bytesPerSecond))
                if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
            }
        }
        carry(nearLeft, nearRight)
        carry(nearRight, nearLeft)
        return left to right
    }

    /** Opens both ends at once, since each waits for the other. */
    private suspend fun TestScope.open(
        ends: Pair<Connection, Connection>,
        ids: Pair<String, String> = "a" to "b",
        open: suspend (Connection, PeerId) -> Seam,
    ): Pair<Seam, Seam> {
        val a = async { open(ends.first, PeerId(ids.first)) }
        val b = async { open(ends.second, PeerId(ids.second)) }
        return a.await() to b.await()
    }

    private suspend fun TestScope.links(ends: Pair<Connection, Connection>) = open(ends) { conn, id -> greeted(conn, id, dispatcher(), emptySet()) }

    private suspend fun TestScope.meshes(ends: Pair<Connection, Connection>, ids: Pair<String, String> = "a" to "b") =
        open(ends, ids) { conn, id -> peerMesh(id, listOf(conn), dispatcher(), Random(id.value.hashCode())) }

    private suspend fun TestScope.composite(id: String, vararg plies: Seam): Seam =
        CompositeLoom(plies.mapIndexed { n, ply -> PlyId("ply-$n") to given(ply) }, dispatcher = dispatcher()).host(Pattern(id))

    /** A loom that gives out a seam made earlier. */
    private fun given(seam: Seam): Loom = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }

    private inline fun <T : Seam> Pair<Seam, Seam>.both(wrap: (Seam) -> T): Pair<T, T> = wrap(first) to wrap(second)
}
