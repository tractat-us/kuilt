@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // UnconfinedTestDispatcher — the inline collectors ARE the probe

package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A reader of `peers` and `state` never finds a pair that the seam never held (#4395). There are three: `Weaving` and `Torn` with only itself in
 * `peers`, and `Woven` with somebody else. A weave once returned a seam that had a peer and still said `Weaving`.
 *
 * One collector watches `peers` and another `state`, both on an [UnconfinedTestDispatcher]. So each runs inside the very write that wakes it, and
 * reads the other value there. If a change were two writes, the one woken by the first would read the old half, every time.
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
    fun theFirstRemoteAndWovenBecomeObservableTogether() = nwTest {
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
    fun losingTheLastRemoteAndReformingBecomeObservableTogether() = nwTest {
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
    fun theCollapsedRosterAndTornBecomeObservableTogether() = nwTest {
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
}
