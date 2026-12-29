@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** The server's own [MeshLimits] hold for each of its clients (#4572). */
class MuxServerLoomLimitsTest {
    @Test
    fun aClientThatStopsReadingIsLetGoAfterTheServersOwnBound(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(
            source, backgroundScope, PeerId("server"), RoomAuthorizer.AllowAll, dispatcher + LinkTime(testScheduler.timeSource),
            random = Random(0), limits = MeshLimits(stallBound = 3.seconds),
        )
        val room = loom.host(Pattern("table"))
        val phone = PeerId("phone")
        val (hubs, mine) = connectionPair()
        val link = HoldableConnection(hubs)
        source.offer(link)
        val base = peerMesh(phone, listOf(mine), dispatcher, Random(1))
        NamedMux(base, backgroundScope).channel("table").broadcast(byteArrayOf(1))
        runCurrent()

        link.hold()
        backgroundScope.launch { room.broadcast(byteArrayOf(2)) } // It waits for the client.
        runCurrent()
        advanceTimeBy(2.seconds)
        val before = loom.connectedPeers.value
        advanceTimeBy(2.seconds)
        val after = loom.connectedPeers.value
        loom.close()
        assertAll({ assertEquals(setOf(phone), before) }, { assertEquals(emptySet(), after) })
    }
}
