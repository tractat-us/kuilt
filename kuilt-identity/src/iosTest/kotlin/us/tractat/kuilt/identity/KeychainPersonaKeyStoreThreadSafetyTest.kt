package us.tractat.kuilt.identity

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the per-handle mutex is only raced by threads that really run at once
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import platform.posix.sched_yield
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The iOS store's `signNext` on real threads, through a **separate store per caller** over one
 * [FakeKeychain]. The conformance suite runs on `runTest`'s single thread, where callers meet only at
 * suspension points, so a per-handle lock kept per store instance, or a check-and-claim that was two
 * steps, would pass it. Here [CALLERS] coroutines on [Dispatchers.Default], released together, each take
 * [PER_CALLER] statements from one key through their own store, and every seq must still be taken once,
 * in one chain.
 *
 * It runs on the iOS simulator, not `macosArm64`: the Keychain store is `iosMain` code, which the macOS
 * target does not compile.
 */
class KeychainPersonaKeyStoreThreadSafetyTest {
    @Test
    fun signNextOnRealThreadsThroughSeparateStoresNeverSharesASeq() = runBlocking {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val support = freshDirectory("kuilt-keychain-persona-threads")
        val handle = keychainDeviceKeyStore(appId, support, keychain) {}.newPersonaKey().handle
        val start = CompletableDeferred<Unit>()
        val lock = reentrantLock()
        val composed = mutableListOf<Pair<Long, Pair<StatementHash?, ByteArray>>>()
        var inCompose = 0
        var overlaps = 0
        var iterations = 0

        (0 until CALLERS).map {
            async(Dispatchers.Default) {
                val key = checkNotNull(keychainDeviceKeyStore(appId, support, keychain) {}.personaKey(handle))
                start.await()
                repeat(PER_CALLER) {
                    key.signNext(
                        { seq, prev ->
                            lock.withLock { if (++inCompose > 1) overlaps++ }
                            sched_yield()
                            val layout = personaLayout(seq)
                            lock.withLock {
                                inCompose--
                                composed += seq to (prev to layout)
                            }
                            layout
                        },
                        { layout, signature -> layout + signature.value },
                    )
                    lock.withLock { iterations++ }
                }
            }
        }.also { start.complete(Unit) }.awaitAll()

        val bySeq = lock.withLock { composed.sortedBy { it.first } }
        assertAll(
            { assertEquals(CALLERS * PER_CALLER, lock.withLock { iterations }, "every signNext ran") },
            { assertEquals(0, lock.withLock { overlaps }, "no two composes ran at once") },
            { assertEquals((1L..CALLERS * PER_CALLER).toList(), bySeq.map { it.first }, "every seq taken once") },
            {
                assertTrue(
                    bySeq.zipWithNext().all { (a, b) -> b.second.first == StatementHash.of(a.second.second) },
                    "one chain, each naming the one before",
                )
            },
        )
    }

    private companion object {
        const val CALLERS = 8
        const val PER_CALLER = 25
    }
}
