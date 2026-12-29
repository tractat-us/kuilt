@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission

/**
 * Verifies that [RoomReplicator] produces identical convergence behaviour to the
 * hand-wired `room.channel(id)` + [Quilter] pattern it replaces.
 *
 * The acceptance criterion from issue #243: two peers, one using [RoomReplicator]
 * and one hand-wiring [Quilter] directly, must reach the same converged CRDT
 * value — proving the wrapper introduces no behavioural difference.
 */
class RoomReplicatorTest {

    private val config = QuilterConfig(expectVirtualTime = true)

    @Test
    fun `RoomReplicator converges identically to hand-wired Quilter`() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val testClock: () -> kotlin.time.Instant = { kotlin.time.Instant.fromEpochMilliseconds(0L) }
            val hostRoom = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "device-0" }).host(Pattern("Alice"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val joinerRoom = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "device-1" }).join(InMemoryTag("Bob"))

            hostRoom.roster.first { it.size == 1 }
            joinerRoom.roster.first { it.isNotEmpty() }
            val virtualClock = MonotonicMillis { testScheduler.currentTime }

            // Host uses the RoomReplicator wrapper.
            val repWrapper = RoomReplicator(
                room = hostRoom,
                id = "crdt-test",
                initial = GCounter.ZERO,
                stateSerializer = GCounter.serializer(),
                scope = backgroundScope,
                config = config,
                clock = virtualClock,
                random = Random(1L),
            )

            // Joiner uses the hand-wired path that RoomReplicator replaces.
            val repHandWired = Quilter(
                replica = ReplicaId(joinerRoom.selfId.value),
                seam = joinerRoom.channel("crdt-test"),
                initial = GCounter.ZERO,
                stateSerializer = GCounter.serializer(),
                scope = backgroundScope,
                config = config,
                clock = virtualClock,
                random = Random(2L),
            )

            repWrapper.apply(repWrapper.state.value.inc(repWrapper.replica, 3L))
            repHandWired.apply(repHandWired.state.value.inc(repHandWired.replica, 5L))

            testScheduler.advanceUntilIdle()

            assertEquals(
                repHandWired.state.value,
                repWrapper.state.value,
                "wrapper and hand-wired replicator must converge to the same state",
            )
            assertEquals(8L, repWrapper.state.value.value, "converged total must be 8")

            joinerRoom.leave()
            hostRoom.leave()
        }

    /** An app that stores its state passes the id it wrote under before (#4821). */
    @Test
    fun `a replicator writes under the id it is given, and under a new one if it is given none`() = runTest(UnconfinedTestDispatcher()) {
        val factory = SeamRoomFactory(InMemoryLoom(), backgroundScope, { kotlin.time.Instant.fromEpochMilliseconds(0L) }, fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "device-0" })
        val room = factory.host(Pattern("Alice"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val clock = MonotonicMillis { testScheduler.currentTime }
        val stored = ReplicaId("stored-id")
        val given = RoomReplicator(room, "given", GCounter.ZERO, GCounter.serializer(), backgroundScope, config, clock, Random(1L), replica = stored)
        val unnamed = List(2) { RoomReplicator(room, "unnamed-$it", GCounter.ZERO, GCounter.serializer(), backgroundScope, config, clock, Random(2L)) }

        given.mutate { it.inc(given.replica, 3L) }

        assertAll(
            { assertEquals(stored, given.replica) },
            { assertEquals(GCounter.ZERO.inc(stored, 3L).delta, given.state.value) },
            { assertEquals(3, (unnamed.map { it.replica } + ReplicaId(room.selfId.value)).toSet().size, "each is new, and none is the peer's own") },
        )
    }
}
