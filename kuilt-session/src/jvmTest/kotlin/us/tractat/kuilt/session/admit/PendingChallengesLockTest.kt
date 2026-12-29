@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.session.TEST_KEY_A
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Whoever waits for a challenge to settle may run on the thread that settled it. That must not be under the table's lock (#3620). */
class PendingChallengesLockTest {
    @Test
    fun aWaiterOnAnUnconfinedDispatcherRunsWithTheLockLetGo() = runTest(UnconfinedTestDispatcher()) {
        val now = Instant.fromEpochMilliseconds(0)
        val table = PendingChallenges { now }
        val alice = PeerId("alice")
        val nonce = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE)
        val hello = KeyedHello(AdmitMessage.Hello("alice", "alice", key = TEST_KEY_A, joinerNonce = nonce), TEST_KEY_A, nonce, ProtocolVersion.SUPPORTED)
        val ways = mapOf<String, (Long) -> Unit>(
            "taken" to { table.take(alice, answering = null) },
            "dropped" to { table.drop(alice) },
            "retired" to { table.retire(alice, it) },
        )
        val lockWasFree = mutableMapOf<String, Boolean>()
        for ((way, settle) in ways) {
            val generation = table.open(alice, hello, byteArrayOf(1), now + 30.seconds, principal = null)
            backgroundScope.launch {
                table.awaitSettled(alice, generation)
                val other = thread(isDaemon = true) { table.retained }
                other.join(1_000)
                lockWasFree[way] = !other.isAlive
            }
            settle(generation)
        }
        assertEquals(ways.mapValues { true }, lockWasFree)
    }
}
