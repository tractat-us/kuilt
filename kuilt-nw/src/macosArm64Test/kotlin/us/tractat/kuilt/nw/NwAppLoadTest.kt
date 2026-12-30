@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets on loopback, and which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Two devices, and on one of them the app computes on every core (#4978). The other is not busy: all of it runs on a queue that keeps time.
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class NwAppLoadTest {
    @Test
    fun bothEndsReportWhileTheAppComputes() = overSockets { busy, idle, scope ->
        val took = List(2) { CompletableDeferred<Pair<FlushOutcome, Duration>>() }
        val plain = CompletableDeferred<Unit>()
        var ended = emptyList<Pair<FlushOutcome, Duration>?>()
        var plainEnded = false
        whileAppIsBusy(BusyWork.YIELDS) {
            scope.launch { delay(100.milliseconds); plain.complete(Unit) }
            listOf(busy to Dispatchers.Default, idle to elsewhere).zip(took) { (from, on), end ->
                scope.launch(on) {
                    var outcome: FlushOutcome = FlushOutcome.Unsupported
                    val time = measureTime {
                        from.broadcast(ByteArray(1))
                        outcome = from.flush(LOAD)
                    }
                    end.complete(outcome to time)
                }
            }
            ended = withTimeoutOrNull(IN_TIME) { took.map { it.await() } }.orEmpty()
            plainEnded = plain.isCompleted
            delay(IN_TIME)
        }
        println("KEEPING-TIME nw plainEnded=$plainEnded fromBusy=${took[0].takeIf { it.isCompleted }?.await()} fromIdle=${took[1].takeIf { it.isCompleted }?.await()}")
        assertAll(
            { assertTrue(!plainEnded, "a plain delay ended in time, so the app did not keep every core busy") },
            { assertEquals(List(2) { FlushOutcome.Drained }, ended.map { it?.first }, "both flushes within $IN_TIME") },
        )
    }

    /**
     * The binding says that the connection has closed. If that were heard late, the link's clock would have to end it, some seconds later, and what the peer
     * sends once it is back would wait as long. On a fake radio, since the system tells of such an end at once only if something was still under way.
     */
    @Test
    fun aPeerThatHangsUpIsGoneWhileTheAppComputes() = betweenTwo(FakeNwRadio().let { radio -> listOf("busy", "idle").map { FakeNwApi(radio, it, serviceName = it) } }) { busy, idle, scope ->
        val plain = CompletableDeferred<Unit>()
        var left: Duration? = null
        var plainEnded = false
        whileAppIsBusy(BusyWork.YIELDS) {
            scope.launch { delay(100.milliseconds); plain.complete(Unit) }
            scope.launch(elsewhere) { idle.close() }
            val time = measureTime { withTimeoutOrNull(LOAD) { busy.peers.first { it.size == 1 } } ?: return@whileAppIsBusy }
            left = time
            plainEnded = plain.isCompleted
        }
        println("KEEPING-TIME nw plainEnded=$plainEnded left=$left")
        assertAll(
            { assertTrue(!plainEnded, "a plain delay ended in time, so the app did not keep every core busy") },
            { assertTrue(left.let { it != null && it < IN_TIME }, "the peer left after $left, and not within $IN_TIME") },
        )
    }

    private val elsewhere = Dispatchers.Default.keepingTime()

    private fun overSockets(test: suspend (busy: Seam, idle: Seam, scope: RealThreadTestScope) -> Unit) {
        val rendezvous = NwLoopbackRendezvous()
        val apis = listOf(false, true).map { dial -> RealNwApi(NwPsk.derive("room", SERVICE_TYPE), NwLoopbackConfig(dial, rendezvous)) }
        try {
            betweenTwo(apis, test)
        } finally {
            runBlocking {
                apis.forEach {
                    it.stopListening()
                    it.stopBrowsing()
                    it.cancelPathMonitor()
                }
            }
        }
    }

    /** Both apps read what comes. */
    private fun betweenTwo(apis: List<NwApi>, test: suspend (busy: Seam, idle: Seam, scope: RealThreadTestScope) -> Unit): Unit = runBlocking {
        val (first, second) = apis.map { NwLoom(it, serviceType = SERVICE_TYPE, stallBound = STALL_BOUND) }
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val hosting = async(Dispatchers.Default) { first.host(Pattern("host")) }
            val idle = async(elsewhere) { second.join(InMemoryTag(sessionName = "host", peerKey = "idle")) }.await()
            val busy = hosting.await()
            scope.launch { busy.incoming.collect { } }
            scope.launch(elsewhere) { idle.incoming.collect { } }
            test(busy, idle, scope)
            idle.close()
            busy.close()
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        val STALL_BOUND = 1.seconds
        val LOAD = 2.seconds
        val IN_TIME = 500.milliseconds
    }
}
