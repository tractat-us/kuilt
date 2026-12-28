@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A link that is opened on another dispatcher than its caller's, with the caller cancelled at each end of the trip. */
class OpenOnTest {
    /** The opening never runs, so nothing in it can cut the link. */
    @Test
    fun aCallerCancelledOnTheWayThereLeavesNoLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (near, far) = connectionPair()
        lateinit var caller: Job
        var ran = false
        val clock = BeforeEachDispatch(StandardTestDispatcher(testScheduler)) { caller.cancel() }
        caller = launch {
            near.openOn(clock) {
                ran = true
                error("the caller was cancelled before this could start")
            }
        }
        caller.join()
        assertFalse(ran, "rig: the caller was cancelled before the opening began")
        assertEquals(0, far.incoming.count(), "the far end sees the link end")
    }

    /** The opening is over, and the seam is on its way to a caller that is gone. */
    @Test
    fun aCallerCancelledOnTheWayBackLeavesNoSeam(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (near, far) = connectionPair()
        lateinit var caller: Job
        var opened: Seam? = null
        val clock = StandardTestDispatcher(testScheduler)
        val farSeam = async { greeted(far, PeerId("far"), clock, ROLES) }
        caller = launch {
            near.openOn(clock) { greeted(near, PeerId("near"), clock, ROLES).also { opened = it; caller.cancel() } }
        }
        caller.join()
        val farEnd = farSeam.await()
        farEnd.incoming.count()
        assertAll(
            { assertIs<SeamState.Torn>(opened?.state?.value, "the seam nobody got is closed") },
            { assertIs<SeamState.Torn>(farEnd.state.value, "and the far end's with it") },
        )
    }

    @Test
    fun aFailureToOpenIsPassedOn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (near, far) = connectionPair()
        val thrown = assertFailsWith<IllegalStateException> {
            near.openOn(StandardTestDispatcher(testScheduler)) { error("refused") }
        }
        assertAll(
            { assertEquals("refused", thrown.message) },
            { assertTrue(thrown.suppressedExceptions.isEmpty()) },
        )
        assertEquals(0, far.incoming.count())
    }

    private class BeforeEachDispatch(private val inner: CoroutineDispatcher, private val before: () -> Unit) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            before()
            inner.dispatch(context, block)
        }
    }

    private companion object {
        val ROLES = setOf(TransportRole.Data)
    }
}
