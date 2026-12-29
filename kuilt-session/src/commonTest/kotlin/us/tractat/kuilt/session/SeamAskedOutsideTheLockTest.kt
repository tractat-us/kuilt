@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.asksOnlyThisDevice
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A room asks its seam what has arrived, and what still waits, with its own lock let go (#3620).
 *
 * A seam takes a lock of its own to answer. A mesh publishes `peers` under that one, and a room on an unconfined scope then takes its own
 * lock right there. Asked under the room's lock, the two wait for each other. `DetectorStartConcurrencyTest` does that on real threads.
 */
class SeamAskedOutsideTheLockTest {
    @Test
    fun aRoomOnAnUnconfinedScopeAsksOutsideItsLock() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val seams = listOf(loom.host(Pattern("table")), loom.join(InMemoryTag("table"))).map { AskedSeam(it) }
        val rooms = seams.mapIndexed { n, seam -> room(n, seam).also { seam.room = it } }
        rooms.forEach { it.start() }
        rooms.forEach { room -> room.roster.first { it.isNotEmpty() } }
        advanceTimeBy(1.minutes)
        assertAll(
            { assertTrue(seams.all { it.asked > 0 }, "rig: each room asks its seam") },
            { assertEquals(List(2) { emptyList<String>() }, seams.map { it.underTheLock }) },
            { assertTrue(seams.all { it.flushes > 0 }, "rig: each room flushes its seam") },
            { assertEquals(List(2) { 0 }, seams.map { it.flushesForMore }, "an admission and a heartbeat wait for no far app") },
        )
    }

    private class AskedSeam(private val under: Seam) : Seam by under {
        lateinit var room: SeamRoom
        val underTheLock = mutableListOf<String>()
        var asked = 0
        var flushes = 0
        var flushesForMore = 0

        override fun arrivedFrom(peer: PeerId): Long? = 0L.also { heard("arrivedFrom") }

        override suspend fun flush(timeout: Duration): FlushOutcome {
            heard("flush")
            flushes++
            if (!asksOnlyThisDevice()) flushesForMore++
            return under.flush(timeout)
        }

        private fun heard(what: String) {
            asked++
            if (room.holdsLockForTest()) underTheLock += what
        }
    }

    private suspend fun TestScope.room(n: Int, seam: Seam) = SeamRoom(
        seam = seam,
        role = if (n == 0) SessionRole.Host else SessionRole.Joiner,
        memberName = "member $n",
        scope = backgroundScope + UnconfinedTestDispatcher(testScheduler),
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        device = RoomDevice.of(fakeKeyStore(n), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        roomId = if (n == 0) RoomId("room-1") else null,
        admission = if (n == 0) HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()) else null,
    )
}
