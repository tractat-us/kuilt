package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [ExpandedPointCache] on real threads. `expand` never suspends, so no test dispatcher can interleave
 * two calls, and a cache with no lock would pass every common test. Only threads that really run at
 * once can tear its map.
 *
 * [THREADS] threads ask for [KEYS] keys through a cache of [CAPACITY], so nearly every call evicts.
 * A torn map shows as a thrown exception, a wrong point for a key, or a size past the bound.
 */
class ExpandedPointCacheThreadSafetyTest {
    @Test
    fun concurrentCallersKeepTheBoundAndTheAnswers() {
        val keys = List(KEYS) { n -> ByteArray(COMPRESSED_POINT_SIZE) { i -> if (i == 0) 0x02 else (n * 7 + i).toByte() } }
        val cache = ExpandedPointCache(CAPACITY) { bytes -> stand(bytes) }
        val failures = ConcurrentLinkedQueue<String>()
        val barrier = CyclicBarrier(THREADS)
        val threads = (0 until THREADS).map { t ->
            Thread {
                barrier.await()
                try {
                    repeat(CALLS) { call ->
                        val key = keys[(call * (t + 1)) % KEYS]
                        val point = cache.expand(key)
                        if (point?.contentEquals(stand(key)) != true) failures += "thread $t call $call: wrong point"
                    }
                } catch (e: Throwable) {
                    failures += "thread $t threw $e"
                }
            }.apply { start() }
        }
        threads.forEach { it.join(JOIN_MILLIS) }
        val stats = cache.stats()
        assertAll(
            { assertTrue(threads.none { it.isAlive }, "every thread finished") },
            { assertEquals(emptyList(), failures.take(5), "no call threw or got a wrong point") },
            { assertTrue(stats.size <= CAPACITY, "the bound held: ${stats.size}") },
            { assertTrue(stats.evictions > 0, "precondition: the run evicted") },
            { assertEquals((THREADS * CALLS).toLong(), stats.hits + stats.misses, "every call was counted once") },
        )
    }

    /** A stand-in for the arithmetic, distinct per key and cheap. */
    private fun stand(bytes: ByteArray): ByteArray = byteArrayOf(0x04) + bytes.copyOfRange(1, COMPRESSED_POINT_SIZE) + bytes.reversedArray().copyOf(32)

    private companion object {
        const val THREADS = 8
        const val KEYS = 64
        const val CAPACITY = 16
        const val CALLS = 20_000
        const val JOIN_MILLIS = 60_000L
    }
}
