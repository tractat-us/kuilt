package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, whose buffers fill in real time
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * One peer that stops reading must not hold up a broadcast to the others (#4368).
 *
 * Three `NwLoom`s over [SocketNwApi] on loopback. A broadcasts, B reads, and C never collects `incoming`, so
 * C's binding stops reading its socket: from A, C is a peer whose connection is open and whose window is
 * shut, which is what a suspended phone looks like until iOS reclaims its socket.
 *
 * **Red by design until #4368's fix lands, so `@Ignore`d.** Measured on `main` (f4deff3028, a 16-core Mac):
 * A's 560th broadcast of 16 KiB never returns, because `NwSeam.broadcast` sends to one peer after another
 * and `SocketNwApi.send` waits for the OS to take the bytes. B then gets nothing more, and nothing ever
 * closes C's link. Run without the `@Ignore` there, it fails the first two of its three assertions after
 * 32 s, and the third, the rig's own, holds. Remove the `@Ignore` in the PR that fixes it: this is that PR's
 * positive control.
 *
 * It says nothing about *how* the fix gives up on C (a full queue, a stall timer, either closing the link),
 * only that it does, within [WITHIN]. Its rig fires only if C really fell behind: [FRAMES] × [FRAME_BYTES]
 * is 32 MiB, against about 9 MiB that C's seam and both kernels absorbed before A hung, and the last
 * assertion checks that C did not read them all.
 */
class StalledReaderBroadcastTest {
    private val looms = SocketLooms()

    @AfterTest
    fun nothingIsLeftBehind(): Unit = looms.close()

    @Ignore // #4368: red on main, see the KDoc
    @Test
    fun aPeerThatStopsReadingDoesNotHoldUpTheRest() = runBlocking {
        withContext(Dispatchers.Default) {
            val network = InMemoryNetwork()
            val (a, b, c) = List(3) { looms.loom(network, seed = it) }
                .map { loom -> async { loom.host(Pattern("stall")) } }
                .awaitAll()
            listOf(a, b, c).forEach { seam -> seam.peers.first { it.size == 3 } }

            val atB = async { withTimeoutOrNull(WITHIN) { b.incoming.take(FRAMES).collect {} } != null }
            // C never collects: its app has stopped reading.
            val sent = withTimeoutOrNull(WITHIN) { repeat(FRAMES) { a.broadcast(ByteArray(FRAME_BYTES)) } } != null
            val bGotEverything = atB.await()
            var cRead = 0
            withTimeoutOrNull(2.seconds) { c.incoming.collect { cRead++ } }

            assertAll(
                { assertTrue(sent, "A's broadcasts were held up by C for longer than $WITHIN") },
                { assertTrue(bGotEverything, "B did not get all $FRAMES frames within $WITHIN") },
                { assertTrue(cRead < FRAMES, "C read every frame, so it never stalled and this proved nothing") },
            )
            listOf(a, b, c).forEach { it.close() }
        }
    }

    private companion object {
        const val FRAME_BYTES = 16 * 1024
        const val FRAMES = 2_048
        val WITHIN = 30.seconds
    }
}
