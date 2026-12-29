@file:OptIn(ExperimentalCoroutinesApi::class, TestOnlyKeyScheme::class, CoreInternalApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.ChosenHostId
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.NamedMux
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
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FakeSeam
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
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val KIB = 1024
private const val KIB_PER_SECOND = 200

/** 80 s at [KIB_PER_SECOND], more than the 30 s for an admission. */
private const val LARGE = 16_000 * KIB

private const val STRANGERS = 40

/**
 * A joiner is let into a room while another channel of the same slow link carries a large frame. The frame is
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

    /** The host has sent its challenge, and only the proof has to wait. So it is the host that has to be patient too. */
    @Test
    fun aHostTakesAProofThatComesBehindALargeFrame() = slowTable {
        val room = joinerRoom()
        launchLarge(from = blobOfJoiner)
        delay(1.seconds)
        assertEquals(1, host.retainedChallenges, "the Hello went ahead of the frame, and the proof is behind it")
        delay(120.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        assertEquals(1, room.roster.value.size, "the joiner is in")
    }

    /** 48 MB came over the link before the join. They are no part of what the joiner waits for. */
    @Test
    fun aJoinerIsLetInOnALinkThatHasLongBeenInUse() = slowTable(kibPerSecond = 2000) {
        blobOfHost.peers.first { it.size == 2 }
        repeat(3) { blobOfHost.broadcast(ByteArray(LARGE)) }
        delay(60.seconds)
        kibPerSecond = KIB_PER_SECOND
        launchLarge(from = blobOfHost)
        delay(3.seconds)
        val room = joinerRoom()
        delay(120.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        assertEquals(1, room.roster.value.size, "the joiner is in")
    }

    /** The Hello comes at once, and the challenge waits behind the host's own frame. Nothing comes from the joiner meanwhile. */
    @Test
    fun aHostOnAMeshKeepsItsChallengeOpenWhileItStandsBehindItsOwnFrame() = slowTable(mesh = true) {
        launchLarge(from = blobOfHost)
        delay(1.seconds)
        val room = joinerRoom()
        delay(100.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        assertEquals(1, room.roster.value.size, "the joiner is in")
    }

    /** The same on a hub. It can't be flushed, but a send of its own returns only once the link has taken the frame. */
    @Test
    fun aHubKeepsItsChallengeOpenWhileItStandsBehindItsOwnFrame() = aJoinerThatLeftIsLetInBehindALargeFrameOfTheHost(hostId = null)

    /** The hub has said on this channel that it is `table-host`, and the joiner still finds what comes on the hub's link. */
    @Test
    fun soItDoesInARoomWithAnIdOfItsOwn() = aJoinerThatLeftIsLetInBehindALargeFrameOfTheHost(hostId = PeerId("table-host"))

    private fun aJoinerThatLeftIsLetInBehindALargeFrameOfTheHost(hostId: PeerId?) = slowTable(hostId = hostId) {
        joinerRoom().leave()
        delay(1.seconds)
        events.clear()
        launchLarge(from = blobOfHost)
        delay(1.seconds)
        val room = joinerRoom()
        delay(100.seconds)
        assertEquals(emptyList(), against(), "nobody is given up")
        assertEquals(1, room.roster.value.size, "the joiner is in")
    }

    /** The host reads the Hello at once, and its answer waits behind the large frame. */
    @Test
    fun aJoinerKeepsItsSeatWhenItComesBackBehindALargeFrameOfTheHost() = slowTable {
        val told = mutableListOf<MembershipEvent>()
        val (room, lostAt) = losesItsLinkAndThen { room ->
            test.backgroundScope.launch { room.events.collect { told += it } }
            launchLarge(from = blobOfHost)
        }
        delay(150.seconds)
        val windows = told.filterIsInstance<MembershipEvent.WindowOpened>().map { it.expiresAt }
        assertAll(
            { assertEquals(emptyList(), against(), "nobody is given up") },
            { assertEquals(1, room.roster.value.size, "the joiner is in") },
            { assertTrue(secondsUntil("Resumed", lostAt) in 80..85, "the answer came behind the large frame: $events") },
            { assertTrue(windows.size > 10, "the room says each time how long it still tries: $told") },
            { assertEquals(windows.sorted(), windows, "each time is later than the one before") },
            { assertTrue(told.indexOfLast { it is MembershipEvent.WindowOpened } < told.indexOfFirst { it is MembershipEvent.Resumed }, "$told") },
            { assertEquals(1, told.count { it is MembershipEvent.Partitioned }, "it is one outage: $told") },
        )
    }

    /** The Hello itself waits, and the host knows nothing of it. It holds the seat for 60 s, and the frame takes 80. */
    @Test
    fun aJoinerThatSendsALargeFrameAheadOfItsHelloIsBackAsANewMember() = slowTable {
        val (room, lostAt) = losesItsLinkAndThen { launchLarge(from = blobOfJoiner) }
        delay(150.seconds)
        assertAll(
            { assertEquals(listOf("Left at Host"), against().map { it.substringAfter(' ') }, "the seat is gone, and the joiner's room is not") },
            { assertEquals(60, secondsUntil("Left", lostAt)) },
            { assertEquals(1, room.roster.value.size, "the joiner is in") },
            { assertTrue(secondsUntil("Readmitted", lostAt) in 80..85, "$events") },
        )
    }

    /** 16 MB at 20 KiB/s take 800 s. */
    @Test
    fun aReturnEndsAfterTenMinutesWhateverArrives() = slowTable {
        val (_, lostAt) = losesItsLinkAndThen {
            kibPerSecond = 20
            launchLarge(from = blobOfHost)
        }
        delay(700.seconds)
        assertEquals(600, secondsUntil("Lost", lostAt), "$events")
    }

    /** The joiner is in, and its link dies. [then] is what goes on the new one ahead of all else. Returns its room and the second it lost the link. */
    private suspend fun Table.losesItsLinkAndThen(then: suspend Table.(SeamRoom) -> Unit): Pair<SeamRoom, Long> {
        val room = joinerRoom()
        room.roster.first { it.isNotEmpty() }
        delay(1.seconds)
        val lostAt = test.currentTime / 1_000
        link.abort()
        blobOfJoiner.peers.first { it.size == 1 }
        blobOfHost.peers.first { it.size == 1 }
        then(room)
        return room to lostAt
    }

    private fun Table.secondsUntil(event: String, since: Long): Long = events.first { event in it }.substringBefore('s').toLong() - since

    /** The heartbeats of another room, say. They come from the same device, and they are no answer. */
    @Test
    fun aJoinerGivesUpAfter30SecondsWhenTheHostsAppHangsAndAnotherChannelGoesOn() = slowTable(hostAnswers = false) {
        test.backgroundScope.launch {
            while (true) {
                blobOfHost.broadcast(ByteArray(KIB))
                delay(1.seconds)
            }
        }
        joinerRoom()
        delay(400.seconds)
        assertEquals(listOf("30s AdmissionFailed at Joiner"), against())
    }

    /** 16 MB at 40 KiB/s take 400 s. */
    @Test
    fun aJoinerGivesUpAfterFiveMinutesWhateverArrives() = slowTable(kibPerSecond = 40) {
        launchLarge(from = blobOfHost)
        joinerRoom()
        delay(299.seconds)
        assertEquals(emptyList(), against(), "not before")
        delay(2.seconds)
        assertEquals(listOf("300s AdmissionFailed at Joiner"), against())
    }

    /** The joiner would wait for an hour. Its proof comes after 400 s, and the challenge is no longer good for it. */
    @Test
    fun aHostTakesNoProofAfterFiveMinutesWhateverArrives() = slowTable(kibPerSecond = 40) {
        val room = joinerRoom(admitTimeout = 1.hours)
        launchLarge(from = blobOfJoiner)
        delay(1.seconds)
        assertEquals(1, host.retainedChallenges, "the Hello went ahead of the frame, and the proof is behind it")
        delay(500.seconds)
        assertEquals(0, room.roster.value.size, "the proof came too late: $events")
        assertEquals(emptyList(), against())
    }

    /**
     * A stranger has said Hello and never proves its key, but its bytes go on coming. The host keeps its challenge for up to 5 minutes,
     * and nobody else waits for that: there is no limit on how many challenges are open, and each belongs to one sender.
     */
    @Test
    fun strangersWhoSendAndNeverProveThemselvesKeepNobodyOut() = slowTable {
        repeat(STRANGERS) { stranger("stranger-$it") }
        delay(60.seconds)
        val first = joinerRoom()
        delay(1.seconds)
        assertEquals(1, first.roster.value.size, "the joiner is in within a second")
        assertEquals(STRANGERS, host.retainedChallenges, "the strangers' challenges are still open, or this shows nothing")
        delay(250.seconds)
        stranger("last")
        delay(1.seconds)
        assertEquals(1, host.retainedChallenges, "after 5 minutes only the newest is left")
    }

    /** What a member sends is no sign of life from the stranger that has been asked. */
    @Test
    fun aSilentStrangersChallengeEndsAfter30SecondsThoughAMemberSendsMuch() = slowTable {
        joinerRoom()
        delay(1.seconds)
        stranger("silent", thenSends = false)
        launchLarge(from = blobOfJoiner)
        delay(40.seconds)
        stranger("last", thenSends = false)
        delay(1.seconds)
        assertEquals(1, host.retainedChallenges, "the first one's has ended")
    }

    /** The host shows up after the joiner's first Hello, and the copy for it takes a minute to leave this device. */
    @Test
    fun aHelloToAHostThatCameLaterHoldsTheTimeToo() = slowTable {
        val under = FakeSeam(joinerId, setOf(joinerId))
        val link = HoldsSends(under)
        val began = test.currentTime / 1_000
        room(link, SessionRole.Joiner, SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT)
        delay(1.seconds)
        under.addPeer(PeerId("a"))
        under.setArrived(PeerId("a"), 1)
        delay(59.seconds)
        assertEquals(emptyList(), against(), "the Hello is still here")
        link.open.value = true
        delay(60.seconds)
        assertEquals(1, against().size, "$events")
        assertTrue(against().single().substringBefore('s').toLong() - began in 85..95, "30 s from the minute, give or take a look: $events")
    }

    /** Takes no frame for one peer until it is [open]. */
    private class HoldsSends(private val under: FakeSeam) : Seam by under {
        val open = MutableStateFlow(false)

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            open.first { it }
            under.sendTo(peer, payload)
        }
    }

    private fun slowTable(
        kibPerSecond: Int = KIB_PER_SECOND,
        hostAnswers: Boolean = true,
        mesh: Boolean = false,
        hostId: PeerId? = null,
        body: suspend Table.() -> Unit,
    ) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Table(this, kibPerSecond, mesh, hostId).also { it.open(hostAnswers) }.body() }

    /**
     * A host with a room and a second channel, and one joiner that dials it over a slow link. The host is a hub, whose room can have a
     * [hostId] of its own, or with [mesh] a mesh.
     */
    private class Table(val test: TestScope, var kibPerSecond: Int, private val mesh: Boolean, private val hostId: PeerId?) {
        val joinerId = PeerId("b")
        val events = mutableListOf<String>()
        lateinit var host: SeamRoom
        private var dials = 0
        lateinit var link: Connection
        lateinit var blobOfHost: Seam
        lateinit var blobOfJoiner: Seam
        private val scope = test.backgroundScope
        private val source = InMemoryConnectionSource()
        private val hub = MuxServerLoom(source, scope, PeerId("a"), RoomAuthorizer.AllowAll, dispatcher(), random = Random(0))
        private val memory = LinkMemory(joinerId)
        private val dialer = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam {
                return dial(memory)
            }
        }
        private val client = MuxClientLoom(dialer, Rendezvous.New(Pattern("base")), scope) {
            when (it) {
                is Rendezvous.New -> it.pattern.sessionName
                is Rendezvous.Existing -> (it.tag as InMemoryTag).sessionName
            }
        }

        /** The joiner's end of the mesh, once there is one. */
        private var joinerOfMesh: NamedMux? = null

        suspend fun open(hostAnswers: Boolean) {
            val hostOfMesh = if (mesh) openMesh() else null
            val table = hostOfMesh?.channel("table") ?: hub.weave(table())
            if (hostAnswers) host = room(table, SessionRole.Host, SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT) else scope.launch { table.incoming.collect { } }
            blobOfHost = hostOfMesh?.channel("blob") ?: hub.host(Pattern("blob"))
            blobOfJoiner = joinerSeam("blob")
            for (blob in listOf(blobOfHost, blobOfJoiner)) scope.launch { blob.incoming.collect { } }
            sayHereOnBlob()
        }

        private fun table() = Rendezvous.New(Pattern("table"), hostId?.let { ChosenHostId(it, ChosenHostId.OldClients.TellNothing) })

        /** Opens the two ends, and returns the host's. */
        private suspend fun openMesh(): NamedMux {
            val (left, right) = slowLink()
            val near = scope.async { peerMesh(LinkMemory(PeerId("a")), listOf(left), dispatcher(), Random(0)) }
            joinerOfMesh = NamedMux(peerMesh(memory, listOf(right), dispatcher(), Random(0)), scope)
            return NamedMux(near.await(), scope)
        }

        private suspend fun joinerSeam(name: String): Seam = joinerOfMesh?.channel(name) ?: client.host(Pattern(name))

        suspend fun joinerRoom(admitTimeout: Duration = SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT) =
            room(joinerSeam("table"), SessionRole.Joiner, admitTimeout) { joinerSeam("table") }

        /** Says Hello and answers nothing. With [thenSends] it goes on to send 4 KiB/s for ever. Less would not count. */
        suspend fun stranger(id: String, thenSends: Boolean = true) {
            val table = NamedMux(dial(LinkMemory(PeerId(id))), scope).channel("table")
            scope.launch { table.incoming.collect { } }
            table.peers.first { it.size == 2 }
            val nonce = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE)
            table.broadcast(AdmitMessage.encode(AdmitMessage.Hello(displayName = id, sessionId = id, key = TEST_KEY_A, joinerNonce = nonce)))
            if (!thenSends) return
            scope.launch {
                while (true) {
                    delay(4.seconds)
                    table.broadcast(ByteArray(16 * KIB))
                }
            }
        }

        private suspend fun dial(from: LinkMemory): Seam {
            val (left, right) = slowLink()
            link = right
            source.offer(left)
            return peerMesh(from, listOf(right), dispatcher(), Random(++dials))
        }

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

        suspend fun room(seam: Seam, role: SessionRole, admitTimeout: Duration, reweave: (suspend () -> Seam)? = null): SeamRoom {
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
                admitTimeout = admitTimeout,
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
                    delay(1.seconds * (it.size.toDouble() / (kibPerSecond * KIB)))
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
