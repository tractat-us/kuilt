@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // UnconfinedTestDispatcher — the inline collectors ARE the probe

package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An [NwSeam]'s `peers` and `state` are never observable in a combination the seam never held (#4395).
 *
 * The combinations it can hold are three: `Weaving` with only itself in `peers`, `Woven` with at least
 * one remote, and `Torn` with only itself. CI read a fourth: `NwLoom.weave` returned a seam with a
 * remote in `peers` that still read `Weaving`, because the roster and the lifecycle were two
 * `StateFlow` writes and a reader on another thread landed between them.
 *
 * ### The probe, and why it is deterministic
 * Two collectors, one on `peers` and one on `state`, run on an [UnconfinedTestDispatcher], so each
 * resumes **inline** inside the write that woke it (the rig `NwCloseCollapseOrderTest` measured
 * 200 of 200). Each records the value it was woken with beside the OTHER flow's `value` read at that
 * instant. If the two halves of a transition are two writes, the collector woken by the first one
 * reads the second half's old value, every time — so a two-write seam is red on every run, not on
 * an unlucky one, and a single repetition is the whole verdict. Reading `value` takes no lock, so
 * the inline read cannot deadlock against the seam's `lock` the write is under.
 *
 * ### One test per transition, each asserting it happened
 * The three ways the pair changes — the first remote arriving, the last remote leaving, and the
 * close — are written by three different paths in [NwSeam], so each is its own test and its own red.
 * Each asserts its rig reached the transition: a probe that never saw the after-state cannot fail.
 */
class NwPeersStatePairTest {

    private class Observed(val peers: Set<PeerId>, val state: SeamState) {
        override fun toString(): String = "(peers=${peers.map { it.value }}, state=$state)"
    }

    private class Rig(val scope: TestScope) {
        val radio = FakeNwRadio()
        val ids = List(2) { PeerId("peer-$it") }
        val apis = List(2) { FakeNwApi(radio, deviceId = "dev-$it", serviceName = "svc-$it") }
        val seams = List(2) {
            NwSeam(ids[it], apis[it], scope.seamScope(), Random(it.toLong()), DeliveryPolicy.Reliable)
        }

        /** Every pair the probes on `seams[0]` were woken with, in the order they were woken. */
        val observed = mutableListOf<Observed>()

        init {
            with(scope) {
                // Single-collection (ADR-034), on a scope the seam's own teardown does not cancel.
                for (seam in seams) {
                    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { } }
                }
                val probed = seams[0]
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    probed.peers.collect { peers -> observed += Observed(peers, probed.state.value) }
                }
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    probed.state.collect { state -> observed += Observed(probed.peers.value, state) }
                }
                testScheduler.runCurrent()
            }
        }

        fun weave() {
            with(scope) {
                for (i in 0..1) {
                    for (j in 0..1) {
                        if (i != j) {
                            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                apis[i].connect(NwEndpoint(id = "ep-dev-$j", serviceName = "svc-$j"))
                            }
                        }
                    }
                }
                pumpUntil { seams.all { it.peers.value.size == 2 } }
            }
        }

        /** The pairs observed since [mark]. */
        fun since(mark: Int): List<Observed> = observed.drop(mark)

        /** Those of [pairs] the seam never held: anything else was read between two writes. */
        fun notHeld(pairs: List<Observed>): List<Observed> = pairs.filterNot { it.isHeldBy(ids[0]) }

        /** The three combinations an [NwSeam] can hold. */
        private fun Observed.isHeldBy(selfId: PeerId): Boolean = when (state) {
            is SeamState.Weaving -> peers == setOf(selfId)
            is SeamState.Woven -> selfId in peers && peers.size > 1
            is SeamState.Torn -> peers == setOf(selfId)
        }
    }

    @Test
    fun theFirstRemoteAndWovenBecomeObservableTogether() = runTest(StandardTestDispatcher()) {
        val rig = Rig(this)
        val mark = rig.observed.size
        rig.weave()
        val during = rig.since(mark)
        val notHeld = rig.notHeld(during)
        rig.seams.forEach { it.close() }

        assertAll(
            {
                assertTrue(
                    during.any { it.state is SeamState.Woven && it.peers.size == 2 },
                    "rig: the probes must see the seam woven with its remote, or nothing was probed: $during",
                )
            },
            {
                assertEquals(
                    emptyList(),
                    notHeld.map { it.toString() },
                    "a reader woken by the first remote must not read Weaving beside it (#4395); every " +
                        "pair observed: $during",
                )
            },
        )
    }

    @Test
    fun losingTheLastRemoteAndReformingBecomeObservableTogether() = runTest(StandardTestDispatcher()) {
        val rig = Rig(this)
        rig.weave()
        val wovenBefore = rig.seams[0].state.value
        val mark = rig.observed.size
        // The remote goes away cleanly: seams[0] sees its connection close and evicts its last remote,
        // which re-forms it to Weaving rather than tearing it (#1513).
        rig.seams[1].close()
        pumpUntil { rig.seams[0].peers.value.size == 1 }
        val during = rig.since(mark)
        val notHeld = rig.notHeld(during)
        rig.seams[0].close()

        assertAll(
            { assertEquals(SeamState.Woven, wovenBefore, "rig: the seam must be woven before its remote leaves") },
            {
                assertTrue(
                    during.any { it.state is SeamState.Weaving && it.peers == setOf(rig.ids[0]) },
                    "rig: the probes must see the seam re-form to Weaving alone, or nothing was probed: $during",
                )
            },
            {
                assertEquals(
                    emptyList(),
                    notHeld.map { it.toString() },
                    "a reader woken by the last remote leaving must not read Woven beside an empty roster, " +
                        "nor the old roster beside Weaving (#4395); every pair observed: $during",
                )
            },
        )
    }

    @Test
    fun theCollapsedRosterAndTornBecomeObservableTogether() = runTest(StandardTestDispatcher()) {
        val rig = Rig(this)
        rig.weave()
        val wovenBefore = rig.seams[0].state.value
        val mark = rig.observed.size
        rig.seams[0].close()
        val during = rig.since(mark)
        val notHeld = rig.notHeld(during)
        rig.seams[1].close()

        assertAll(
            { assertEquals(SeamState.Woven, wovenBefore, "rig: the seam must be woven before it closes") },
            {
                assertTrue(
                    during.any { it.state is SeamState.Torn },
                    "rig: the probes must see Torn, or nothing was probed: $during",
                )
            },
            {
                assertEquals(
                    emptyList(),
                    notHeld.map { it.toString() },
                    "a reader woken by the close must not read Woven beside the collapsed roster (#4395); " +
                        "every pair observed: $during",
                )
            },
        )
    }

    private companion object {
        fun TestScope.seamScope(): CoroutineScope =
            CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

        /** Bounded pump — never `advanceUntilIdle()`, whose idle state these re-arming loops never reach. */
        fun TestScope.pumpUntil(maxPumps: Int = 500, cond: () -> Boolean): Boolean {
            repeat(maxPumps) {
                if (cond()) return true
                testScheduler.runCurrent()
            }
            return cond()
        }
    }
}
