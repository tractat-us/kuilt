@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the lost-terminal-Torn race this probe exists to catch is real-OS-thread only — a confined or virtual-time dispatcher serialises tear() against enterWeaving()/recover() and the probe passes identically before and after the fix it guards.
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.FlakyLifecycleSeam
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.runConcurrencyStress

/**
 * Real-threaded stress probe for [FlakyLifecycleSeam]'s terminal transition (#2633, part of #1803), and for its
 * roster, which has to go with its state (#2714).
 *
 * `enterWeaving()`, `recover()` and `tear()` were three read-then-write pairs taken outside the
 * class's own `Mutex`, so on a genuinely multi-threaded dispatcher a flapper that had already read
 * `Woven` could resume after a complete `tear()` and publish `Weaving` over the terminal `Torn` —
 * check-a-flag-then-write, the race [SeamStateGate]'s KDoc bans, in the class that models transport
 * flap. This probe floods one seam with `enterWeaving()`/`recover()` from several threads, fires one
 * `tear()` into the flood, and asserts the seam settles on `Torn` and never reverts.
 *
 * ## Why it lives in `:kuilt-core` and not beside the class it tests
 *
 * The `-Pconcurrency.stress.tests` un-gate is declared per module (`kuilt-core/build.gradle.kts`) and
 * `ci.yml`'s two probe jobs name the modules they run. `:kuilt-test` has neither, so a probe placed
 * there would run inside the ordinary `build` — the thing the gate exists to prevent (#1135/#1158) —
 * and would still never execute on a probe runner. `:kuilt-core` already hosts this class's
 * behaviour tests (`LifecycleContractTest`, `ResilienceSoakTest`), so the direction is established.
 *
 * ## NON-gating, deliberately
 *
 * The name stops at `ConcurrencyTest`, so this runs in `concurrency-probes` (non-blocking) and not
 * in `capability-probes`. It would satisfy that job's **property 2** — its only rendezvous is an
 * unbounded [CompletableDeferred], there is no `withTimeout`, no `first { … }` and no timed barrier,
 * so a starved runner makes it slower and never redder — but **property 1's** receipt below is a
 * workstation measurement, and this repo's rule is that the case for blocking a merge is made from
 * behaviour observed on the CI runner over a stated window. Graduating it means re-establishing that
 * there, not re-reading this KDoc.
 *
 * ## Receipt (property 1 — reverting the fix reds it)
 *
 * Reverting `FlakyLifecycleSeam` to its pre-#2633 body — a bare `MutableStateFlow<SeamState>` with
 * `_state.value = next` in all three transitions — reds this probe. Measured on a 16-core
 * workstation shared with a sibling build; see the PR body for the run-by-run counts. Restored, it
 * is green. Both arms are relative measurements on the same box within minutes of each other.
 */
class FlakyLifecycleSeamTearLatchConcurrencyTest {

    @Test
    fun tearAlwaysWinsAgainstConcurrentLifecycleFlaps() = runConcurrencyStress { stage ->
        repeat(ITERATIONS) { iter ->
            // A scope per iteration: the seam's constructor launches a delegate-peers collector that
            // never completes, so a shared scope would accumulate one live collector per iteration.
            val seamScope = RealThreadTestScope(Dispatchers.Default)
            try {
                val seam = FlakyLifecycleSeam(FakeSeam(), seamScope)
                stage.at("iter=$iter flap+tear") { "iter=$iter state=${seam.state.value}" }
                coroutineScope {
                    val ready = CompletableDeferred<Unit>()
                    // Flood recoverable transitions: every one of these must lose to the tear().
                    val flappers = (0 until FLAPPERS).map {
                        async(Dispatchers.Default) {
                            ready.await()
                            repeat(FLAPS_PER_FLAPPER) {
                                seam.enterWeaving()
                                seam.recover()
                            }
                        }
                    }
                    // One tear() fires while the flood is live — it must latch permanently.
                    val tearer = async(Dispatchers.Default) {
                        ready.await()
                        seam.tear(CloseReason.Normal)
                    }
                    ready.complete(Unit)
                    awaitAll(tearer, *flappers.toTypedArray())
                }
                // Every writer has quiesced, so this is a settled read, not a sampled one. A flapper
                // that resumed across the tear() and published Weaving/Woven leaves it non-terminal.
                assertIs<SeamState.Torn>(
                    seam.state.value,
                    "iter=$iter: a lifecycle flap clobbered the terminal Torn — the tear did not latch",
                )
                seamScope.assertNoneEscaped()
            } finally {
                seamScope.cancel()
            }
        }
    }

