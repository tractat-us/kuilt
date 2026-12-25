package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, whose buffers fill in real time
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * One peer that stops reading must not hold up a broadcast to the others, and the seam must give up on it
 * (#4368).
 *
 * Three `NwLoom`s over [SocketNwApi] on loopback. A broadcasts and B reads. C reads [C_READS] frames and then
 * stops collecting `incoming`, so C's seam stops pulling from its binding and the binding stops reading its
 * socket. From A, C is then a peer whose connection is open and whose window is shut, which is what a
 * suspended phone looks like until iOS reclaims its socket.
 *
 * Before the per-link queue and the stall timer it failed four of its five assertions after 30 s, and the rig
 * check held (measured on `main` at f4deff3028, a 16-core Mac).
 *
 * What it asks of a fix: A's broadcasts and B's frames are not held up for long, **and A drops C from `peers`,
 * and C hears its link to A close once it reads again.** C cannot hear it before: a socket says that the other
 * end has gone only to whoever reads it. The last two are what tell a fix from sending to every peer at once with
 * no limit, which would pass the first two. It does not care whether a full queue or a stall timer gives up on
 * C. [WITHIN] has to exceed the fix's stall bound, plus the time to send [FRAMES] × [FRAME_BYTES] (32 MiB).
 *
 * The rig's own check is that C read exactly [C_READS] frames before it stopped, so the mesh reached C and C's
 * stop is ours. Nothing in it depends on throughput or on a queue limit. That the stall bit A is the eviction
 * assertion's to show, since only a stall makes A drop C.
 */
class StalledReaderBroadcastTest {
    private val looms = SocketLooms()

    @AfterTest
    fun nothingIsLeftBehind(): Unit = looms.close()

    @Test
    fun aPeerThatStopsReadingDoesNotHoldUpTheRest() = runBlocking {
        withContext(Dispatchers.Default) {
            val network = InMemoryNetwork()
            val (a, b, c) = List(3) { looms.loom(network, seed = it) }
                .map { loom -> async { loom.host(Pattern("stall")) } }
                .awaitAll()
            listOf(a, b, c).forEach { seam ->
                withTimeoutOrNull(WITHIN) { seam.peers.first { it.size == 3 } } ?: fail("the mesh of three never formed")
            }

            var cRead = 0
            val cStops = async { c.incoming.take(C_READS).collect { cRead++ } } // and then C reads no more, for now
            val atB = async { withTimeoutOrNull(WITHIN) { b.incoming.take(FRAMES).collect {} } != null }
            val aDropsC = async { withTimeoutOrNull(WITHIN) { a.peers.first { c.selfId !in it } } != null }
            val cHearsTheClose = async { withTimeoutOrNull(WITHIN * 2) { c.peers.first { a.selfId !in it } } != null }
            val sent = withTimeoutOrNull(WITHIN) { repeat(FRAMES) { a.broadcast(ByteArray(FRAME_BYTES)) } } != null
            cStops.await()
            val bGotEverything = atB.await()
            val cDropped = aDropsC.await()
            val cResumes = launch { c.incoming.collect {} }
            val closeHeard = cHearsTheClose.await()

            assertAll(
                { assertEquals(C_READS, cRead, "C should have read $C_READS frames before it stopped: the rig never reached C") },
                { assertTrue(sent, "A's broadcasts were held up by C for longer than $WITHIN") },
                { assertTrue(bGotEverything, "B did not get all $FRAMES frames within $WITHIN") },
                { assertTrue(cDropped, "A never gave up on C within $WITHIN") },
                { assertTrue(closeHeard, "C read again and never heard its link to A close, within $WITHIN") },
            )
            cResumes.cancel()
            listOf(a, b, c).forEach { it.close() }
        }
    }

    private companion object {
        const val FRAME_BYTES = 16 * 1024
        const val FRAMES = 2_048
        const val C_READS = 64
        val WITHIN = 30.seconds
    }
}
