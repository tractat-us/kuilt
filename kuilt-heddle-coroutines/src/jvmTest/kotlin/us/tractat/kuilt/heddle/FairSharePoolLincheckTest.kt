package us.tractat.kuilt.heddle

import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.forClasses
import org.jetbrains.lincheck.datastructures.Validate
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Lincheck model-checks [FairSharePool]'s grant and cancel interleavings (#3995): waiters on two
 * lanes through [FairSharePool.acquire] and [FairSharePool.withSlot], cancelled from outside while
 * they wait and at the moment of their grant, against callers settling what they hold with
 * [FairSharePool.complete] and [FairSharePool.cancel].
 *
 * **Cancellation.** Every waiting operation is `cancellableOnSuspension`, so Lincheck cancels it while
 * it is queued, and `promptCancellation`, so Lincheck also cancels it after its grant was resumed and
 * before it ran: the window the pool's KDoc promises leaks no slot, which a real-threaded test cannot
 * aim at (#3830). A cancelled waiter's body never resumes; what runs is the pool's own cancellation
 * handler and the grant's `onCancellation` hand-back, which is the code under test.
 *
 * **The specification.** The verifier checks every run is linearizable against the pool itself run
 * one operation at a time, so a waiter left suspended while a sequential run would have granted it is
 * a failure. That cannot see a defect the sequential run shares, such as a hand-back that is dropped
 * whichever order it runs in, so [checkInvariants] checks after every run, with every operation
 * finished or suspended:
 * 1. the pool counts no more open leases than [SLOTS];
 * 2. no slot leaked: the leases the pool counts open, and the leases the engine holds open, are
 *    exactly the ones a caller was handed and has not settled;
 * 3. no caller waits while a slot is free: a queued waiter means every slot is held.
 *
 * Each operation also checks invariant 1 the moment it is granted, so a grant past the count fails at
 * the step it happens, not only at the end.
 *
 * **The rig counts itself.** [modelCheck] asserts the run reached both cancellation windows: a
 * waiter cancelled while queued, and a granted lease handed back by a waiter cancelled at its grant.
 * A run that never reached the second would be green by absence.
 */
class FairSharePoolLincheckTest {
    private val engine = farm()
    private val pool = FairSharePool(engine, SLOTS, TestTimeSource(), 1.seconds)

    /** The leases callers were handed and have not settled, oldest first. */
    private val held = ConcurrentLinkedQueue<LeaseId>()

    private val probe = Tally.probe()

    @Operation
    suspend fun acquireWeb() = acquire(web)

    @Operation
    suspend fun acquireMobile() = acquire(mobile)

    /** A whole [FairSharePool.withSlot]: wait, run an empty block, and settle at its end. */
    @Operation
    suspend fun withSlotWeb(): String = pool.withSlot(web) { lease ->
        assertWithinCount()
        lease.leaf.value
    }

    /** Settle the oldest held lease with [FairSharePool.complete]; `false` when nothing is held. */
    @Operation
    fun complete(): Boolean {
        val lease = held.poll() ?: return false
        check(pool.complete(lease, 1L) is LeaseOutcome.Done) { "the pool refused to complete held lease $lease" }
        return true
    }

    /** Settle the oldest held lease with [FairSharePool.cancel]; `false` when nothing is held. */
    @Operation
    fun cancel(): Boolean {
        val lease = held.poll() ?: return false
        check(pool.cancel(lease) is LeaseOutcome.Done) { "the pool refused to cancel held lease $lease" }
        return true
    }

    private suspend fun acquire(leaf: GroupId): String {
        val lease = pool.acquire(leaf).granted()
        held += lease.id
        assertWithinCount()
        return lease.leaf.value
    }

    private fun assertWithinCount() {
        val open = pool.view().open
        check(open <= SLOTS) { "the pool counts $open open leases with $SLOTS slots" }
    }

    @Validate
    fun checkInvariants() {
        val view = pool.view()
        val engineOpen = pool.withEngine { e, _ -> e.snapshot().leases.mapTo(HashSet()) { it.id } }
        val callerHeld = held.toSet()
        probe.validations++
        probe.removedWhileQueued = pool.removedWhileQueuedForTest.value
        probe.handedBack = pool.handedBackForTest.value
        check(view.open <= SLOTS) { "the pool counts ${view.open} open leases with $SLOTS slots" }
        check(view.open == callerHeld.size) {
            "a slot leaked: the pool counts ${view.open} open leases, callers hold $callerHeld " +
                "(${pool.handedBackForTest.value} handed back, ${pool.removedWhileQueuedForTest.value} removed while queued)"
        }
        check(engineOpen == callerHeld) { "a lease leaked: the engine holds $engineOpen, callers hold $callerHeld" }
        check(view.queues.isEmpty() || view.open == SLOTS) {
            "a caller waits while a slot is free: ${view.queues} queued, ${view.open} of $SLOTS open"
        }
    }

    @Test
    fun modelCheck() {
        Tally.reset()
        val settings = LincheckSettings {
            scenarioGeneration {
                randomScenarios = ITERATIONS
                invocationsPerScenario = INVOCATIONS
                threads = 2
                operationsPerThread = 2
                operationsBefore = 1
                operationsAfter = 1
            }
            modelChecking {
                analyzeStdLib = false
                // The engine is reached only under the pool's lock, so no other thread can observe a
                // switch inside one of its calls: it runs as one step. Analysed, its loops over its own
                // maps trip Lincheck's livelock bound while the lock is held, and every run reports a hang.
                addGuarantee(forClasses(LocalHeddle::class.java.name).allMethods().treatAsAtomic())
            }
        }
        Lincheck.runConcurrentTest(settings, this::class)
        val instances = Tally.instances()
        val validations = Tally.sum { it.validations }
        val removed = Tally.sum { it.removedWhileQueued }
        val handedBack = Tally.sum { it.handedBack }
        println(
            "FairSharePoolLincheckTest: $instances test instances, $validations validations, $removed waiters removed while queued, " +
                "$handedBack grants handed back by a waiter cancelled at its grant",
        )
        assertAll(
            { assertTrue(validations >= ITERATIONS, "rig: $validations validations, fewer than the $ITERATIONS scenarios") },
            { assertTrue(removed > 0, "rig: no waiter was cancelled while queued") },
            { assertTrue(handedBack > 0, "rig: no waiter was cancelled at its grant, so the hand-back was never reached") },
        )
    }

    /** What one test instance's validation saw. */
    private class Probe {
        @Volatile var validations = 0

        @Volatile var removedWhileQueued = 0

        @Volatile var handedBack = 0
    }

    /**
     * One [Probe] per test instance Lincheck made. A plain static counter would not do: Lincheck
     * restores static state after each invocation, so it reads `0` at the end of every run.
     */
    private object Tally {
        private val probes = ConcurrentLinkedQueue<Probe>()

        fun probe(): Probe = Probe().also { probes += it }

        fun reset() = probes.clear()

        fun instances(): Int = probes.size

        fun sum(field: (Probe) -> Int): Int = probes.sumOf(field)
    }

    private companion object {
        const val SLOTS = 1
        const val ITERATIONS = 30
        const val INVOCATIONS = 500
    }
}
