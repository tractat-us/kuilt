@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.presence

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The others drop a device whose heartbeat is late. So this one speaks while the app computes on every core (#4978).
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class PresenceAppLoadTest {
    @Test
    fun heartbeatsGoOutWhileTheAppComputes() {
        val peer = PeerId("peer")
        val fake = FakeSeam(selfId = PeerId("self"), initialPeers = setOf(PeerId("self"), peer))
        val spoken = atomic(0)
        val link = object : Seam by fake {
            override suspend fun broadcast(payload: ByteArray) {
                spoken.incrementAndGet()
            }

            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                spoken.incrementAndGet()
            }
        }
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val presence = LeasedPresence.open(
                link, fakeDeviceKey(1), FakeKeyScheme(Random(1)), BOARD, scope, Random(2), Clock.System, TimeSource.Monotonic,
                PresenceConfig(lease = INTERVAL * 3),
            )
            runBlocking {
                presence.publish(ByteArray(1))
                // The second is one that its timer sent.
                withTimeout(5.seconds) { while (spoken.value < 2) delay(10.milliseconds) }
            }
            var sent = 0
            whileAppIsBusy(BusyWork.YIELDS) {
                val before = spoken.value
                delay(LOAD)
                sent = spoken.value - before
            }
            runBlocking { presence.close() }
            println("KEEPING-TIME presence=$sent of ${LOAD / INTERVAL} due")
            assertTrue(sent >= 5, "$sent heartbeats in $LOAD, one due every $INTERVAL")
        }
    }

    private companion object {
        val INTERVAL = 200.milliseconds
        val LOAD = 2.seconds
    }
}
