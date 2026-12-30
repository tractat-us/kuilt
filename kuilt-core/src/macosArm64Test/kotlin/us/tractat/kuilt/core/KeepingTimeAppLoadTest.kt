@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [keepingTime] while an app computes on every core (#4978).
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 * Each test has a control beside it: a plain `delay` on [Dispatchers.Default], which must not end in time. If it does, the machine was not busy enough to show
 * anything. It mostly does not end at all, and once in a while it does after a second or so.
 */
class KeepingTimeAppLoadTest {
    @Test
    fun aWaitEndsWhileTheAppComputes() = inTime(BusyWork.YIELDS, on = Dispatchers.Default.keepingTime()) { delay(WAIT) }

    @Test
    fun aWaitEndsWhileTheAppNeverYields() = inTime(BusyWork.NEVER_YIELDS, on = Dispatchers.Default.keepingTime()) { delay(WAIT) }

    /** The queue hands its priority on to what it wakes. Without one of its own it would wake the rest of the work in vain. */
    @Test
    fun whatItWakesOnTheDefaultDispatcherGoesOn() = inTime(BusyWork.YIELDS, on = Dispatchers.Default) {
        withContext(Dispatchers.Default.keepingTime()) { delay(WAIT) }
    }

    /** A flush of a paced link ends once the far end has reported the last frame. */
    @Test
    fun aPacedLinkReportsWhileTheAppComputes() {
        val (left, right) = connectionPair().let { (left, right) -> CannotFlush(left) to CannotFlush(right) }
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val (near, far) = runBlocking {
                val near = async { greeted(left, PeerId("near"), Dispatchers.Default, emptySet()) }
                val far = async { greeted(right, PeerId("far"), Dispatchers.Default, emptySet()) }
                near.await() to far.await()
            }
            scope.launch { far.incoming.collect { } }
            inTime(BusyWork.YIELDS, on = Dispatchers.Default) {
                near.broadcast(ByteArray(1))
                assertEquals(FlushOutcome.Drained, near.flush(LOAD))
            }
            runBlocking {
                near.close()
                far.close()
            }
        }
    }

    /**
     * The far end is another device, and it reports in time. The busy one must read that, or its clock would let go a peer that did nothing wrong. The clock
     * keeps time, so what reads the link has to as well.
     * The report is on its way for a while, so that it comes while the app computes.
     */
    @Test
    fun aPeerThatReportsIsKeptWhileTheAppNeverYields() {
        val (left, right) = connectionPair()
        val slow = atomic(false)
        val underway = object : Connection by right {
            override suspend fun send(frame: ByteArray) {
                if (slow.value) delay(IN_TIME)
                right.send(frame)
            }
        }
        val elsewhere = Dispatchers.Default.keepingTime()
        val patience = LinkSettings().withStallBound(1.seconds)
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val (near, far) = runBlocking {
                val near = async { greeted(left, PeerId("near"), Dispatchers.Default, emptySet(), settings = patience) }
                val far = async { greeted(underway, PeerId("far"), elsewhere, emptySet(), settings = patience) }
                near.await() to far.await()
            }
            scope.launch(elsewhere) { far.incoming.collect { } }
            slow.value = true
            runBlocking { near.broadcast(ByteArray(1)) }
            whileAppIsBusy(BusyWork.NEVER_YIELDS) { delay(LOAD) }
            runBlocking {
                delay(IN_TIME)
                println("KEEPING-TIME kept=${near.state.value} far=${far.state.value}")
                assertEquals(SeamState.Woven, near.state.value)
                near.close()
                far.close()
            }
        }
    }

    /**
     * The far end's app has frozen, and nothing comes from it any more. Its place is free again after the stall bound, and no event says so: only this end's
     * clock does.
     */
    @Test
    fun aPeerThatHasStoppedIsLetGoInTimeWhileTheAppComputes() {
        val (left, right) = connectionPair()
        val frozen = atomic(false)
        val freezing = object : Connection by right {
            override suspend fun send(frame: ByteArray) {
                if (!frozen.value) right.send(frame)
            }
        }
        val patience = LinkSettings().withStallBound(1.seconds)
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val (near, far) = runBlocking {
                val near = async { greeted(left, PeerId("near"), Dispatchers.Default, emptySet(), settings = patience) }
                val far = async { greeted(freezing, PeerId("far"), Dispatchers.Default, emptySet()) }
                near.await() to far.await()
            }
            var took: Duration? = null
            whileAppIsBusy(BusyWork.YIELDS) {
                frozen.value = true
                val began = TimeSource.Monotonic.markNow()
                val letGo = CompletableDeferred<Duration>()
                scope.launch(Dispatchers.Default.keepingTime()) {
                    near.broadcast(ByteArray(1))
                    near.state.first { it is SeamState.Torn }
                    letGo.complete(began.elapsedNow())
                }
                took = withTimeoutOrNull(1.seconds + LOAD) { letGo.await() }
            }
            println("KEEPING-TIME let go after $took")
            runBlocking {
                near.close()
                far.close()
            }
            assertTrue((took ?: Duration.INFINITE) < 1.seconds + IN_TIME, "a peer that had stopped was let go after $took, with a bound of 1 s")
        }
    }

    /** [wait] runs [on] a dispatcher. It is given [LOAD] to end, and has to end within [IN_TIME]. */
    private fun inTime(work: BusyWork, on: CoroutineContext, wait: suspend () -> Unit) {
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            var took: Duration? = null
            var plain: Duration? = null
            whileAppIsBusy(work) {
                val began = TimeSource.Monotonic.markNow()
                val control = CompletableDeferred<Duration>()
                scope.launch {
                    delay(WAIT)
                    control.complete(began.elapsedNow())
                }
                // In a coroutine of its own: one that gets no turn cannot end when it is cancelled either.
                val ended = CompletableDeferred<Duration>()
                scope.launch(on) {
                    wait()
                    ended.complete(began.elapsedNow())
                }
                took = withTimeoutOrNull(LOAD) { ended.await() }
                plain = withTimeoutOrNull(LOAD - began.elapsedNow()) { control.await() }
            }
            println("KEEPING-TIME work=$work plain=$plain took=$took")
            assertTrue((plain ?: Duration.INFINITE) > IN_TIME, "a plain delay ended after $plain, so the app did not keep every core busy")
            assertTrue((took ?: Duration.INFINITE) < IN_TIME, "a wait of $WAIT ended after $took")
        }
    }

    /** A transport that cannot tell whether a frame has arrived. So a flush waits for the far end's report. */
    private class CannotFlush(private val raw: Connection) : Connection by raw {
        override val traits: LinkTraits = raw.traits.copy(flush = Flush.No("the test wants the far end's report"))
    }

    private companion object {
        val WAIT = 100.milliseconds
        val IN_TIME = 500.milliseconds
        val LOAD = 2.seconds
    }
}
