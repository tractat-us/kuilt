@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024

/** What [Seam.arrivedFrom] says on a link of two and in a mesh (#3620). */
class ArrivedFromTest {
    private val a = PeerId("a")
    private val b = PeerId("b")

    @Test
    fun aLinkCountsAFrameThatIsNotAllHereYet() = halfAFrame { left, right -> links(left, right) }

    @Test
    fun aMeshCountsAFrameThatIsNotAllHereYet() = halfAFrame { left, right -> meshes(left, right) }

    /** 1 MiB at 100 KiB/s. The end that sends it hears nothing but reports. */
    private fun halfAFrame(ends: suspend TestScope.(Connection, Connection) -> Pair<Seam, Seam>): TestResult = test {
        val (left, right) = slowLink(100 * KIB)
        val (near, far) = ends(left, right)
        val whole = mutableListOf<Int>()
        backgroundScope.launch { far.incoming.collect { whole += it.payloadSize } }
        delay(1.seconds)
        val before = checkNotNull(far.arrivedFrom(a))
        val back = near.arrivedFrom(b)
        backgroundScope.launch { near.sendTo(b, ByteArray(1024 * KIB)) }
        delay(5.seconds)
        val half = checkNotNull(far.arrivedFrom(a)) - before
        val wholeByThen = whole.toList()
        delay(10.seconds)
        val all = checkNotNull(far.arrivedFrom(a)) - before
        assertAll(
            { assertEquals(emptyList(), wholeByThen, "rig: the frame is still on its way") },
            { assertTrue(half in 300L * KIB..500L * KIB, "about half of it has come, was $half") },
            { assertEquals(listOf(1024 * KIB), whole) },
            { assertTrue(all in 1024L * KIB..1025L * KIB, "the frame and its framing, was $all") },
            { assertNotNull(back) },
            { assertEquals(back, near.arrivedFrom(b), "reports do not count") },
            { assertEquals(listOf(null, null), listOf(near.arrivedFrom(a), near.arrivedFrom(PeerId("c"))), "itself, and nobody") },
        )
    }

    @Test
    fun aLinkThatIsNotPacedCannotTell() = test {
        val (left, right) = steppedConnectionPair(256 * KIB)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val near = async { handshaking(left, a, dispatcher) }
        val far = async { handshaking(right, b, dispatcher) }
        near.await().sendTo(b, byteArrayOf(1))
        delay(1.seconds)
        assertEquals(null, far.await().arrivedFrom(a))
    }

    /** The peer dials again, and the new link takes the place of the old one. */
    @Test
    fun aMeshGoesOnCountingWhenALinkReplacesAnother() = test {
        val (left, right) = steppedConnectionPair(256 * KIB)
        val (near, far) = meshes(left, right)
        backgroundScope.launch { far.incoming.collect { } }
        val counts = mutableListOf<Long?>()
        backgroundScope.launch {
            while (true) {
                counts += far.arrivedFrom(a)
                delay(100.milliseconds)
            }
        }
        near.sendTo(b, ByteArray(100 * KIB))
        delay(1.seconds)
        repeat(2) {
            val (nextLeft, nextRight) = steppedConnectionPair(256 * KIB)
            backgroundScope.launch { near.addLink(nextLeft) }
            backgroundScope.launch { far.addLink(nextRight) }
            delay(3.seconds)
            near.sendTo(b, ByteArray(10 * KIB))
            delay(1.seconds)
        }
        assertAll(
            { assertEquals(setOf(a, b), far.peers.value) },
            { assertTrue(counts.none { it == null }, "it can tell all along: $counts") },
            { assertEquals(counts.filterNotNull().sorted(), counts.filterNotNull(), "it does not go down") },
            { assertTrue(checkNotNull(counts.last()) >= 120L * KIB, "all three frames are in it, was ${counts.last()}") },
        )
    }

    /** A hub outlives its peers. One that left and came back may start again. */
    @Test
    fun aMeshCannotTellOfAPeerThatHasLeft() = test {
        val (left, right) = steppedConnectionPair(256 * KIB)
        val (near, far) = meshes(left, right)
        near.sendTo(b, ByteArray(100 * KIB))
        delay(1.seconds)
        val there = far.arrivedFrom(a)
        near.close()
        delay(1.seconds)
        val away = far.arrivedFrom(a)
        val (nextLeft, nextRight) = steppedConnectionPair(256 * KIB)
        val again = async { testMesh("a", connections = listOf(nextLeft)) }
        far.addLink(nextRight)
        again.await().sendTo(b, ByteArray(10 * KIB))
        delay(1.seconds)
        val back = far.arrivedFrom(a)
        assertAll(
            { assertTrue(checkNotNull(there) >= 100L * KIB, "was $there") },
            { assertEquals(null, away) },
            { assertTrue(checkNotNull(back) in 10L * KIB..11L * KIB, "was $back") },
        )
    }

    // ── how it is done ────────────────────────────────────────────────────────

    private suspend fun TestScope.links(left: Connection, right: Connection): Pair<Seam, Seam> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val near = async { greeted(left, a, dispatcher, emptySet()) }
        val far = async { greeted(right, b, dispatcher, emptySet()) }
        return near.await() to far.await()
    }

    private suspend fun TestScope.meshes(left: Connection, right: Connection): Pair<Mesh, Mesh> {
        val near = async { testMesh("a", connections = listOf(left)) }
        val far = async { testMesh("b", connections = listOf(right)) }
        return near.await() to far.await()
    }

    private suspend fun TestScope.slowLink(bytesPerSecond: Int): Pair<Connection, Connection> {
        val (left, nearLeft) = steppedConnectionPair(256 * KIB)
        val (nearRight, right) = steppedConnectionPair(256 * KIB)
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

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
