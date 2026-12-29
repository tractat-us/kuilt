@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024

/**
 * On a seam of three, a small frame for a peer waits in `sendTo` while a large one for the same peer is on its way, and one for the other peer
 * does not. The heartbeat detector goes by that: a ping that has not returned has not left this device (#3620).
 */
class SendToWaitsForTheLinkTest {
    private val self = PeerId("self")
    private val slow = PeerId("slow")
    private val quick = PeerId("quick")

    @Test
    fun onAMesh() = waits { toSlow, toQuick -> hubMesh(LinkMemory(self), listOf(toSlow, toQuick), time(), Random(1)) }

    @Test
    fun inARoomOfAHub() = waits(farChannel = "table") { toSlow, toQuick ->
        val source = InMemoryConnectionSource()
        val room = MuxServerLoom(source, backgroundScope, self, RoomAuthorizer.AllowAll, time(), random = Random(1)).host(Pattern("table"))
        source.offer(toSlow)
        source.offer(toQuick)
        room
    }

    @Test
    fun onAComposite() = waits(farComposite = true) { toSlow, toQuick ->
        composite(self, hubMesh(LinkMemory(self), listOf(toSlow, toQuick), time(), Random(1)))
    }

    private fun waits(
        farChannel: String? = null,
        farComposite: Boolean = false,
        near: suspend TestScope.(toSlow: Connection, toQuick: Connection) -> Seam,
    ) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (toSlow, atSlow) = link(20 * KIB)
        val (toQuick, atQuick) = link(10 * KIB * KIB)
        val opening = async { near(toSlow, toQuick) }
        for ((id, conn) in listOf(slow to atSlow, quick to atQuick)) backgroundScope.launch {
            val mesh = hubMesh(LinkMemory(id), listOf(conn), time(), Random(2))
            val far = when {
                farChannel != null -> NamedMux(mesh, backgroundScope).channel(farChannel)
                farComposite -> composite(id, mesh)
                else -> mesh
            }
            launch { far.incoming.collect { } }
            far.peers.first { it.size > 1 }
            far.broadcast(byteArrayOf(1))
        }
        val seam = opening.await()
        backgroundScope.launch { seam.incoming.collect { } }
        seam.peers.first { it.size == 3 }
        delay(1.seconds)
        val large = async { seam.sendTo(slow, ByteArray(2 * KIB * KIB)) }
        delay(1.seconds)
        val toTheSlow = async { seam.sendTo(slow, byteArrayOf(2)) }
        val toTheQuick = async { seam.sendTo(quick, byteArrayOf(2)) }
        delay(30.seconds)
        val waiting = listOf(large.isActive, toTheSlow.isActive, toTheQuick.isActive)
        large.await()
        delay(20.seconds)
        assertAll(
            { assertEquals(listOf(true, true, false), waiting, "the large frame, the small one behind it, the one for the other peer") },
            { assertEquals(false, toTheSlow.isActive, "and it goes once the link has taken it") },
        )
    }

    private fun TestScope.time() = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)

    private suspend fun TestScope.composite(id: PeerId, ply: Seam): Seam {
        val given = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = ply
        }
        return CompositeLoom(listOf(PlyId("only") to given), dispatcher = time()).weave(Rendezvous.New(Pattern("table"), ChosenHostId(id, ChosenHostId.OldClients.TellNothing)))
    }

    private fun TestScope.link(bytesPerSecond: Int): Pair<Connection, Connection> {
        val (left, nearLeft) = steppedConnectionPair(64 * KIB)
        val (nearRight, right) = steppedConnectionPair(64 * KIB)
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
}
