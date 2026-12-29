@file:OptIn(TestOnlyKeyScheme::class, CoreInternalApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a lock-order inversion needs real threads
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * A host's room on an unconfined scope, over a mesh that peers join and leave from six threads (#3620). The room starts a detector for each,
 * which asks the mesh what has arrived, and the mesh publishes its peers under its own lock to that same room. With the detector started
 * under the room's lock, two threads waited for each other within a second.
 *
 * It looks for the deadlock on the JVM's own list of them, on threads that no coroutine machinery has to end. So a red run is quick, and
 * leaves its stuck daemon threads behind. `SeamAskedOutsideTheLockTest` holds the same on every target, on one thread.
 */
class DetectorStartConcurrencyTest {
    @Test
    fun peersJoinAndLeaveARoomOnAnUnconfinedScopeWithoutADeadlock() {
        val all = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val unconfined = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hub = runBlocking { hubMesh(LinkMemory(PeerId("hub")), emptyList(), Dispatchers.Default, Random(1)) }
        runBlocking { room(hub, SessionRole.Host, unconfined, key = 0) }
        val stop = AtomicBoolean()
        val joined = AtomicInteger()
        repeat(6) { t ->
            thread(isDaemon = true, name = "peers-$t") {
                runBlocking { generateSequence(1) { it + 1 }.takeWhile { !stop.get() }.forEach { n -> joinAndLeave(hub, PeerId("p$t-$n"), all, key = 1 + t, joined) } }
            }
        }
        val beans = ManagementFactory.getThreadMXBean()
        val until = TimeSource.Monotonic.markNow() + 8.seconds
        var stuck: LongArray? = null
        while (stuck == null && until.hasNotPassedNow()) {
            Thread.sleep(100)
            stuck = beans.findDeadlockedThreads()
        }
        stop.set(true)
        val report = stuck?.let { ids -> beans.getThreadInfo(ids, 80).map { "${it.threadName} waits for ${it.lockName}: ${it.stackTrace.filter { at -> "kuilt" in at.className }.take(12)}" } }
        assertAll(
            { assertEquals(null, report, "threads in a deadlock") },
            { assertTrue(joined.get() > 20, "rig: ${joined.get()} peers joined") },
        )
        all.cancel()
        unconfined.cancel()
    }

    private suspend fun joinAndLeave(hub: Mesh, id: PeerId, all: CoroutineScope, key: Int, joined: AtomicInteger) {
        val (left, right) = steppedConnectionPair(256 * 1024)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val far = all.async { peerMesh(LinkMemory(id), listOf(right), Dispatchers.Default, Random(key)) }
        val added = all.async { hub.addLink(left) }
        withTimeoutOrNull(3.seconds) {
            val seam = far.await()
            added.await()
            room(seam, SessionRole.Joiner, scope, key).roster.first { it.isNotEmpty() }
            joined.incrementAndGet()
            seam.close()
        }
        scope.cancel()
    }

    private suspend fun room(seam: Seam, role: SessionRole, scope: CoroutineScope, key: Int): SeamRoom = SeamRoom(
        seam = seam,
        role = role,
        memberName = role.name,
        scope = scope,
        clock = { Instant.fromEpochMilliseconds(System.currentTimeMillis()) },
        device = RoomDevice.of(fakeKeyStore(key), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        roomId = if (role == SessionRole.Host) RoomId("room-1") else null,
        admission = if (role == SessionRole.Host) HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()) else null,
    ).also { it.start() }
}
