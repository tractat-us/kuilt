@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A host dies and comes back under the same peer id, behind a link that heals in place (#4427): two
 * real hosts, one after the other, and a real joiner whose `MuxClientLoom` dials whichever is up.
 *
 * A joiner's room pins its host's key and room id for its life. A host back with another key or
 * another room id signs a challenge that looks exactly like a forger's, so the joiner does not answer
 * it, and the reconnect window ends the join with `HostLost`. The app then joins again with a fresh
 * room, which takes the new host. A host back with the same key *and* the same room id is the same
 * host as far as the joiner can tell, and it stays in session as a new membership.
 */
class HostRestartTest {
    private val config = HeartbeatConfig(interval = 100.milliseconds, timeout = 400.milliseconds, reconnectWindow = 3.seconds)
    private val tag = InMemoryTag("table")

    /** One host process: its own scope, its own hub under the hub's one peer id, and its room. */
    private inner class HostProcess(private val test: TestScope) {
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext.job))
        val fabric = InMemoryRoomFabric(scope, dispatcherOf(test), random = Random(4427))
        lateinit var room: Room

        suspend fun open(keys: DeviceKeyStore, roomId: RoomId) {
            room = SeamRoomFactory(
                fabric.serverLoom, scope, clock = test.virtualClock(), deviceKeyStore = keys,
                actAs = { ActAs.Device }, deviceId = { "device-0" }, heartbeatConfig = config,
            ).host(
                Pattern(tag.sessionName),
                roomId = roomId,
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
            )
        }

        /** The process is gone: nothing is said to anyone. */
        fun die() = scope.cancel()
    }

    private fun dispatcherOf(test: TestScope) = assertNotNull(test.coroutineContext[ContinuationInterceptor], "rig: a dispatcher")

    /** What the joiner saw of a restart from ([firstKeys], [firstRoom]) to ([thenKeys], [thenRoom]). */
    private class Outcome(
        val since: List<MembershipEvent>,
        val roomIdBefore: RoomId?,
        val joined: Room,
        val restarted: Room,
        val endedAfter: Duration?,
        val rejoin: suspend () -> Room,
    )

    private suspend fun TestScope.restart(thenKeys: DeviceKeyStore, thenRoom: RoomId, firstKeys: DeviceKeyStore = fakeKeyStore(0)): Outcome {
        var up = HostProcess(this).also { it.open(firstKeys, FIRST_ROOM) }
        var dials = 0
        val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = up.fabric.clientSeam(PeerId("bob"), Random(++dials))
        }
        val link = MuxClientLoom(base, tag.let { Rendezvous.Existing(it) }, backgroundScope) { tag.sessionName }
        val factory = SeamRoomFactory(
            link, backgroundScope, clock = virtualClock(), deviceKeyStore = fakeKeyStore(1),
            actAs = { ActAs.Device }, deviceId = { "device-1" }, heartbeatConfig = config,
        )
        val bob = factory.join(tag)
        val log = EventLog(bob, backgroundScope)
        ticks(5)
        val before = up.room.selfId
        assertEquals(setOf(before), bob.roster.value.map { it.id }.toSet(), "rig: Bob was admitted by the first host")
        val roomIdBefore = bob.roomId.value
        val mark = log.mark()

        up.die()
        up = HostProcess(this).also { it.open(thenKeys, thenRoom) }
        assertEquals(before, up.room.selfId, "rig: the restarted host is back under the same peer id")
        link.closeBase()

        var endedAfter: Duration? = null
        val limit = config.reconnectWindow + config.interval * 5
        var waited = Duration.ZERO
        while (waited < limit) {
            ticks(1)
            waited += config.interval
            if (endedAfter == null && log.since(mark).any { it is MembershipEvent.HostLost }) endedAfter = waited
        }
        assertTrue(dials >= 2, "rig: Bob dialled the restarted host")
        return Outcome(log.since(mark), roomIdBefore, bob, up.room, endedAfter, rejoin = { factory.join(tag).also { ticks(5) } })
    }

    private fun TestScope.ticks(n: Int) = repeat(n) {
        testScheduler.advanceTimeBy(config.interval)
        testScheduler.runCurrent()
    }

    /** The restarted host is not the one Bob's room pinned: the join ends in the window, and a fresh room takes it. */
    private suspend fun TestScope.assertEndsTheJoinAndAFreshRoomTakesTheHost(o: Outcome) {
        val shown = o.since.joinToString { it.describe() }
        val lost = o.since.filterIsInstance<MembershipEvent.HostLost>()
        val heldByNewHost = o.restarted.roster.value
        val fresh = o.rejoin()
        assertAll(
            { assertEquals(FailureReason.WindowExpired, lost.singleOrNull()?.reason, "the join ends: $shown") },
            { assertTrue(assertNotNull(o.endedAfter, shown) <= config.reconnectWindow + config.interval, "within the window: ${o.endedAfter}") },
            { assertTrue(o.since.none { it is MembershipEvent.Readmitted || it is MembershipEvent.Resumed }, shown) },
            { assertEquals(FIRST_ROOM, o.roomIdBefore, "rig: Bob's room knew the first room's id") },
            { assertEquals(FIRST_ROOM, o.joined.roomId.value, "the ended room keeps the id it had") },
            { assertEquals(emptySet(), heldByNewHost, "the new host admitted nobody from the old room") },
            { assertEquals(o.restarted.roomId.value, fresh.roomId.value, "a fresh room is admitted to the restarted host's") },
            { assertEquals(setOf(fresh.selfId), o.restarted.roster.value.map { it.id }.toSet(), "and the host seats it") },
        )
        fresh.leave()
    }

    /** An in-memory key store and a minted room id: nothing of the old host is left but its peer id. */
    @Test
    fun aHostBackWithAnotherKeyAndRoomEndsTheJoin() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertEndsTheJoinAndAFreshRoomTakesTheHost(restart(thenKeys = fakeKeyStore(2), thenRoom = OTHER_ROOM))
    }

    /** A durable key store and a minted room id, the ordinary restart of an app that names no room id. */
    @Test
    fun aHostBackWithItsKeyInAnotherRoomEndsTheJoin() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertEndsTheJoinAndAFreshRoomTakesTheHost(restart(thenKeys = fakeKeyStore(0), thenRoom = OTHER_ROOM))
    }

    /** The app fixes the room id, and the key store is in memory: the id alone does not make it the same host. */
    @Test
    fun aHostBackWithAnotherKeyInTheSameRoomEndsTheJoin() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertEndsTheJoinAndAFreshRoomTakesTheHost(restart(thenKeys = fakeKeyStore(2), thenRoom = FIRST_ROOM))
    }

    /** The control: same key, same room id. The seat is gone with the old process, so Bob is a new member of it. */
    @Test
    fun aHostBackWithItsKeyAndRoomReadmitsTheJoiner() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val o = restart(thenKeys = fakeKeyStore(0), thenRoom = FIRST_ROOM)
        val shown = o.since.joinToString { it.describe() }
        assertAll(
            { assertIs<MembershipEvent.Readmitted>(o.since.firstOrNull { it is MembershipEvent.Readmitted }, shown) },
            { assertTrue(o.since.none { it is MembershipEvent.HostLost }, shown) },
            { assertEquals(setOf(o.joined.selfId), o.restarted.roster.value.map { it.id }.toSet(), "the host seats Bob") },
        )
        o.joined.leave()
    }

    private companion object {
        val FIRST_ROOM = RoomId("room-1")
        val OTHER_ROOM = RoomId("room-2")
    }
}