    /** The delegate's roster changes while the seam is torn: the collector must not write it afterwards. */
    @Test
    fun aTornSeamNamesNobodyWhenTheRosterChangesUnderTheTear() =
        raceRoster({ rig -> rig.delegate.churnWhile { rig.seam.state.value !is SeamState.Torn } }, { it.tearUnderChurn() }) { iter, rig ->
            assertIs<SeamState.Torn>(rig.seam.state.value, "iter=$iter: the rig did not tear")
            assertEquals(setOf(me), rig.seam.peers.value, "iter=$iter: a torn seam names a peer")
        }

    /** [FlakyLifecycleSeam.recover] refills the roster, and a tear can come between its check and that write. */
    @Test
    fun aTornSeamNamesNobodyWhenItWasRecovering() =
        raceRoster({ it.seam.recover() }, { it.seam.tear(CloseReason.Normal) }, before = { it.seam.enterWeaving() }) { iter, rig ->
            assertIs<SeamState.Torn>(rig.seam.state.value, "iter=$iter: the rig did not tear")
            assertEquals(setOf(me), rig.seam.peers.value, "iter=$iter: a torn seam names a peer")
        }

    /**
     * The same collector against [FlakyLifecycleSeam.enterWeaving]. Only this test's own loop moves the state, so from
     * `enterWeaving` returning to `recover` being called the roster must stay as `enterWeaving` left it. A late write
     * stays until then, so one look before `recover` sees it.
     */
    @Test
    fun aWeavingSeamNamesNobodyWhenTheRosterChangesUnderIt() = runConcurrencyStress { stage ->
        CollectorThread().use { collectorThread ->
            RealThreadTestScope(collectorThread.dispatcher).use { seamScope ->
                val delegate = FakeSeam(me, setOf(me, ann))
                val seam = FlakyLifecycleSeam(delegate, seamScope)
                stage.at("weaving under churn") { "state=${seam.state.value} peers=${seam.peers.value}" }
                val wrong = coroutineScope {
                    val churner = launch(Dispatchers.Default) {
                        delegate.churnWhile { isActive }
                    }
                    val wrong = (0 until WEAVES).count {
                        seam.enterWeaving()
                        val named = seam.peers.value
                        seam.recover()
                        named != setOf(me)
                    }
                    churner.cancel()
                    wrong
                }
                assertEquals(0, wrong, "of $WEAVES times, how often a weaving seam named a peer")
            }
        }
    }

    /** Whichever of the two came last, the roster is the one that goes with the state. */
    @Test
    fun theRosterGoesWithTheStateWhenWeavingAndRecoveringRace() =
        raceRoster({ rig -> repeat(20) { rig.seam.enterWeaving() } }, { rig -> repeat(20) { rig.seam.recover() } }) { iter, rig ->
            val state = rig.seam.state.value
            val expected = if (state is SeamState.Woven) rig.delegate.peers.value else setOf(me)
            assertEquals(expected, rig.seam.peers.value, "iter=$iter: the roster does not go with $state")
        }

    /**
     * A peer that comes while the seam recovers is neither in what `recover` read nor skipped by the collector.
     *
     * Forced, not sampled: the peer comes just after `recover` has read the delegate's roster, and `recover` goes on
     * only when the collector has done what it can with that, which is to skip it or to wait its turn.
     */
    @Test
    fun aRecoveredSeamHasThePeerThatCameWhileItRecovered() = runConcurrencyStress { stage ->
        CollectorThread().use { collectorThread ->
            RealThreadTestScope(collectorThread.dispatcher).use { seamScope ->
                val inner = FakeSeam(me, setOf(me, ann))
                var recovering = false
                val delegate = object : Seam by inner {
                    override val peers: StateFlow<Set<PeerId>>
                        get() = if (recovering) readBeforeLateCame() else inner.peers

                    private fun readBeforeLateCame(): StateFlow<Set<PeerId>> {
                        val read = MutableStateFlow(inner.peers.value)
                        inner.addPeer(late)
                        collectorThread.awaitParked()
                        return read
                    }
                }
                val seam = FlakyLifecycleSeam(delegate, seamScope)
                seamScope.launch {}.join()
                seam.enterWeaving()
                recovering = true
                stage.at("recover") { "state=${seam.state.value} peers=${seam.peers.value}" }

                seam.recover()
                seamScope.launch {}.join()

                assertEquals(setOf(me, ann, late), inner.peers.value, "the rig did not fire")
                assertEquals(setOf(me, ann, late), seam.peers.value, "a peer that came is missing")
            }
        }
    }

