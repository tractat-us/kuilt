package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A dial that fails is dialled again after a backoff. That has to hold however the binding fails it, and a
 * binding that bounds its own `connect` with a `withTimeout` fails it with a `CancellationException`, though
 * nobody cancelled the redial loop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NwRedialAfterDialTimeoutTest {

    @Test
    fun aDialThatThrowsIsDialledAgain() = runTest(StandardTestDispatcher()) {
        assertRedialsAfter { throw IllegalStateException("refused") }
    }

    @Test
    fun aDialThatTimesOutInsideTheBindingIsDialledAgain() = runTest(StandardTestDispatcher()) {
        assertRedialsAfter { withTimeout(1.seconds) { awaitCancellation() } }
    }

    /** A's first dial to B ends as [firstDial] does, and every later one goes through. */
    private suspend fun TestScope.assertRedialsAfter(firstDial: suspend () -> Unit) {
        val radio = FakeNwRadio()
        val apiA = FirstDialFails(FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A"), firstDial)
        // B advertises and answers nothing until A dials it, so A's redial loop is the only way in.
        FakeNwApi(radio, deviceId = "dev-1", serviceName = "peer-B").startListening("peer-B", TYPE)
        val loom = NwLoom(apiA, serviceType = TYPE, selfId = PeerId("peer-A"), random = Random(0), weaveTimeout = 100.seconds)

        var weave: Result<Seam>? = null
        val weaving = launch(start = CoroutineStart.UNDISPATCHED) {
            weave = runCatchingCancellable { loom.join(InMemoryTag(sessionName = "lobby", peerKey = "peer-A")) }
        }
        testScheduler.advanceTimeBy(20.seconds)
        testScheduler.runCurrent()
        val dials = apiA.dials
        val stillWeaving = weaving.isActive
        weaving.cancel()

        assertAll(
            { assertEquals(1, apiA.failedDials, "the rig failed A's first dial") },
            { assertTrue(stillWeaving, "the weave was still waiting, so redialling was still owed: $weave") },
            { assertTrue(dials > 1, "A dialled B again after the first dial failed, was $dials dial(s) in 20 s") },
        )
    }

    private class FirstDialFails(private val inner: NwApi, private val firstDial: suspend () -> Unit) : NwApi by inner {
        var dials = 0
            private set
        var failedDials = 0
            private set

        override suspend fun connect(endpoint: NwEndpoint) {
            if (dials++ > 0) return inner.connect(endpoint)
            try {
                firstDial()
            } finally {
                failedDials++
            }
        }
    }

    private companion object {
        const val TYPE = "_kuilt._tcp"
    }
}
