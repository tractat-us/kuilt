package us.tractat.kuilt.crdt

import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [LWWTimestampSource] called by real threads. The clock stands still, so every timestamp after the
 * first comes from the counter, and one lost update repeats a timestamp.
 */
internal class LWWTimestampSourceThreadsTest {

    @Test
    fun threadsSharingASourceNeverGetTheSameTimestamp() {
        val source = LWWTimestampSource { 0L }
        val start = CyclicBarrier(THREADS)
        val pool = Executors.newFixedThreadPool(THREADS)
        try {
            val taken = pool.invokeAll(
                List(THREADS) {
                    Callable {
                        start.await(10, TimeUnit.SECONDS)
                        List(PER_THREAD) { source.next() }
                    }
                },
            ).map { it.get() }
            assertEquals(List(THREADS * PER_THREAD) { it.toLong() }, taken.flatten().sorted())
            taken.forEach { assertEquals(it.sorted(), it) }
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val THREADS = 4
        const val PER_THREAD = 50_000
    }
}
