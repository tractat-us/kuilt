package us.tractat.kuilt.core

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress of close against senders that wait for room.
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/** [Spool.close] against senders that are waiting for room, or just about to (#3101). */
class SpoolConcurrencyTest {
    @Test
    fun closeLeavesNobodyWaiting() = runConcurrencyStress { stage ->
        repeat(20_000) { iter ->
            val spool = Spool<Int>(DeliveryPolicy(capacity = 2, overflow = Overflow.SUSPEND))
            coroutineScope {
                val sending = List(4) { n -> launch(Dispatchers.Default) { repeat(3) { spool.deliver(n) } } }
                val closing = launch(Dispatchers.Default) {
                    repeat(Random.nextInt(4)) { yield() }
                    spool.close()
                }
                stage.at("iter=$iter senders end") { "waiting: ${sending.count { it.isActive }}" }
                (sending + closing).joinAll()
            }
            stage.at("iter=$iter incoming ends")
            val kept = spool.incoming.toList()
            assertTrue(kept.size <= 2, "iter=$iter: nobody read, so no more than the buffer is kept: $kept")
        }
    }
}
