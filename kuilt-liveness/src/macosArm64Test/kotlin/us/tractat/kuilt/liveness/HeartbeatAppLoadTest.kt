package us.tractat.kuilt.liveness

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A peer that hears no ping lets this device go. So pings go out while the app computes on every core (#4978).
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class HeartbeatAppLoadTest {
    @Test
    fun pingsGoOutWhileTheAppComputes() {
        val peer = PeerId("peer")
        val fake = FakeSeam(selfId = PeerId("self"), initialPeers = setOf(PeerId("self"), peer))
        val pings = atomic(0)
        val link = object : Seam by fake {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                pings.incrementAndGet()
            }
        }
        val config = HeartbeatConfig(interval = INTERVAL, timeout = 30.seconds, reconnectWindow = 30.seconds)
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val detector = HeartbeatPartitionDetector(link, peer, config, clock = Clock.System::now)
            detector.start(scope)
            runBlocking { withTimeout(5.seconds) { while (pings.value < 2) delay(10.milliseconds) } }
            var sent = 0
            whileAppIsBusy(BusyWork.YIELDS) {
                val before = pings.value
                delay(LOAD)
                sent = pings.value - before
            }
            runBlocking { detector.stop() }
            println("KEEPING-TIME pings=$sent of ${LOAD / INTERVAL} due")
            assertTrue(sent >= 5, "$sent pings in $LOAD, one due every $INTERVAL")
        }
    }

    private companion object {
        val INTERVAL = 200.milliseconds
        val LOAD = 2.seconds
    }
}
