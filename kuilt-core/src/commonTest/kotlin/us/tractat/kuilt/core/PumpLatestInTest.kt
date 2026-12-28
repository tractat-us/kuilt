package us.tractat.kuilt.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [pumpLatestIn] abandons an item when the next one arrives, and keeps [pumpIn]'s discipline while doing
 * it (#2845).
 *
 * As in `PumpInTest`, "would this have aborted the process?" is asserted as "did anything reach the
 * scope's [CoroutineExceptionHandler]?". Every test runs once per dispatcher × start, because an
 * immediate dispatcher runs a cancelled body's cleanup inside `cancel()` and a dispatched one does not:
 * an ordering that only one of them gives for free is not an ordering this function provides.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PumpLatestInTest {

    /**
     * The old body's cleanup *suspends*, so cancelling it is not enough to finish it. Only waiting for it
     * puts "released 1" before "acquired 2".
     */
    @Test
    fun theNextItemWaitsForTheOldBodysFinallyBeforeItStarts() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val events = mutableListOf<String>()
            val items = hotFlow()

            val job = items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { value ->
                events += "acquired $value"
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(CLEANUP_MS) }
                    events += "released $value"
                }
            }
            runCurrent()
            items.tryEmit(1)
            runCurrent()
            items.tryEmit(2)
            runCurrent()
            val whileCleaningUp = events.toList()
            advanceTimeBy(CLEANUP_MS)
            runCurrent()

            assertAll(
                { assertEquals(listOf("acquired 1"), whileCleaningUp, "[$rig] the new body waits for the cleanup") },
                { assertEquals(listOf("acquired 1", "released 1", "acquired 2"), events, "[$rig]") },
                { assertTrue(job.isActive, "[$rig] the pump is parked in the second body") },
                { assertTrue(rig.failures.isEmpty(), "[$rig] a replaced item is not a failure") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    @Test
    fun aReplacedBodyWhoseCleanupThrowsIsNotReported() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val started = mutableListOf<Int>()
            var cleanupsThatThrew = 0
            val items = hotFlow()

            val job = items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { value ->
                started += value
                try {
                    awaitCancellation()
                } finally {
                    cleanupsThatThrew++
                    error(BOOM)
                }
            }
            runCurrent()
            items.tryEmit(1)
            runCurrent()
            items.tryEmit(2)
            runCurrent()

            assertAll(
                { assertEquals(1, cleanupsThatThrew, "[$rig] precondition: the replaced body did throw") },
                { assertEquals(listOf(1, 2), started, "[$rig] the pump goes on to the next item") },
                { assertTrue(rig.failures.isEmpty(), "[$rig] nothing a replaced item throws is reported") },
                { assertTrue(job.isActive, "[$rig]") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    /** The body fails *after* it suspended, so the flow has nothing to do with when it is reported. */
    @Test
    fun aThrowingBodyIsReportedAndThePumpWaitsForTheNextItem() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val finished = mutableListOf<Int>()
            val items = hotFlow()

            val job = items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { value ->
                delay(1)
                if (value == 1) error(BOOM)
                finished += value
            }
            runCurrent()
            items.tryEmit(1)
            advanceTimeBy(2)
            val phasesBeforeTheNextItem = rig.phases()
            items.tryEmit(2)
            advanceTimeBy(2)

            assertAll(
                { assertEquals(listOf(PumpFailure.ITEM), phasesBeforeTheNextItem, "[$rig] reported when it happened") },
                { assertIs<IllegalStateException>(rig.failures.singleOrNull()?.second, "[$rig]") },
                { assertEquals(listOf(2), finished, "[$rig] the next item is consumed") },
                { assertTrue(job.isActive, "[$rig]") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    /** The silent case: what a callee's expired `withTimeout` throws, while the item's own job is alive. */
    @Test
    fun aCalleeMintedCancellationIsAnItemFailure() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val finished = mutableListOf<Int>()
            val items = hotFlow()

            val job = items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { value ->
                delay(1)
                if (value == 1) throw CancellationException("callee-minted")
                finished += value
            }
            runCurrent()
            items.tryEmit(1)
            advanceTimeBy(2)
            items.tryEmit(2)
            advanceTimeBy(2)

            assertAll(
                { assertEquals(listOf(PumpFailure.ITEM), rig.phases(), "[$rig] a minted cancellation is reported") },
                { assertEquals(listOf(2), finished, "[$rig] and does not end the pump") },
                { assertTrue(job.isActive, "[$rig]") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    @Test
    fun anUpstreamFailureCancelsTheRunningBodyAndIsReportedAfterIt() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val events = mutableListOf<String>()

            val job = flow {
                emit(1)
                delay(1)
                error(BOOM)
            }.pumpLatestIn(
                rig.scope,
                onFailure = { phase, failure ->
                    events += "reported $phase"
                    rig.answering(PumpVerdict.CONTINUE)(phase, failure)
                },
                name = PUMP,
                start = rig.start,
            ) { value ->
                events += "acquired $value"
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(CLEANUP_MS) }
                    events += "released $value"
                }
            }
            advanceTimeBy(CLEANUP_MS * 2)

            assertAll(
                { assertEquals(listOf("acquired 1", "released 1", "reported UPSTREAM"), events, "[$rig]") },
                { assertIs<IllegalStateException>(rig.failures.singleOrNull()?.second, "[$rig]") },
                { assertTrue(job.isCompleted && !job.isCancelled, "[$rig] the pump ends, and ends normally") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    @Test
    fun aCancellationMintedByTheFlowIsAnUpstreamFailure() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val job = flow<Int> { throw CancellationException("flow-minted") }
                .pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { }
            runCurrent()

            assertAll(
                { assertEquals(listOf(PumpFailure.UPSTREAM), rig.phases(), "[$rig] a dead pump says so") },
                { assertTrue(job.isCompleted && !job.isCancelled, "[$rig]") },
            )
        }
    }

    @Test
    fun cancellingTheScopeCancelsTheCollectionAndTheBodySilently() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            var released = false
            val items = hotFlow()
            val job = items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) {
                try {
                    awaitCancellation()
                } finally {
                    released = true
                }
            }
            runCurrent()
            items.tryEmit(1)
            runCurrent()
            assertAll(
                { assertEquals(1, items.subscriptionCount.value, "[$rig] precondition: subscribed") },
                { assertTrue(job.isActive && !released, "[$rig] precondition: parked in the body") },
            )

            rig.scope.cancel()
            runCurrent()

            assertAll(
                { assertTrue(released, "[$rig] the body was cancelled") },
                { assertEquals(0, items.subscriptionCount.value, "[$rig] the collection was cancelled") },
                { assertTrue(job.isCompleted && job.isCancelled, "[$rig]") },
                { assertTrue(rig.failures.isEmpty(), "[$rig] our own cancellation is not a failure") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    @Test
    fun aThrowingOnFailureIsAbsorbedAndReadAsContinue() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val finished = mutableListOf<Int>()

            val job = flowOf(1, 2).pumpLatestIn(
                rig.scope,
                onFailure = { phase, failure ->
                    rig.answering(PumpVerdict.STOP)(phase, failure)
                    throw CancellationException("observer")
                },
                name = PUMP,
                start = rig.start,
            ) { value ->
                if (value == 1) error(BOOM)
                finished += value
            }
            runCurrent()

            assertAll(
                { assertEquals(listOf(2), finished, "[$rig] the pump survives its own failure report") },
                { assertEquals(listOf(PumpFailure.ITEM), rig.phases(), "[$rig]") },
                { assertTrue(job.isCompleted && !job.isCancelled, "[$rig]") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    /** The flow is parked when the body fails, so a stop that waited for the next item would never land. */
    @Test
    fun aStopEndsAPumpWhoseFlowIsIdle() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val started = mutableListOf<Int>()
            val items = MutableStateFlow(1)

            val job = items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.STOP), PUMP, rig.start) { value ->
                started += value
                delay(1)
                error(BOOM)
            }
            runCurrent()
            val subscribedWhileRunning = items.subscriptionCount.value
            advanceTimeBy(2)
            val endedBeforeAnotherItem = job.isCompleted && !job.isCancelled
            items.value = 2
            runCurrent()

            assertAll(
                { assertEquals(1, subscribedWhileRunning, "[$rig] precondition: the pump was subscribed") },
                { assertTrue(endedBeforeAnotherItem, "[$rig] a stopped pump ends normally, at once") },
                { assertEquals(0, items.subscriptionCount.value, "[$rig] and lets go of its flow") },
                { assertEquals(listOf(1), started, "[$rig] no later item reaches the body") },
                { assertEquals(listOf(PumpFailure.ITEM), rig.phases(), "[$rig] the stop is not an UPSTREAM failure") },
                { assertTrue(rig.scopeJob.isActive, "[$rig] the scope survives its pump's stop") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    @Test
    fun aStopHoldsAgainstAFlowThatSwallowsTheCancellation() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val started = mutableListOf<Int>()
            val swallowed = mutableListOf<Int>()
            val swallowing = object : Flow<Int> {
                override suspend fun collect(collector: FlowCollector<Int>) {
                    for (value in 1..3) {
                        try {
                            collector.emit(value)
                        } catch (abort: CancellationException) {
                            // The defect under test: an upstream that swallows its downstream's abort.
                            swallowed += value
                        }
                    }
                }
            }

            val job = swallowing.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.STOP), PUMP, rig.start) {
                started += it
                error(BOOM)
            }
            runCurrent()

            assertAll(
                { assertEquals(listOf(2, 3), swallowed, "[$rig] precondition: the flow really did swallow") },
                { assertEquals(listOf(1), started, "[$rig] a swallowed abort must not reopen the body") },
                { assertEquals(listOf(PumpFailure.ITEM), rig.phases(), "[$rig]") },
                { assertTrue(job.isCompleted && !job.isCancelled, "[$rig]") },
            )
        }
    }

    @Test
    fun anErrorFromAnyPartFailsThePumpAndIsNeverAFailureReport() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig -> assertErrorEscapes(rig, ErrorSource.BODY) }
        underEveryRig { rig -> assertErrorEscapes(rig, ErrorSource.REPLACED_BODY) }
        underEveryRig { rig -> assertErrorEscapes(rig, ErrorSource.FLOW) }
        underEveryRig { rig -> assertErrorEscapes(rig, ErrorSource.ON_FAILURE) }
    }

    private fun TestScope.assertErrorEscapes(rig: Rig, source: ErrorSource) {
        val thrown = PumpTestError()
        val started = mutableListOf<Int>()

        val job = flow {
            emit(1)
            delay(1)
            if (source == ErrorSource.FLOW) throw thrown
            emit(2)
        }.pumpLatestIn(
            rig.scope,
            onFailure = { phase, failure ->
                rig.answering(PumpVerdict.CONTINUE)(phase, failure)
                throw thrown
            },
            name = PUMP,
            start = rig.start,
        ) { value ->
            started += value
            when (source) {
                ErrorSource.BODY -> throw thrown
                ErrorSource.ON_FAILURE -> error(BOOM)
                ErrorSource.FLOW -> awaitCancellation()
                ErrorSource.REPLACED_BODY -> try {
                    awaitCancellation()
                } finally {
                    throw thrown
                }
            }
        }
        advanceTimeBy(2)

        val reported = if (source == ErrorSource.ON_FAILURE) listOf(PumpFailure.ITEM) else emptyList()
        assertAll(
            { assertEquals(listOf(1), started, "[$rig $source] the pump dies with the Error") },
            { assertEquals(reported, rig.phases(), "[$rig $source] an Error is never reported") },
            { assertTrue(job.isCompleted && job.isCancelled, "[$rig $source] the pump's Job fails") },
            { assertSame(thrown, rig.unhandled.singleOrNull(), "[$rig $source] the Error itself escapes") },
        )
    }

    @Test
    fun aFlowThatCompletesLeavesTheLastBodyToFinish() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val started = mutableListOf<Int>()
            val finished = mutableListOf<Int>()

            val job = flowOf(1, 2, 3).pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) {
                started += it
                delay(1)
                finished += it
            }
            runCurrent()
            val activeAfterTheFlowEnded = job.isActive
            advanceTimeBy(2)

            assertAll(
                { assertEquals(listOf(1, 2, 3), started, "[$rig] every item's body is started") },
                { assertTrue(activeAfterTheFlowEnded, "[$rig] the pump waits for the last body") },
                { assertEquals(listOf(3), finished, "[$rig] only the latest item's body finishes") },
                { assertTrue(job.isCompleted && !job.isCancelled, "[$rig]") },
                { assertTrue(rig.failures.isEmpty(), "[$rig]") },
            )
        }
    }

    /**
     * [CoroutineStart.UNDISPATCHED] subscribes inside the call. The dispatched DEFAULT rig is the control:
     * it makes the same emission in the same gap and loses it.
     */
    @Test
    fun anUndispatchedPumpIsSubscribedWhenPumpLatestInReturns() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val started = mutableListOf<Int>()
            val items = hotFlow()

            items.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { started += it }
            items.tryEmit(1)
            runCurrent()

            assertEquals(if (rig.immediate) listOf(1) else emptyList(), started, "[$rig]")
        }
    }

    @Test
    fun aPumpInACancelledScopeNeverReachesTheBody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val started = mutableListOf<Int>()
            rig.scope.cancel()

            val job = flowOf(1, 2)
                .pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) { started += it }
            runCurrent()

            assertAll(
                { assertTrue(started.isEmpty(), "[$rig]") },
                { assertTrue(job.isCompleted && job.isCancelled, "[$rig]") },
                { assertTrue(rig.failures.isEmpty(), "[$rig] our own cancellation is not a failure") },
                { assertTrue(rig.unhandled.isEmpty(), "[$rig]") },
            )
        }
    }

    @Test
    fun theCollectionAndTheBodyBothCarryTheName() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        underEveryRig { rig ->
            val names = mutableListOf<String?>()
            val upstream = flow {
                names += currentCoroutineContext()[CoroutineName]?.name
                emitAll(flowOf(1))
            }

            upstream.pumpLatestIn(rig.scope, rig.answering(PumpVerdict.CONTINUE), PUMP, rig.start) {
                names += currentCoroutineContext()[CoroutineName]?.name
            }
            runCurrent()

            assertEquals(listOf<String?>(PUMP, PUMP), names, "[$rig]")
        }
    }

    private fun hotFlow() = MutableSharedFlow<Int>(replay = 0, extraBufferCapacity = 8)

    private enum class ErrorSource { BODY, REPLACED_BODY, FLOW, ON_FAILURE }

    private class PumpTestError : Error(BOOM)

    /** One dispatcher × start, in a scope shaped like production's. See `PumpInVerdictTest.Rig`. */
    private class Rig(dispatcher: CoroutineDispatcher, private val dispatched: Boolean, val start: CoroutineStart) {
        val failures = mutableListOf<Pair<PumpFailure, Throwable>>()
        val unhandled = mutableListOf<Throwable>()
        val scopeJob: Job = SupervisorJob()
        val scope = CoroutineScope(
            scopeJob + dispatcher + CoroutineExceptionHandler { _, thrown -> unhandled += thrown },
        )

        /** Whether the pump runs inside the `pumpLatestIn` call, up to its first suspension. */
        val immediate: Boolean get() = !dispatched || start == CoroutineStart.UNDISPATCHED

        /** An `onFailure` that records the failure and answers [verdict]. */
        fun answering(verdict: PumpVerdict): (PumpFailure, Throwable) -> PumpVerdict = { phase, failure ->
            failures += phase to failure
            verdict
        }

        fun phases(): List<PumpFailure> = failures.map { it.first }

        override fun toString(): String = "${if (dispatched) "dispatched" else "immediate"}/$start"
    }

    /** Run [block] once per dispatcher × start. Every rig runs, and the failure names each that failed. */
    private inline fun TestScope.underEveryRig(block: (rig: Rig) -> Unit) {
        val rigs = STARTS.flatMap { start ->
            listOf(
                Rig(StandardTestDispatcher(testScheduler), dispatched = true, start),
                Rig(UnconfinedTestDispatcher(testScheduler), dispatched = false, start),
            )
        }
        val failed = rigs.mapNotNull { rig ->
            val failure = try {
                block(rig)
                null
            } catch (failure: AssertionError) {
                failure.message
            }
            rig.scope.cancel()
            failure?.let { "[$rig] $it" }
        }
        if (failed.isNotEmpty()) {
            throw AssertionError("${failed.size} of ${rigs.size} rigs failed:\n${failed.joinToString("\n")}")
        }
    }

    private companion object {
        const val BOOM = "pump-latest-in boom"
        const val PUMP = "pump-latest-in-test"
        const val CLEANUP_MS = 10L
        val STARTS = listOf(CoroutineStart.DEFAULT, CoroutineStart.UNDISPATCHED)
    }
}
