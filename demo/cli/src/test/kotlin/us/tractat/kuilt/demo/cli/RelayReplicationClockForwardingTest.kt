package us.tractat.kuilt.demo.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the relay is a REAL Netty WebSocket hub — real sockets need a real dispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.demo.PatchworkSession
import us.tractat.kuilt.demo.RelaySpokeLoom
import us.tractat.kuilt.demo.StitchClock
import us.tractat.kuilt.demo.relay.PatchworkRelay
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.websocket.WebSocketAdvertisement
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [PatchworkRelay.start] hands its replicator the clock and random it was given, never
 * `MonotonicMillis.System` or `Random.Default` (#3623).
 *
 * Real IO, so real time, as in [RelayConvergenceIntegrationTest]: the clock counts reads of the
 * real monotonic source. One spoke joins so the relay's replicator has a peer to draw.
 */
class RelayReplicationClockForwardingTest {

    private class CountingClock : MonotonicMillis {
        private val count = AtomicInteger(0)
        val reads: Int get() = count.get()

        override fun now(): Long {
            count.incrementAndGet()
            return MonotonicMillis.System.now()
        }
    }

    private class CountingRandom : Random() {
        private val inner = Random(seed = 0)
        private val count = AtomicInteger(0)
        val draws: Int get() = count.get()

        override fun nextBits(bitCount: Int): Int {
            count.incrementAndGet()
            return inner.nextBits(bitCount)
        }
    }

    @Test
    fun theRelaysReplicatorReadsTheInjectedClockAndRandom() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val httpClient = HttpClient(CIO) { install(WebSockets) }
        val clock = CountingClock()
        val random = CountingRandom()
        val relay = PatchworkRelay.start(scope, port = 0, clock = clock, random = random)
        try {
            val spoke = PatchworkSession(
                loom = RelaySpokeLoom(httpClient, scope, peerName = "alice"),
                stitcher = ReplicaId("alice"),
                scope = scope,
                clock = StitchClock { System.currentTimeMillis() },
            )
            spoke.join(
                WebSocketAdvertisement(
                    url = "ws://127.0.0.1:${relay.port}${PatchworkRelay.DEFAULT_PATH}",
                    serverPeerId = PeerId("patchwork-relay"),
                    sessionName = "forwarding",
                ),
            )

            awaitCondition("the relay's replicator reads the injected clock") { clock.reads > 0 }
            awaitCondition("the relay's replicator draws from the injected random") { random.draws > 0 }
        } finally {
            relay.close()
            httpClient.close()
            scope.cancel()
        }
    }

    private suspend fun awaitCondition(
        what: String,
        timeout: Duration = 15.seconds,
        condition: () -> Boolean,
    ) {
        val started = TimeSource.Monotonic.markNow()
        while (!condition()) {
            check(started.elapsedNow() < timeout) { "timed out after $timeout awaiting: $what" }
            delay(50)
        }
    }
}
