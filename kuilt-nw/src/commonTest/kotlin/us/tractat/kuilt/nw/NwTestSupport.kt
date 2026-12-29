package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.time.Duration.Companion.milliseconds

/** `runTest` in which kuilt's links read the virtual time too. On the machine's clock no link would ever be seen to stall ([LinkTime]). */
@OptIn(CoreInternalApi::class)
internal fun nwTest(body: suspend TestScope.() -> Unit): TestResult {
    val scheduler = TestCoroutineScheduler()
    return runTest(StandardTestDispatcher(scheduler) + LinkTime(scheduler.timeSource), timeout = TEST_WEDGE_BACKSTOP) { body() }
}

/**
 * A scope for one seam. It ends with the test, and has a [Job] of its own, so that a seam that closes does not end the others.
 */
internal fun TestScope.seamScope(): CoroutineScope =
    CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

/** Let time pass in steps of 1 ms until [cond] holds, and for [steps] of them at most. Returns whether it does. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.pumpUntil(steps: Int = 500, cond: () -> Boolean): Boolean {
    testScheduler.runCurrent()
    repeat(steps) {
        if (cond()) return true
        testScheduler.advanceTimeBy(1.milliseconds)
        testScheduler.runCurrent()
    }
    return cond()
}

/**
 * A device with a radio and no kuilt on it: a test says each byte that it sends. [dial] gives its end of the new connection.
 */
internal class BareDevice(private val radio: FakeNwRadio, private val deviceId: String) {
    private val api: FakeNwApi = FakeNwApi(radio, deviceId = deviceId, serviceName = deviceId)

    suspend fun dial(to: String): NwConnectionId =
        checkNotNull(radio.connect(deviceId, NwEndpoint(id = "ep-$to", serviceName = to)).endOn(deviceId))

    /** Send [bytes] as they are, with no frame around them. */
    suspend fun send(connection: NwConnectionId, bytes: ByteArray): Unit = api.send(connection, bytes)
}
