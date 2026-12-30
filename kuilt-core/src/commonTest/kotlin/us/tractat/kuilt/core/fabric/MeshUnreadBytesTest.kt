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
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    /** A link of the same peer is still opening, so its frames wait in the hold for 2 s. */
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
            { assertTrue(held in 4L * MIB..5L * MIB + WINDOW, "$held bytes are held, and the network brings 38 MiB") },
            { assertTrue(large.hears()) },
            { assertTrue(table.got.getValue("large").size > 50) },
            { assertInOrder(table.got.getValue("large")) },
        )
    }

    /** The app reads at once, so all that is held waits in the hold for the other link. */
    @Test
    fun aHoldForMoreFramesHasRoomForMoreBytes(): TestResult = test {
        val table = Table(this, testMesh("hub", limits = MeshLimits(orderingHoldCapacity = 768)))
        table.appTakes(Duration.ZERO)
        table.opensNoLink("large")
        table.floods("large", MIB)
        delay(1_900.milliseconds)
        val held = table.unread()
        assertTrue(held in 12L * MIB..13L * MIB + WINDOW, "$held bytes are held")
    }

    /** A session of two has the same limit. */
    @Test
    fun aLinkOfTwoIsLimitedToo(): TestResult = test {
        val (sender, reader) = two(DeliveryPolicy.Reliable)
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

    /** 100 words are unread, then comes one photo of 5 MiB, and then two words from each of the [others]. */
    private suspend fun TestScope.photoBetweenWords(others: Int, app: Table.() -> Unit) {
        val table = table()
        val small = table.says("small", every = Duration.ZERO, words = 100)
        delay(1.seconds)
        table.app()
        val photo = table.floods("photo", 5 * MIB, frames = 1)
        delay(1.seconds)
        val rest = List(others) { table.says("other$it", every = Duration.ZERO, words = 2) }
        delay(6.minutes)
        assertAll(
            { assertEquals(emptyList(), (rest + small + photo).filter { !it.hears() }.map { it.mesh.selfId.value }, "they let go of a hub whose app never stopped") },
            { assertEquals(100 + 1 + 2 * others, table.got.values.sumOf { it.size }) },
        )
    }

    @Test
    fun wordsBehindAPhotoWithAnAppThatTakesOneEveryTwoSeconds(): TestResult = test { photoBetweenWords(others = 10) { appTakes(2.seconds) } }

    /** This end waits 2 minutes for a peer that has stopped, and the far end 10 s. The photos wait for 20 s. */
    @Test
    fun anEndWithMorePatienceThanItsPeersKeepsThem(): TestResult = test {
        val table = Table(this, testMesh("hub", limits = MeshLimits(stallBound = 2.minutes)))
        table.says("small", every = Duration.ZERO, words = 100)
        delay(1.seconds)
        table.appTakes(200.milliseconds)
        val photos = table.floods("photos", 5 * MIB, frames = 2)
        delay(1.minutes)
        assertAll({ assertTrue(photos.hears(), "${photos.events}") }, { assertEquals(listOf(0, 1), table.got["photos"]) })
    }

    /** It takes ten frames at once, and then works for 8 s. */
    @Test
    fun wordsBehindAPhotoWithAnAppThatTakesTenEveryEightSeconds(): TestResult = test { photoBetweenWords(others = 3) { appTakes(8.seconds, atOnce = 10) } }

    @Test
    fun photosFromThreeWithAnAppThatTakesTenEveryEightSeconds(): TestResult = test {
        val table = table()
        table.says("small", every = Duration.ZERO, words = 100)
        delay(1.seconds)
        table.appTakes(8.seconds, atOnce = 10)
        val photos = List(3) { table.floods("photo$it", 5 * MIB, frames = 3) }
        var most = 0L
        repeat(360) {
            delay(1.seconds)
            most = maxOf(most, table.unread())
        }
        assertAll(
            { assertTrue(photos.all { it.hears() }) },
            { assertEquals(List(3) { listOf(0, 1, 2) }, List(3) { table.got["photo$it"] }) },
            // One photo in the inbox, and one on each link: whole and waiting, or being put together.
            { assertTrue(most <= 4L * 5 * MIB + 4 * WINDOW, "$most bytes were held") },
        )
    }

    /**
     * Twenty others send a hundred frames each, far more than the app gets to, since it takes one every 8 s. So a frame waits until the app has read the 256 before it,
     * and a turn of each link after that.
     */
    @Test
    fun aFrameThatWaitsForHalfAnHourBehindManyOthersCostsNobodyItsPlace(): TestResult = test {
        val table = table()
        val others = List(20) { table.floods("other$it", 100, frames = 100) }
        delay(1.seconds)
        val one = table.says("one", every = Duration.ZERO, words = 1)
        delay(1.seconds)
        table.appTakes(8.seconds)
        delay(33.minutes)
        val before = table.got["one"]
        delay(5.minutes)
        assertAll(
            { assertNull(before, "rig: it waits") },
            { assertEquals(listOf(0), table.got["one"]) },
            { assertEquals(emptyList(), (others + one).filter { !it.hears() }.map { it.mesh.selfId.value }) },
        )
    }

    /**
     * The photo waits for 100 s behind words that the app takes one by one. Its sender hears all the while that the app goes on, and no such sign may pass
     * for a report of the photo.
     */
    @Test
    fun aFlushWaitsForAFrameThatWaitsAtASlowApp(): TestResult = test {
        val table = table()
        table.says("small", every = Duration.ZERO, words = 100)
        delay(1.seconds)
        table.appTakes(1.seconds)
        val photo = table.floods("photo", 5 * MIB, frames = 1)
        delay(1.seconds)
        val flushing = async { photo.mesh.flush(Duration.INFINITE) }
        delay(90.seconds)
        val early = flushing.isCompleted
        delay(15.seconds)
        assertAll(
            { assertFalse(early, "the photo has no room yet") },
            { assertTrue(flushing.isCompleted) },
            { assertEquals(listOf(0), table.got["photo"]) },
        )
        assertEquals(FlushOutcome.Drained, flushing.await())
    }

    /** Both links wait as the app stops. */
    @Test
    fun anAppThatStopsIsNoticedWithinTheBoundAndOneThird(): TestResult = test {
        val table = table()
        val app = table.appTakes(1.seconds)
        val peers = listOf(table.floods("large", MIB), table.floods("small", 100))
        delay(1.minutes)
        app.cancel()
        val kept = peers.count { it.hears() }
        delay(6.seconds)
        val soon = peers.count { it.hears() }
        delay(7_500.milliseconds)
        assertAll({ assertEquals(listOf(2, 2), listOf(kept, soon)) }, { assertEquals(0, peers.count { it.hears() }) })
    }

    @Test
    fun anAppThatAsksForMoreFramesHasRoomForMoreBytes(): TestResult = test {
        val table = Table(this, testMesh("hub", policy = DeliveryPolicy(768)))
        table.floods("large", MIB)
        delay(9.seconds)
        val held = table.unread()
        assertTrue(held in 12L * MIB..13L * MIB + WINDOW, "$held bytes are held")
    }

    // ── a session of two, whose caller asked for 4096 frames. 100 of 64 KiB come, more than 4 MiB ──

    @Test
    fun aSessionOfTwoKeepsWhatItsCallerAskedForWhileTheAppIsAway(): TestResult = test { hundredFrames(Overflow.SUSPEND, away = 15.seconds) }

    @Test
    fun aStrictSessionOfTwoTakesWhatItsCallerAskedFor(): TestResult = test { hundredFrames(Overflow.FAIL, away = 1.seconds) }

    @Test
    fun aLossySessionOfTwoTakesWhatItsCallerAskedFor(): TestResult = test { hundredFrames(Overflow.DROP_OLDEST, away = 1.seconds) }

    private suspend fun TestScope.hundredFrames(overflow: Overflow, away: Duration) {
        val (sender, reader) = two(DeliveryPolicy(4096, overflow))
        backgroundScope.launch { runCatchingCancellable { repeat(100) { sender.broadcast(ByteArray(64 * KIB)) } } }
        delay(away)
        var got = 0
        backgroundScope.launch { reader.incoming.collect { got++ } }
        delay(5.seconds)
        assertAll({ assertEquals(2, sender.peers.value.size) }, { assertEquals(100, got) }, { assertEquals(SeamState.Woven, reader.state.value) })
    }

    /** 200 words are unread, and then come three frames of 16 MiB. */
    @Test
    fun largeFramesBehindWordsInASessionOfTwo(): TestResult = test {
        val (sender, reader) = two(DeliveryPolicy.Reliable)
        repeat(200) { sender.broadcast(ByteArray(100)) }
        delay(1.seconds)
        var got = 0
        backgroundScope.launch { reader.incoming.collect { got++; delay(2.seconds) } }
        backgroundScope.launch { runCatchingCancellable { repeat(3) { sender.broadcast(ByteArray(16 * MIB - 1)) } } }
        delay(8.minutes)
        assertAll({ assertEquals(2, sender.peers.value.size) }, { assertEquals(203, got) })
    }

    /** The far end has left, and its large frame waits while the app takes the words before it. That is no app that has stopped. */
    @Test
    fun aLargeFrameIsReadThoughItsSenderHasLeft(): TestResult = test {
        val (sender, reader) = two(DeliveryPolicy.Reliable)
        repeat(50) { sender.broadcast(ByteArray(100)) }
        sender.broadcast(ByteArray(5 * MIB))
        delay(1.seconds)
        sender.close()
        val got = mutableListOf<Int>()
        backgroundScope.launch { reader.incoming.collect { got += it.payloadSize; delay(1.seconds) } }
        delay(2.minutes)
        assertEquals(List(50) { 100 } + 5 * MIB, got)
    }

    private suspend fun TestScope.two(policy: DeliveryPolicy): Pair<Seam, Seam> {
        val (near, far) = steppedConnectionPair(256 * KIB)
        val dispatcher = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)
        val paced = LinkSettings(offers = setOf(Paced), needs = setOf(Paced))
        val opens = async { greeted(near, PeerId("reads"), dispatcher, emptySet(), policy, paced) }
        val sender = greeted(far, PeerId("sends"), dispatcher, emptySet(), settings = paced)
        return sender to opens.await()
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

        /** The app takes [atOnce] frames in one go, and pauses. */
        fun appTakes(pause: Duration, atOnce: Int = 1) = test.backgroundScope.launch {
            var n = 0
            hub.incoming.collect { frame: Swatch ->
                read += frame.payloadSize + 1
                val id = checkNotNull(frame.sender).value
                val number = frame.toByteArray().let { (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) }
                got[id] = got[id].orEmpty() + number
                if (++n % atOnce == 0) delay(pause)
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
