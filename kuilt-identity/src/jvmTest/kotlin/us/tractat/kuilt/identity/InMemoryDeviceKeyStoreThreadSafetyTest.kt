package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the gate's check-and-claim is only raced by threads that really run at once
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [InMemoryDeviceKeyStore]'s persona [signNext][PersonaDeviceKey.signNext] on real threads. The conformance suite
 * runs on `runTest`'s single thread, where callers meet only at suspension points, so a gate whose
 * check and claim were two steps instead of one locked step would pass it. Here [CALLERS] coroutines
 * on [Dispatchers.Default], released together by one signal, each take [PER_CALLER] statements from one
 * key through their own key object, and every seq must still be taken once, in one chain.
 */
class InMemoryDeviceKeyStoreThreadSafetyTest {
    @Test
    fun signNextOnRealThreadsNeverSharesASeq() = runBlocking {
        val store = InMemoryDeviceKeyStore()
        val handle = store.newPersonaKey().handle
        val start = CompletableDeferred<Unit>()
        val composed = ConcurrentLinkedQueue<Pair<Long, Pair<StatementHash?, ByteArray>>>()
        val inCompose = AtomicInteger()
        val overlaps = AtomicInteger()
        val iterations = AtomicInteger()

        (0 until CALLERS).map {
            async(Dispatchers.Default) {
                val key = checkNotNull(store.personaKey(handle))
                start.await()
                repeat(PER_CALLER) {
                    key.signNext(
                        { seq, prev ->
                            if (inCompose.incrementAndGet() > 1) overlaps.incrementAndGet()
                            Thread.yield()
                            inCompose.decrementAndGet()
                            layout(seq).also { composed += seq to (prev to it) }
                        },
                        { layout, signature -> layout + signature.value },
                    )
                    iterations.incrementAndGet()
                }
            }
        }.also { start.complete(Unit) }.awaitAll()

        val bySeq = composed.sortedBy { it.first }
        assertAll(
            { assertEquals(CALLERS * PER_CALLER, iterations.get(), "every signNext ran") },
            { assertEquals(0, overlaps.get(), "no two composes ran at once") },
            { assertEquals((1L..CALLERS * PER_CALLER).toList(), bySeq.map { it.first }, "every seq taken once") },
            {
                assertTrue(
                    bySeq.zipWithNext().all { (a, b) -> b.second.first == StatementHash.of(a.second.second) },
                    "one chain, each naming the one before",
                )
            },
        )
    }

    /** A persona-tagged layout carrying [seq], distinct per seq. */
    private fun layout(seq: Long): ByteArray =
        byteArrayOf(0, TAG.size.toByte()) + TAG + 1 + byteArrayOf(0, Long.SIZE_BYTES.toByte()) +
            ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }

    private companion object {
        const val CALLERS = 8
        const val PER_CALLER = 50
        val TAG = "kuilt/persona-thread-test".encodeToByteArray()
    }
}
