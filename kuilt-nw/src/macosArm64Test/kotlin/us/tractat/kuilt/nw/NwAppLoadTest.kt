@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets on loopback, and which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
 * Two devices over real sockets, and on one of them the app computes on every core (#4978). The other is not busy: all of it runs on a queue that keeps time.
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class NwAppLoadTest {
    @Test
    fun bothEndsReportWhileTheAppComputes() = betweenTwo { busy, idle, scope ->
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

    /** The idle device reports in time. The busy one has to read that, or its own clock lets go a peer that did nothing wrong. */
    @Test
    fun aPeerThatReportsIsKeptWhileTheAppNeverYields() = betweenTwo { busy, idle, _ ->
        busy.broadcast(ByteArray(1))
        whileAppIsBusy(BusyWork.NEVER_YIELDS) { delay(LOAD) }
        delay(IN_TIME)
        println("KEEPING-TIME nw kept busy=${busy.peers.value} idle=${idle.peers.value}")
        assertAll(
            { assertTrue(idle.selfId in busy.peers.value, "the busy end has let the other go") },
            { assertTrue(busy.selfId in idle.peers.value, "the idle end has let the other go") },
        )
    }

    private val elsewhere = Dispatchers.Default.keepingTime()

    /** Both apps read what comes. */
    private fun betweenTwo(test: suspend (busy: Seam, idle: Seam, scope: RealThreadTestScope) -> Unit): Unit = runBlocking {
        val rendezvous = NwLoopbackRendezvous()
        val apis = listOf(false, true).map { dial -> RealNwApi(NwPsk.derive("room", SERVICE_TYPE), NwLoopbackConfig(dial, rendezvous)) }
        val (first, second) = apis.map { NwLoom(it, serviceType = SERVICE_TYPE, stallBound = STALL_BOUND) }
        try {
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
        } finally {
            apis.forEach {
                it.stopListening()
                it.stopBrowsing()
                it.cancelPathMonitor()
            }
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        val STALL_BOUND = 1.seconds
        val LOAD = 2.seconds
        val IN_TIME = 500.milliseconds
    }
}
