package us.tractat.kuilt.heddle

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [CallerPhases], the stress harnesses' account of their callers (#3559). The case it exists for is
 * the one a CI run hit as `finished=2999` of 3,000: a caller cancelled from outside before any thread
 * ran it never enters its body, so its `finally` never counts it. On one thread the order is forced:
 * the cancel lands before the dispatcher has run the launch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallerPhasesTest {

    @Test
    fun aCallerCancelledBeforeItStartsIsCountedAsNotStartedAndALostOneIsNamed() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val phases = CallerPhases(3)
        var finallies = 0
        fun caller(i: Int, park: Boolean) = backgroundScope.launch {
            phases.enter(i, CallerPhases.Phase.ARRIVING)
            try {
                if (park) awaitCancellation()
            } finally {
                finallies++
                if (!park) phases.enter(i, CallerPhases.Phase.FINISHED)
            }
        }.also { phases.track(i, it) }
        val neverRan = caller(0, park = false)
        val finishes = caller(1, park = false)
        val stuck = caller(2, park = true)
        neverRan.cancel()
        runCurrent()
        val report = phases.report { it == 0 }
        assertAll(
            { assertTrue(neverRan.isCancelled, "the rig: the cancel landed") },
            { assertTrue(finishes.isCompleted, "the rig: the second caller ran to the end") },
            { assertEquals(1, finallies, "the cancelled caller ran no finally, and the stuck one has not ended") },
            { assertEquals(1, report.notStarted) },
            { assertEquals(emptyList(), report.notStartedWithoutAnOutsideCancel) },
            { assertEquals(listOf("caller 2 at ARRIVING, job active"), report.lost) },
            { assertEquals(listOf("caller 0 at NOT_STARTED, job cancelled"), phases.report { false }.notStartedWithoutAnOutsideCancel) },
        )
        stuck.cancel()
    }
}
