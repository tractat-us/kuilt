package us.tractat.kuilt.gossip

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The parts of [RelayPolicy.NewestPerAuthor] that only real threads can break. A broadcast, the inbound
 * loop and the worker share the counters and the queues, and on one thread no two of them ever meet.
 */
class NewestPerAuthorRelayThreadsTest {
    private val self = PeerId("self")
    private val links = listOf("a", "b", "c").map(::PeerId)

    /** Three links and three broadcasters race to be first with the same entries. */
    @Test
    fun anEntryIsNewToOnlyOneOfSeveralThreads() {
        repeat(ROUNDS) { round ->
            onThreads { scope ->
                val base = CountedSends(FakeSeam(self, links.toSet() + self, policy = DeliveryPolicy(capacity = 1024)))
                val checks = AtomicInteger()
                val overlaps = AtomicInteger()
                val seam = GossipSeam(
                    base = base,
                    random = Random(round),
                    clock = { Instant.fromEpochMilliseconds(0) },
                    jitter = Duration.ZERO..Duration.ZERO,
                    policy = DeliveryPolicy(capacity = 1024),
                    relay = RelayPolicy.NewestPerAuthor(
                        read = ::read,
                        verify = {
                            if (checks.incrementAndGet() > 1) overlaps.incrementAndGet()
                            yield()
                            checks.decrementAndGet()
                            true
                        },
                    ),
                )
                val delivered = ConcurrentLinkedQueue<String>()
                seam.start(scope)
                scope.launch { seam.incoming.collect { delivered += it.toByteArray().decodeToString() } }
                while (seam.activePeers.value.size < links.size) delay(1.milliseconds)

                val arriving = links.map { link ->
                    scope.launch {
                        for (counter in 1..ENTRIES) {
                            for (author in listOf("own", "far")) base.fake.deliver(link, onTheWire("$author:$counter"))
                        }
                    }
                }
                val broadcasting = links.map {
                    scope.launch { for (counter in 1..ENTRIES) seam.broadcast("own:$counter".encodeToByteArray()) }
                }
                (arriving + broadcasting).joinAll()
                while ("far:$ENTRIES" !in delivered) delay(1.milliseconds)

                assertAll(
                    { assertEquals(0, overlaps.get(), "one check at a time") },
                    {
                        val byAuthor = delivered.groupBy({ it.substringBefore(':') }, { it.substringAfter(':').toLong() })
                        for ((author, counters) in byAuthor) {
                            assertEquals(counters.distinct().sorted(), counters, "$author delivered in rising order, round $round")
                        }
                    },
                    {
                        val twice = base.sent.groupingBy { it }.eachCount().filterValues { it > 1 }
                        assertTrue(twice.isEmpty(), "sent twice to one neighbour, round $round: $twice")
                    },
                )
            }
        }
    }

    /** Each frame arrives as the worker, having found nothing waiting, is about to fall asleep. */
    @Test
    fun aFrameThatArrivesAsTheWorkerFallsAsleepWakesIt() =
        onThreads { scope ->
            val relay = NewestPerAuthorRelay(RelayPolicy.NewestPerAuthor(read = ::read, verify = { true }), tick = 1.seconds)
            val accepted = Channel<Long>(Channel.UNLIMITED)
            scope.launch { relay.run { accepted.send(it.entry.counter) } }
            for (counter in 1L..WAKES) {
                relay.offer(Swatch(onTheWire("far:$counter"), links[0], counter), linked = links.toSet())
                assertEquals(counter, accepted.receive())
            }
        }

    /** What was sent, and to whom. [FakeSeam] records in a plain list, which several threads would break. */
    private class CountedSends(val fake: FakeSeam) : Seam by fake {
        val sent = ConcurrentLinkedQueue<Pair<PeerId, String>>()

        override suspend fun sendTo(
            peer: PeerId,
            payload: ByteArray,
        ) {
            GossipFrame.tryDecode(Swatch(payload))?.let { sent += peer to it.payload.decodeToString() }
        }
    }

    private fun onThreads(body: suspend (RealThreadTestScope) -> Unit) {
        val pool = Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher()
        pool.use {
            RealThreadTestScope(pool).use { scope ->
                runBlocking {
                    withTimeout(TEST_WEDGE_BACKSTOP) { body(scope) }
                    scope.job.cancel()
                    scope.job.join()
                }
            }
        }
    }

    private fun onTheWire(entry: String): ByteArray = GossipFrame.origin(links[0], 1, 16, entry.encodeToByteArray()).encode()

    private fun read(payload: ByteArray): RelayEntry {
        val (author, counter) = payload.decodeToString().split(':')
        return RelayEntry(RelayAuthor(author.encodeToByteArray()), counter.toLong())
    }

    private companion object {
        const val THREADS = 8
        const val ROUNDS = 40
        const val ENTRIES = 60
        const val WAKES = 50_000L
    }
}
