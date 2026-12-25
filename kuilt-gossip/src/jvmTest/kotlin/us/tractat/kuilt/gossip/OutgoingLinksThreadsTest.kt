package us.tractat.kuilt.gossip

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A lane opens and ends thousands of times here, with several threads adding to it as it does. */
class OutgoingLinksThreadsTest {
    private val peers = listOf("a", "b").map(::PeerId)

    @Test
    fun everyFrameGoesOnceAndInOrder() {
        repeat(ROUNDS) { round ->
            val pool = Executors.newFixedThreadPool(SENDERS + 2).asCoroutineDispatcher()
            pool.use {
                RealThreadTestScope(pool).use { scope ->
                    val sent = peers.associateWith { ConcurrentLinkedQueue<Pair<Int, Int>>() }
                    val sending = ConcurrentHashMap(peers.associateWith { AtomicInteger() })
                    val overlaps = AtomicInteger()
                    val links = OutgoingLinks(maxFrames = Int.MAX_VALUE) { peer, bytes ->
                        if (sending.getValue(peer).incrementAndGet() > 1) overlaps.incrementAndGet()
                        if (Random.nextInt(4) == 0) yield()
                        sent.getValue(peer) += bytes[0].toInt() to bytes[1].toInt()
                        sending.getValue(peer).decrementAndGet()
                    }
                    links.open(scope)
                    val missedByABarrier = AtomicInteger()
                    runBlocking {
                        withTimeout(TEST_WEDGE_BACKSTOP) {
                            (0 until SENDERS).map { sender ->
                                scope.async {
                                    for (i in 0 until FRAMES) {
                                        peers.forEach { links.offer(it, byteArrayOf(sender.toByte(), i.toByte())) }
                                        if (i % 10 == 0) {
                                            links.awaitSent(peers[0])
                                            if ((sender to i) !in sent.getValue(peers[0])) missedByABarrier.incrementAndGet()
                                        }
                                    }
                                }
                            }.awaitAll()
                            assertTrue(links.awaitAllSent())
                        }
                    }
                    assertAll(
                        { assertEquals(0, overlaps.get(), "one send at a time to each neighbour, round $round") },
                        { assertEquals(0, missedByABarrier.get(), "a barrier waits for what was offered before it, round $round") },
                        {
                            for ((peer, frames) in sent) {
                                val bySender = frames.groupBy({ it.first }, { it.second })
                                for (sender in 0 until SENDERS) {
                                    assertEquals((0 until FRAMES).toList(), bySender[sender], "$peer from $sender, round $round")
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    private companion object {
        const val ROUNDS = 40
        const val SENDERS = 4
        const val FRAMES = 100
    }
}
