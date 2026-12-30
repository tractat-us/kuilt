@file:OptIn(CoreInternalApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets on loopback, and which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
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
     * sends once it is back would wait as long.
     *
     * The word comes from a thread of ordinary priority, as Network.framework's does for a connection that was started on one. What such a thread wakes on
     * the app's dispatcher gets no turn. On a fake radio, since the system tells of an end at once only if something was still under way.
     */
    @Test
    fun aClosedConnectionIsHeardWhileTheAppComputes() {
        val radio = FakeNwRadio()
        val binding = FakeNwApi(radio, "busy", serviceName = "busy")
        val ordinary = newSingleThreadContext("a thread of ordinary priority")
        try {
            betweenTwo(listOf(binding, FakeNwApi(radio, "idle", serviceName = "idle"))) { busy, _, scope ->
                val plain = CompletableDeferred<Unit>()
                val left = CompletableDeferred<Duration>()
                var took: Duration? = null
                var plainEnded = false
                whileAppIsBusy(BusyWork.YIELDS) {
                    scope.launch { delay(100.milliseconds); plain.complete(Unit) }
                    val began = TimeSource.Monotonic.markNow()
                    scope.launch(elsewhere) { busy.peers.first { it.size == 1 }; left.complete(began.elapsedNow()) }
                    scope.launch(ordinary) {
                        binding.connectionStates.value.keys.forEach {
                            binding.markConnectionClosed(it, reason = null)
                            binding.emitConnectionClosed(NwConnectionClosed(it, reason = null))
                        }
                    }
                    took = withTimeoutOrNull(IN_TIME) { left.await() }
                    plainEnded = plain.isCompleted
                    delay(IN_TIME)
                }
                println("KEEPING-TIME nw plainEnded=$plainEnded left=$took")
                assertAll(
                    { assertTrue(!plainEnded, "a plain delay ended in time, so the app did not keep every core busy") },
                    { assertNotNull(took, "the peer was still there after $IN_TIME") },
                )
            }
        } finally {
            ordinary.close()
        }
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
