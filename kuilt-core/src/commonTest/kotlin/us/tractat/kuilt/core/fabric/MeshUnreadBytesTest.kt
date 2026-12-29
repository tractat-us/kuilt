@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024
private const val MIB = 1024 * KIB

/** What each link may hold beside the inbox: its window, and the frame that is rebuilt there. */
private const val WINDOW = 256 * KIB

/**
 * One peer floods a hub with large frames, and another says a word each second (#4897). The hub holds 4 MiB for its app. A peer
 * is let go for an app that has stopped, and not for one that is slow.
 */
class MeshUnreadBytesTest {
    @Test
    fun anAppThatReadsNothingHoldsFourMebibytesAndTheSenderFindsOut(): TestResult = test {
        val table = table()
        val large = table.floods("large", MIB)
        delay(9.seconds)
        val held = table.unread()
        val keptSoFar = large.hears()
        delay(5.seconds)
        assertAll(
            { assertTrue(held in 4L * MIB..5L * MIB + WINDOW, "$held bytes are held") },
            { assertTrue(keptSoFar) },
            { assertTrue(!large.hears(), "it lets go of a hub that shows no progress for 10 s") },
        )
    }

    /** The app takes 5 s for each frame. */
    @Test
    fun anAppThatReadsSlowlyLosesNobody(): TestResult = test {
        val table = table()
        table.appTakes(5.seconds)
        val large = table.floods("large", MIB)
        val small = table.says("small", every = 1.minutes)
        var most = 0L
        repeat(300) {
            delay(1.seconds)
            most = maxOf(most, table.unread())
        }
        assertAll(
            { assertTrue(large.hears() && small.hears(), "both are kept: ${large.events} ${small.events}") },
            { assertTrue(most <= 5L * MIB + 2 * WINDOW, "$most bytes were held") },
            { assertInOrder(table.got.getValue("large")) },
            { assertEquals((0..4).toList(), table.got.getValue("small").take(5)) },
        )
    }

    /** The app reads as fast as frames come, so the other peer's words come through at once. */
    @Test
    fun aHealthyPeerIsHeardBesideAFlood(): TestResult = test {
        val table = table()
        table.appTakes(Duration.ZERO)
        val large = table.floods("large", MIB)
        val small = table.says("small", every = 1.seconds)
        delay(1.minutes)
        assertAll(
            { assertTrue(large.hears() && small.hears()) },
            { assertEquals((0 until 60).toList(), table.got.getValue("small").take(60)) },
            { assertTrue(table.got.getValue("large").size > 500) },
        )
    }

    /** 200 words are unread as the frame comes, and the app needs 400 s for them. */
    @Test
    fun aLargeFrameBehindManySmallOnesCostsNobodyAPlace(): TestResult = test {
        val table = table()
        val other = table.says("small", every = Duration.ZERO, words = 200)
        delay(1.seconds)
        table.appTakes(2.seconds)
        val large = table.floods("large", 16 * MIB - 1, frames = 3)
        delay(8.minutes)
        assertAll(
            { assertTrue(large.hears() && other.hears(), "both are kept: ${large.events} ${other.events}") },
            { assertEquals((0 until 200).toList(), table.got.getValue("small")) },
            { assertEquals(listOf(0, 1, 2), table.got.getValue("large")) },
        )
    }

    /** A link of the same peer is still opening, so its frames wait in the hold for 2 s. Every 300 ms one goes in beyond the limit. */
    @Test
    fun theHoldIsLimitedWhileAnotherLinkOpens(): TestResult = test {
        val table = table()
        table.appTakes(Duration.ZERO)
        table.opensNoLink("large")
        val large = table.floods("large", MIB)
        delay(1_900.milliseconds)
        val held = table.unread()
        delay(10.seconds)
        assertAll(
            { assertTrue(held in 4L * MIB..11L * MIB, "$held bytes are held, and the network brings 38 MiB") },
            { assertTrue(large.hears()) },
            { assertTrue(table.got.getValue("large").size > 50) },
            { assertInOrder(table.got.getValue("large")) },
        )
    }