    /** One thread for a seam's collector, apart from the threads that race it. */
    private class CollectorThread : AutoCloseable {
        private lateinit var thread: Thread
        private val queue = LinkedBlockingQueue<Runnable>()
        private val pool = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue) { task -> Thread(task).also { thread = it } }
        val dispatcher = pool.asCoroutineDispatcher()

        /**
         * Returns when everything queued so far has run, or is waiting for a lock. A thread that has taken a task is
         * runnable until it is done with it, so an empty queue and a waiting thread mean one of those two.
         */
        fun awaitParked() {
            while (queue.isNotEmpty() || thread.state != Thread.State.WAITING) Thread.onSpinWait()
        }

        override fun close() = dispatcher.close()
    }

    private class Rig(val delegate: FakeSeam, val seam: FlakyLifecycleSeam)

    /** [ann] stays throughout, so a late write of the roster is never just this peer's own id. */
    private fun FakeSeam.churnWhile(more: () -> Boolean) {
        while (more()) {
            addPeer(late)
            removePeer(late)
        }
    }

    /** Tears once the collector is seen to be passing the churn on. */
    private fun Rig.tearUnderChurn() {
        while (late !in seam.peers.value) Thread.onSpinWait()
        seam.tear(CloseReason.Normal)
    }

    /**
     * Runs [one] and [other] at once on a fresh seam whose delegate already has [ann], and hands [settled] the rig
     * once nothing is left to write.
     *
     * The seam's collector has a thread to itself. A change of the delegate's roster queues it there before `addPeer`
     * returns, so a coroutine launched there after both racers are done runs only when the collector has handled the
     * last change. That needs no clock.
     */
    private fun raceRoster(
        one: (Rig) -> Unit,
        other: (Rig) -> Unit,
        before: (Rig) -> Unit = {},
        settled: (iter: Int, rig: Rig) -> Unit,
    ) = runConcurrencyStress { stage ->
        CollectorThread().use { collectorThread ->
            var ran = 0
            repeat(ROSTER_ITERATIONS) { iter ->
                RealThreadTestScope(collectorThread.dispatcher).use { seamScope ->
                    val delegate = FakeSeam(me, setOf(me, ann))
                    val rig = Rig(delegate, FlakyLifecycleSeam(delegate, seamScope))
                    stage.at("iter=$iter") { "state=${rig.seam.state.value} peers=${rig.seam.peers.value}" }
                    seamScope.launch {}.join()
                    before(rig)
                    race({ one(rig) }, { other(rig) })
                    seamScope.launch {}.join()
                    settled(iter, rig)
                    ran++
                }
            }
            assertEquals(ROSTER_ITERATIONS, ran)
        }
    }

    private suspend fun race(vararg racers: () -> Unit) = coroutineScope {
        val go = CompletableDeferred<Unit>()
        val running = racers.map { racer -> async(Dispatchers.Default) { go.await(); racer() } }
        go.complete(Unit)
        running.awaitAll()
    }

    private companion object {
        val me = PeerId("me")
        val ann = PeerId("ann")
        val late = PeerId("late")

        /** Without the fix, the slowest of the arms that use it has needed up to 1,700 to fail. */
        const val ROSTER_ITERATIONS = 20_000

        /** That late write is rare: without the fix it came about once in a million. */
        const val WEAVES = 10_000_000

        /**
         * Enough hammered seams that a check-then-set loses at least one race early; the reverted
         * arm reds in the first handful of iterations, so the count is headroom, not the mechanism.
         * Lower than [SeamStateGateLatchCapabilityConcurrencyTest]'s because each iteration here
         * builds a whole seam, a scope and a collector rather than one gate.
         */
        const val ITERATIONS = 1000
        const val FLAPPERS = 4
        const val FLAPS_PER_FLAPPER = 100
    }
}
