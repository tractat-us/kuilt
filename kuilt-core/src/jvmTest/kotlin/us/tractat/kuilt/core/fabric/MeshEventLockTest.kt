@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * No event is told while the mesh's lock is held: another thread can use the mesh from within the callback (#4572). On the JVM only, since
 * the lock lets the thread that holds it in again, and a second thread is what shows it.
 */
class MeshEventLockTest {
    @Test
    fun anotherThreadCanUseTheMeshWhileAnEventIsTold(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val free = mutableListOf<Pair<String?, Boolean>>()
        lateinit var hub: Mesh
        hub = testMesh("hub", onEvent = { event ->
            // `maxPayloadBytes` takes the lock.
            val other = thread(isDaemon = true) { hub.maxPayloadBytes }.apply { join(2_000) }
            free += event::class.simpleName to !other.isAlive
        })
        val a = PeerId("a")
        joinByHand(hub, a).stop()
        hub.broadcast(byteArrayOf(1))
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()

        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stop()
        hub.broadcast(byteArrayOf(2))
        runCurrent()
        val new = joinByHand(hub, a, nonce = 0)
        old.fail()
        runCurrent()

        new.breakWith(IllegalStateException("the radio is off"))
        runCurrent()

        joinByHand(hub, PeerId("b")).stop()
        hub.broadcast(byteArrayOf(3))
        runCurrent()
        hub.close()
        assertEquals(
            listOf("Stalled", "FramesLost", "Drained", "FramesLost", "LinkLost", "FramesLost").sortedBy { it },
            free.map { it.first.orEmpty() }.sortedBy { it },
            "rig: every kind was told",
        )
        assertEquals(emptyList(), free.filterNot { it.second }, "told while the lock was held")
    }
}
