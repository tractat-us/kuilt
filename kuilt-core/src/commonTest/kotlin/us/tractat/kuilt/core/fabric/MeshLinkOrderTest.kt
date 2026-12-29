@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What had arrived on an older link comes first, and nobody healthy is cut while newer frames wait for it (#4572).
 * `docs/architecture/nw-send.md` has the rule. Real meshes at both ends, on virtual time.
 *
 * The app at the hub is slow in each test, so an old link's frames are still unread when the next link opens.
 */
class MeshLinkOrderTest {

    /** The old link is lost, not replaced. So no drain is there to hold the new link's frames back. */
    @Test
    fun framesThatHadArrivedOnALostLinkComeBeforeTheNextLinks(): TestResult = test {
        val hub = mesh("hub", Random(1), DeliveryPolicy(capacity = 1))
        val far = mesh("a", Random(2))
        val (raw, farEnd) = connectionPair()
        val first = Breakable(raw)
        join(hub, first, far, farEnd)
        for (n in 1..5) launch { far.broadcast(byteArrayOf(n.toByte())) }
        runCurrent()

        first.broken = true
        launch { hub.broadcast(byteArrayOf(99)) }
        runCurrent()
        val alone = hub.peers.value
        advanceTimeBy(250.milliseconds)
        runCurrent()
        join(hub, far)
        for (n in 6..8) launch { far.broadcast(byteArrayOf(n.toByte())) }
        runCurrent()

        val got = mutableListOf<Int>()
        backgroundScope.launch { hub.incoming.collect { got += it.toByteArray().single().toInt() } }
        advanceTimeBy(5.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId), alone, "rig: the hub let the peer go before it dialled again") },
            { assertEquals((1..8).toList(), got, "the lost link's frames come first, and none is lost") },
        )
        hub.close(); far.close()
    }

    @Test
    fun aSlowAppKeepsEverybodyWhenALinkIsReplacedAndFramesAreLarge(): TestResult = slowApp(frameBytes = 1_024)

    /** The hold is full for over a minute, since a window has room for 1,598 of these. */
    @Test
    fun aSlowAppKeepsEverybodyWhenALinkIsReplacedAndFramesAreSmall(): TestResult = slowApp(frameBytes = 100)

    /** While the hold is full, the far end hears now and then that the app goes on. How often goes by the limits. */
    @Test
    fun aSlowAppKeepsEverybodyWhenTheStallBoundIsShort(): TestResult = slowApp(frameBytes = 100, MeshLimits(stallBound = 3.seconds))

    private fun slowApp(frameBytes: Int, limits: MeshLimits = MeshLimits()): TestResult = test {
        val rig = flood(frameBytes, limits)
        val app = rig.appTakesOneEvery(50.milliseconds)
        advanceTimeBy(5.seconds)
        runCurrent()
        rig.replaceLinkOfA()
        advanceTimeBy(300.seconds)
        runCurrent()
        app.cancel()
        val numbers = rig.got.groupBy({ it.sender }, { it.number })
        assertAll(
            { assertEquals(1, rig.events.filterIsInstance<MeshDisplacement.Drained>().size, "rig: a link was replaced: ${rig.events}") },
            { assertTrue(rig.events.any { it is MeshDisplacement.OrderingHoldOverflowed }, "rig: the hold filled up: ${rig.events}") },
            { assertEquals(emptyList(), rig.leftAt, "nobody is let go, by either end") },
            { assertNull(numbers.getValue(rig.a.selfId).firstOutOfPlace(), "a's frames: all, in order") },
            { assertNull(numbers.getValue(rig.c.selfId).firstOutOfPlace(), "c's frames: all, in order") },
        )
        rig.close()
    }

    /** A far end that waits for a full hold hears that the app goes on, but not of an app that has stopped. */
    @Test
    fun anAppThatStopsIsFoundOutWithTheHoldFull(): TestResult = test {
        val rig = flood(frameBytes = 100)
        val app = rig.appTakesOneEvery(50.milliseconds)
        advanceTimeBy(5.seconds)
        runCurrent()
        rig.replaceLinkOfA()
        advanceTimeBy(20.seconds)
        runCurrent()
        val full = rig.events.any { it is MeshDisplacement.OrderingHoldOverflowed }
        val kept = rig.leftAt.toList()
        app.cancel()
        val stopped = currentTime
        advanceTimeBy(60.seconds)
        runCurrent()
        assertAll(
            { assertTrue(full, "rig: the hold is full when the app stops: ${rig.events}") },
            { assertEquals(emptyList(), kept, "rig: everybody is still there when the app stops") },
            {
                val left = assertNotNull(rig.leftAt.firstOrNull { it.first == "a" }, "a never found out: ${rig.leftAt}").second - stopped
                // The far end may still hear once, up to a third of the bound after the app took its last frame.
                assertTrue(left in 6_000..13_600, "a cut the link $left ms after the app stopped")
            },
        )
        rig.close()
    }

    /**
     * Two peers that send all the time to a hub whose app is slow. The peers' links are never idle, and everything
     * the hub's app gets has a number.
     */
    private class Flood(
        private val scope: TestScope,
        private val frameBytes: Int,
        val hub: Mesh,
        val a: Mesh,
        val c: Mesh,
        val events: List<MeshEvent>,
    ) {
        class Got(val sender: PeerId?, val number: Int)

        val got = mutableListOf<Got>()

        /** Who found itself alone, or was let go by the hub, and when. */
        val leftAt = mutableListOf<Pair<String, Long>>()

        init {
            listOf(a, c).forEach { far ->
                scope.join(hub, far)
                scope.backgroundScope.launch { far.peers.collect { if (it.size == 1) leftAt += far.selfId.value to scope.currentTime } }
                scope.backgroundScope.launch { flood(far) }
            }
            scope.backgroundScope.launch { hub.peers.collect { if (it.size < 3) leftAt += "hub" to scope.currentTime } }
        }

        private suspend fun flood(far: Mesh) {
            var n = 0
            while (far.peers.value.size > 1) {
                far.broadcast(ByteArray(frameBytes).also { it[0] = n.toByte(); it[1] = (n shr 8).toByte() })
                n++
            }
        }

        fun appTakesOneEvery(pause: Duration) = scope.backgroundScope.launch {
            hub.incoming.collect {
                got += Got(it.sender, it.number())
                delay(pause)
            }
        }

        private fun Swatch.number(): Int = toByteArray().let { (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) }

        fun replaceLinkOfA() = scope.join(hub, a)

        suspend fun close() = listOf(a, c, hub).forEach { it.close() }
    }

    private suspend fun TestScope.flood(frameBytes: Int, limits: MeshLimits = MeshLimits()): Flood {
        val events = mutableListOf<MeshEvent>()
        // The seed of a draws nonces with which its second link replaces its first.
        return Flood(this, frameBytes, mesh("hub", Random(1), limits = limits) { events += it }, mesh("a", Random(7), limits = limits), mesh("c", Random(3), limits = limits), events)
    }

    /** Refuses every write once it is [broken], and still hands over what had arrived. */
    private class Breakable(private val inner: Connection) : Connection by inner {
        var broken = false
        override suspend fun send(frame: ByteArray) = if (broken) throw IllegalStateException("reset") else inner.send(frame)
    }
}

/** The first frame that is not the next one, or null. */
private fun List<Int>.firstOutOfPlace(): String? =
    withIndex().firstOrNull { (at, number) -> number != at }?.let { (at, number) -> "frame $number came where $at was due" }

private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)

private suspend fun TestScope.mesh(
    id: String,
    random: Random,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    limits: MeshLimits = MeshLimits(),
    onEvent: (MeshEvent) -> Unit = {},
): Mesh = testMesh(id, random, policy = policy, limits = limits, onEvent = onEvent)

/** One new link between [one] and [other], opened. */
private fun TestScope.join(one: Mesh, other: Mesh) = connectionPair().let { (mine, theirs) -> join(one, mine, other, theirs) }

private fun TestScope.join(one: Mesh, mine: Connection, other: Mesh, theirs: Connection) {
    backgroundScope.launch { one.addLink(mine) }
    backgroundScope.launch { other.addLink(theirs) }
    runCurrent()
}
