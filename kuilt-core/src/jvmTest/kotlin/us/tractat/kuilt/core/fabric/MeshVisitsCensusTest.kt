@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.debug.DebugProbes
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A server lives on while its clients come and go. */
class MeshVisitsCensusTest {
    /** Each peer has a coroutine that writes to it, and each link several. A visit that leaves one behind costs a server that much for ever. */
    @Test
    fun aThousandVisitsLeaveNoCoroutineBehind() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        DebugProbes.install()
        try {
            // Its own, so that its coroutines can be told from all others in the process.
            val hubs = StandardTestDispatcher(testScheduler)
            fun census() = DebugProbes.dumpCoroutinesInfo().count { it.context[ContinuationInterceptor] === hubs }
            val hub = hubMesh(LinkMemory(PeerId("hub")), emptyList(), hubs, Random(1))
            val far = hubMesh(LinkMemory(PeerId("far")), emptyList(), StandardTestDispatcher(testScheduler), Random(2))
            backgroundScope.launch { far.incoming.collect { } }
            runCurrent()
            val before = census()
            var during = 0
            repeat(1_000) {
                val (mine, theirs) = connectionPair()
                listOf(async { hub.addLink(mine) }, async { far.addLink(theirs) }).awaitAll()
                hub.broadcast(ByteArray(10))
                runCurrent()
                if (it == 0) during = census()
                mine.close()
                theirs.close()
                runCurrent()
            }
            val after = census()
            hub.close()
            far.close()
            assertTrue(during > before, "rig: a visit has coroutines, and they are seen")
            assertEquals(before, after)
        } finally {
            DebugProbes.uninstall()
        }
    }
}
