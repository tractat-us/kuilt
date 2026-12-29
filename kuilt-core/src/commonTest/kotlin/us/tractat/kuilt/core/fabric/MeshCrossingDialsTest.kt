@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark

/**
 * Two peers dial each other at about the same moment, over links that take their time, and each sends without a pause. Whatever the times and the
 * draw are, each gets what the other sent, in that order (#4572).
 */
class MeshCrossingDialsTest {
    @Test
    fun framesStayInOrderWhenFirstLinksCross(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { checkMeetings(firstLinks = true) }

    @Test
    fun framesStayInOrderWhenRedialsCross(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { checkMeetings(firstLinks = false) }

    private suspend fun TestScope.checkMeetings(firstLinks: Boolean) {
        val runs = List(MEETINGS) { seed -> seed to meeting(Random(seed), firstLinks) }
        assertAll(
            *runs.map { (seed, heard) -> { assertEquals(List(2) { (0 until FRAMES).toList() }, heard, "seed $seed") } }.toTypedArray(),
        )
    }

    /** What each of the two heard. */
    private suspend fun TestScope.meeting(random: Random, firstLinks: Boolean): List<List<Int>> = coroutineScope {
        val meshes = listOf(testMesh("a", random), testMesh("b", random))
        val (a, b) = meshes
        val heard = meshes.map { mutableListOf<Int>() }
        val readers = meshes.zip(heard).map { (mesh, got) ->
            launch(start = CoroutineStart.UNDISPATCHED) { mesh.incoming.collect { got += it.toByteArray().single().toInt() } }
        }
        suspend fun dial(from: Mesh, to: Mesh) {
            val (mine, theirs) = connectionPair()
            launch { to.addLink(TakesTime(theirs, Random(random.nextInt()), testScheduler.timeSource.markNow())) }
            from.addLink(TakesTime(mine, Random(random.nextInt()), testScheduler.timeSource.markNow()), redialOf = to.selfId.takeIf { !firstLinks })
        }
        if (!firstLinks) dial(a, b)
        val senders = meshes.zip(meshes.reversed()).map { (from, to) ->
            launch {
                from.peers.first { to.selfId in it }
                repeat(FRAMES) {
                    from.sendTo(to.selfId, byteArrayOf(it.toByte()))
                    delay(5.milliseconds)
                }
            }
        }
        if (!firstLinks) delay(50.milliseconds)
        val dials = listOf(launch { dial(a, b) }, launch {
            delay(random.nextInt(0, 200).milliseconds)
            dial(b, a)
        })
        (senders + dials).joinAll()
        while (heard.any { it.size < FRAMES }) delay(10.milliseconds)
        meshes.forEach { it.close() }
        readers.forEach { it.cancelAndJoin() }
        heard
    }

    /** One direction of a link, with a time of its own. One frame in twenty has to be sent again, and those behind it wait for it. */
    private class TakesTime(private val base: Connection, private val random: Random, private val start: TimeMark) : Connection by base {
        private val oneWay = random.nextInt(5, 100).milliseconds

        override val incoming: Flow<ByteArray> = channelFlow {
            val onItsWay = Channel<Pair<Duration, ByteArray>>(Channel.UNLIMITED)
            launch {
                base.incoming.collect { onItsWay.send(start.elapsedNow() + oneWay + again() to it) }
                onItsWay.close()
            }
            for ((due, frame) in onItsWay) {
                delay(due - start.elapsedNow())
                send(frame)
            }
        }

        private fun again(): Duration = if (random.nextInt(20) == 0) 200.milliseconds else Duration.ZERO
    }

    private companion object {
        const val MEETINGS = 200
        const val FRAMES = 60
    }
}
