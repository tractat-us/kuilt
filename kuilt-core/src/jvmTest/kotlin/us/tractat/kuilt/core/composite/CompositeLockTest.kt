package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Nobody is woken with a composite's lock held (#4518). On an unconfined scope whoever is woken runs there and then, so
 * its code, or a ply's, would run under the lock and hold up every other caller.
 *
 * Everything here is unconfined and on one thread. The one place that would run under the lock does so every time.
 */
class CompositeLockTest {
    private val underLock = ConcurrentLinkedQueue<String>()
    private val looks = AtomicInteger()
    private lateinit var host: CompositeSeam

    /** Asks from another thread, as the lock would let this one in again. */
    private fun look(where: String) {
        looks.incrementAndGet()
        var free = false
        thread { free = host.peersStrandOrNull() != null }.join()
        if (!free) underLock += where
    }

    @Test
    fun callersAndPliesRunWithTheLockFree(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val unconfined = UnconfinedTestDispatcher(testScheduler)
        val stall = CompletableDeferred<Unit>()
        val plies = listOf(PlyId("a") to Ply(), PlyId("b") to Ply())
        val desired = MutableStateFlow<List<Pair<PlyId, Loom>>>(plies)
        host = CompositeLoom(desired, unconfined).host(Pattern("host")) as CompositeSeam
        val callers = CoroutineScope(unconfined + Job())
        callers.launch { host.peers.collect { look("peers") } }
        callers.launch { host.state.collect { look("state") } }
        plies.forEach { (_, ply) -> ply.looking = true }
        val joiner = CompositeLoom(plies.map { (id, ply) -> id to ply.fabric }, unconfined).join(InMemoryTag("join"))

        host.broadcast(byteArrayOf(1))
        plies.forEach { (_, ply) -> ply.stall = stall }
        fun call(name: String, block: suspend () -> Unit) = callers.launch {
            try {
                block()
            } finally {
                look(name)
            }
        }
        // Enough to fill the queues, so that some calls wait for a ply and some for room.
        val full = List(6) { call("a broadcast") { host.broadcast(ByteArray(PlyLink.MAX_QUEUED_BYTES / 4)) } }
        val direct = call("a sendTo") { host.sendTo(joiner.selfId, byteArrayOf(2)) }
        val flush = call("a flush") { host.flush(Duration.INFINITE) }
        val waiting = (full + direct + flush).count { it.isActive }
        full.first().cancel()
        full.last().cancel()
        desired.value = plies.take(1)
        stall.complete(Unit)
        (full + direct + flush).joinAll()

        plies.forEach { (_, ply) -> ply.stall = CompletableDeferred() }
        val cutOff = call("a broadcast cut off by close") { host.broadcast(byteArrayOf(3)) }
        val waitedForClose = cutOff.isActive
        host.close()
        cutOff.join()

        assertAll(
            { assertEquals(8, waiting, "the rig: every call waited") },
            { assertTrue(waitedForClose, "the rig: so did the last") },
            { assertTrue(looks.get() > 20, "the rig looked ${looks.get()} times") },
            { assertEquals(emptyList(), underLock.toList().distinct()) },
        )
        joiner.close()
        callers.cancel()
    }

    /** A composite that nobody has joined looks at its plies' rosters before it says it is up. */
    @Test
    fun aPlysRosterIsReadWithTheLockFreeWhileNobodyIsThere(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val ply = Ply()
        host = CompositeLoom(listOf(PlyId("a") to ply), StandardTestDispatcher(testScheduler)).host(Pattern("host")) as CompositeSeam
        val openedBeforeTheLook = host.state.value is SeamState.Woven
        ply.looking = true
        ply.lookAtRosters = true
        testScheduler.runCurrent()
        val seen = looks.get()
        assertAll(
            { assertFalse(openedBeforeTheLook, "the rig: it was not up yet") },
            { assertTrue(host.state.value is SeamState.Woven, "the rig: it is up now") },
            { assertTrue(seen > 0, "the rig: nobody read the roster") },
            { assertEquals(emptyList(), underLock.toList().distinct()) },
        )
        ply.looking = false
        host.close()
    }

    private inner class Ply(val fabric: InMemoryLoom = InMemoryLoom()) : Loom by fabric {
        var looking = false
        var lookAtRosters = false
        var stall: CompletableDeferred<Unit>? = null

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val seam = fabric.weave(rendezvous)
            return object : Seam by seam {
                override val peers: StateFlow<Roster>
                    get() = seam.peers.also { if (looking && lookAtRosters) look("a ply's peers") }

                override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                    if (looking) look("a ply's sendTo")
                    stall?.await()
                    seam.sendTo(peer, payload)
                }
            }
        }
    }
}
