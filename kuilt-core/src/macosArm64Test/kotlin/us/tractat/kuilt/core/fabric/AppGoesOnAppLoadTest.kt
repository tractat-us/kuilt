@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The two places where a far end whose frame waits is told on a timer that the app goes on (#4903), while the app computes on every core (#4978).
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class AppGoesOnAppLoadTest {
    @Test
    fun aFarEndWhoseFrameWaitsIsToldThatTheAppGoesOn() = signsUnderLoad { scope, sign ->
        val progress = AppProgress(scope, SIGN_EVERY)
        scope.launch { progress.whileWaiting(sign) { awaitCancellation() } }
    }

    /** The first place in the line is kept for a link that never opens. So the hold stays full. */
    @Test
    fun aFarEndIsToldSoWhileAnOlderLinkIsStillOpening() = signsUnderLoad { scope, sign ->
        val inbox = AppInbox(DeliveryPolicy.Reliable, UNREAD, AppProgress(scope, signEvery = 60.seconds))
        val arrivals = PeerArrivals<String>(PeerId("a"), capacity = 1, UNREAD, inbox, scope, openingWait = 60.seconds)
        arrivals.joinLast("new")
        arrivals.waitFor("new", sequenceOf("still opening"))
        scope.launch { repeat(2) { arrivals.take("new", ByteArray(1), sign) } }
    }

    /** [start] has [sign] called every 300 ms, on a scope with the default dispatcher. */
    private fun signsUnderLoad(start: (scope: CoroutineScope, sign: () -> Unit) -> Unit) {
        val signs = atomic(0)
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            runBlocking {
                start(scope) { signs.incrementAndGet() }
                withTimeout(5.seconds) { while (signs.value == 0) delay(10.milliseconds) }
            }
            var given = 0
            whileAppIsBusy(BusyWork.YIELDS) {
                val before = signs.value
                delay(LOAD)
                given = signs.value - before
            }
            println("KEEPING-TIME signs=$given of ${LOAD / SIGN_EVERY} due")
            assertTrue(given >= 4, "$given signs in $LOAD, one due every $SIGN_EVERY")
        }
    }

    private companion object {
        val SIGN_EVERY = 300.milliseconds
        val LOAD = 2.seconds
        const val UNREAD = 1_000L
    }
}
