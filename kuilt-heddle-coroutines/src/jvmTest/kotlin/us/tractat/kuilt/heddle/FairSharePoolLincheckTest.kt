package us.tractat.kuilt.heddle

import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import org.jetbrains.lincheck.scenario.Actor
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.reflect.KFunction
import kotlin.reflect.jvm.javaMethod
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Lincheck model-checks [FairSharePool]'s grant and cancel interleavings (#3995): waiters on two
 * lanes through [FairSharePool.acquire] and [FairSharePool.withSlot], cancelled from outside while
 * they wait, against callers settling what they hold with [FairSharePool.complete] and
 * [FairSharePool.cancel]. Lincheck runs the real pool and steers the thread switches itself, so it
 * reaches the cancel-at-grant window on purpose, which a real-threaded test cannot be relied on to do
 * (#3830).
 *
 * **Which cancellations.** Every waiting operation is `cancellableOnSuspension`: Lincheck cancels it
 * once it has suspended. When that cancel lands while the waiter is queued, the pool's cancellation
 * handler takes it out of the queue. When a hand-out grants the waiter between the cancel and that
 * handler, the grant's resume finds the continuation cancelled and calls its `onCancellation`, which
 * hands the lease back: the window the pool's KDoc promises leaks no slot.
 *
 * The other half of that promise, a waiter cancelled after its grant was resumed but before it ran,
 * is not checked here: `promptCancellation` cannot check it. In Lincheck 4.0 a promptly cancelled
 * operation is reported `CANCELLED` and its resumed value dropped without the resume's
 * `onCancellation` being called, so it reports a leak in kotlinx.coroutines' own `Semaphore`, which
 * hands its permit back the same way. `FairSharePoolCancellationTest` forces that window
 * deterministically.
 *
 * **The specification.** The verifier checks every run is linearizable against the pool itself run
 * one operation at a time, so a waiter left suspended while a sequential run would have granted it is
 * a failure. That cannot see a defect the sequential run shares, such as a hand-back that is dropped
 * in every order, so [checkInvariants] checks after every run, with every operation finished,
 * cancelled or suspended:
 * 1. the pool counts no more open leases than [SLOTS];
 * 2. no slot leaked: the leases the pool counts open, and the leases the engine holds open, are
 *    exactly the ones a caller was handed and has not settled;
 * 3. no caller waits while a slot is free: a queued waiter means every slot is held.
 *
 * Each grant also checks invariant 1 the moment it is made, not only at the end.
 *
 * **The rig counts itself.** [modelCheck] asserts the run reached both cancellation windows: a
 * waiter removed from its queue, and a granted lease handed back by a waiter cancelled before its
 * grant took. A run that never reached the second would be green by absence.
 *
 * **Not in `jvmTest`.** It runs in the `fairSharePoolLincheck` task, which has no Kover agent. Under
 * the agent Lincheck sees no method boundaries in the Kover-instrumented classes, so it cannot run
 * [LocalHeddle] as one step, takes the engine's loops over its own maps for a livelock while the
 * pool's lock is held, and reports every run as hung.
 */
class FairSharePoolLincheckTest {
    private val pool = FairSharePool(farm(), SLOTS, TestTimeSource(), 1.seconds)

    /** The leases callers were handed and have not settled, oldest first. */
    private val held = ConcurrentLinkedQueue<LeaseId>()

    private val probe = Tally.probe()

    @Operation
    suspend fun acquireWeb(): String = acquire(web)

    @Operation
    suspend fun acquireMobile(): String = acquire(mobile)

    /** A whole [FairSharePool.withSlot]: wait, run a block that holds the slot, and settle at its end. */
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
        val engineOpen = pool.withEngine { engine, _ -> engine.snapshot().leases.mapTo(HashSet()) { it.id } }
        val callerHeld = held.toSet()
        probe.validations++
        probe.removedWhileQueued = pool.removedWhileQueuedForTest.value
        probe.handedBack = pool.handedBackForTest.value
        check(view.open <= SLOTS) { "the pool counts ${view.open} open leases with $SLOTS slots" }
        check(view.open == callerHeld.size) {
            "a slot leaked: the pool counts ${view.open} open leases, callers hold $callerHeld " +
                "(${probe.handedBack} handed back, ${probe.removedWhileQueued} removed while queued)"
        }
        check(engineOpen == callerHeld) { "a lease leaked: the engine holds $engineOpen, callers hold $callerHeld" }
        check(view.queues.isEmpty() || view.open == SLOTS) {
            "a caller waits while a slot is free: ${view.queues} queued, ${view.open} of $SLOTS open"
        }
    }

    @Test
    fun modelCheck() {
        val random = run(settings(RANDOM_SCENARIOS, PER_RANDOM, emptyList()))
        val custom = run(settings(0, PER_CUSTOM, listOf(grantRacesCancel)))
        println("FairSharePoolLincheckTest: random scenarios $random; the cancel-at-grant scenario $custom")
        assertAll(
            { assertTrue(random.validations >= RANDOM_SCENARIOS * PER_RANDOM, "rig: random scenarios $random, fewer validations than invocations asked for") },
            { assertTrue(custom.validations >= PER_CUSTOM, "rig: the cancel-at-grant scenario $custom, fewer validations than invocations asked for") },
            { assertTrue(random.removedWhileQueued > 0, "rig: no waiter was cancelled while queued in random scenarios $random") },
            { assertTrue(custom.handedBack > 0, "rig: the cancel-at-grant scenario never handed a grant back $custom") },
        )
    }

    /** Model-check under [settings] and total what every test instance's validation saw. */
    private fun run(settings: LincheckSettings): Totals {
        Tally.reset()
        Lincheck.runConcurrentTest(settings, this::class)
        return Totals(Tally.instances(), Tally.sum { it.validations }, Tally.sum { it.removedWhileQueued }, Tally.sum { it.handedBack })
    }

    private data class Totals(val instances: Int, val validations: Int, val removedWhileQueued: Int, val handedBack: Int)

    /**
     * The cancel-at-grant race on its own, so it is explored at every budget: mobile takes the one
     * slot, a web waiter queues behind it and is cancelled, and a stranger settles mobile's lease,
     * which grants the slot to the web waiter unless its cancellation handler took it out of the queue
     * first. The first thread then waits for a slot again, so a hand-back that freed the slot without
     * handing it on leaves that last caller waiting beside a free slot. Everything is in the parallel
     * part because Lincheck allows no suspending call before it.
     */
    private val grantRacesCancel: DSLScenarioBuilder.() -> Unit = {
        parallel {
            thread {
                actor(::acquireMobile)
                add(cancelledOnSuspension(::withSlotWeb))
                actor(::acquireMobile)
            }
            thread { actor(::cancel) }
        }
    }

    /** One record per test instance Lincheck made; see [Tally]. */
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
        const val RANDOM_SCENARIOS = 10
        const val PER_RANDOM = 100
        const val PER_CUSTOM = 500

        /** An actor Lincheck cancels once it suspends; the DSL's own `actor` never cancels. */
        fun cancelledOnSuspension(operation: KFunction<*>): Actor =
            Actor(checkNotNull(operation.javaMethod), emptyList(), cancelOnSuspension = true)

        fun settings(randomScenarios: Int, invocations: Int, custom: List<DSLScenarioBuilder.() -> Unit>) = LincheckSettings {
            scenarioGeneration {
                this.randomScenarios = randomScenarios
                invocationsPerScenario = invocations
                threads = 2
                operationsPerThread = 2
                operationsBefore = 1
                operationsAfter = 1
                custom.forEach { addCustomScenario(it) }
            }
            modelChecking {
                analyzeStdLib = false
                // The engine is reached only under the pool's lock, so no other thread can observe a
                // switch inside one of its calls: it runs as one step, and its loops over its own maps
                // are not taken for a livelock while the lock is held.
                addGuarantee(forClasses(LocalHeddle::class.java.name).allMethods().treatAsAtomic())
            }
        }
    }
}