    /** A session of two has the same limit. */
    @Test
    fun aLinkOfTwoIsLimitedToo(): TestResult = test {
        val (near, far) = steppedConnectionPair(256 * KIB)
        val dispatcher = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)
        val paced = LinkSettings(offers = setOf(Paced), needs = setOf(Paced))
        val opens = async { greeted(near, PeerId("reads nothing"), dispatcher, emptySet(), settings = paced) }
        val sender = greeted(far, PeerId("sends"), dispatcher, emptySet(), settings = paced)
        val reader = opens.await()
        backgroundScope.launch { runCatchingCancellable { while (true) sender.broadcast(ByteArray(MIB)) } }
        delay(9.seconds)
        val held = checkNotNull(reader.arrivedFrom(sender.selfId))
        val kept = sender.peers.value.size == 2
        delay(5.seconds)
        assertAll(
            { assertTrue(held in 4L * MIB..5L * MIB + WINDOW, "$held bytes are held") },
            { assertTrue(kept) },
            { assertEquals(1, sender.peers.value.size, "it finds out") },
        )
    }

    private suspend fun TestScope.table() = Table(this, testMesh("hub"))

    private fun assertInOrder(frames: List<Int>) = assertEquals(frames.indices.toList(), frames)

    private class Peer(val mesh: Mesh, val events: List<MeshEvent>) {
        fun hears() = mesh.peers.value.size == 2
    }

    /** A hub and its app. Each frame that a peer sends begins with its number. */
    private class Table(private val test: TestScope, private val hub: Mesh) {
        val got = mutableMapOf<String, List<Int>>()
        private var read = 0L
        private val peers = mutableListOf<PeerId>()

        fun appTakes(pause: Duration) = test.backgroundScope.launch {
            hub.incoming.collect { frame: Swatch ->
                read += frame.payloadSize + 1
                val id = checkNotNull(frame.sender).value
                val number = frame.toByteArray().let { (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) }
                got[id] = got[id].orEmpty() + number
                delay(pause)
            }
        }

        /** The peer says who it is on one more link, and nothing after that. */
        fun opensNoLink(id: String) {
            val (left, right) = connectionPair()
            test.backgroundScope.launch { runCatchingCancellable { hub.addLink(left) } }
            test.backgroundScope.launch { right.send(meshGreeting(PeerId(id), meshNonce(0x50), LinkStanding.NEW).first()) }
        }

        /** What has come from all and is not with the app, headers not counted. */
        fun unread(): Long = peers.sumOf { hub.arrivedFrom(it) ?: 0L } - read

        suspend fun floods(id: String, bytes: Int, frames: Int = Int.MAX_VALUE): Peer = joins(id).also { peer ->
            test.backgroundScope.launch {
                // With nobody left a broadcast returns at once, and this would never end.
                var n = 0
                while (n < frames && peer.hears()) peer.mesh.broadcast(numbered(n++, bytes))
            }
        }

        suspend fun says(id: String, every: Duration, words: Int = Int.MAX_VALUE): Peer = joins(id).also { peer ->
            test.backgroundScope.launch {
                repeat(words) {
                    peer.mesh.broadcast(numbered(it, 100))
                    delay(every)
                }
            }
        }

        private fun numbered(n: Int, bytes: Int) = ByteArray(bytes).also {
            it[0] = n.toByte()
            it[1] = (n shr 8).toByte()
        }

        /** Over a network of 20 MiB a second. */
        private suspend fun joins(id: String): Peer {
            val events = mutableListOf<MeshEvent>()
            val far = test.testMesh(id, onEvent = { events += it })
            val (left, nearLeft) = steppedConnectionPair(256 * KIB)
            val (nearRight, right) = steppedConnectionPair(256 * KIB)
            for ((from, to) in listOf(nearLeft to nearRight, nearRight to nearLeft)) test.backgroundScope.launch {
                from.incoming.collect {
                    delay(1.seconds * (it.size.toDouble() / (20 * MIB)) + 1.milliseconds)
                    if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
                }
            }
            test.backgroundScope.launch { hub.addLink(left) }
            far.addLink(right)
            peers += PeerId(id)
            return Peer(far, events)
        }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
