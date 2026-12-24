package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A late add cannot un-tear an [NwSeam] (#4395).
 *
 * A torn seam's membership reads `peers == { selfId }`, so a live write that took the roster from it and
 * added a remote would publish `Woven` over `Torn`. `publishLiveLocked` refuses that twice: on the
 * `closed` flag and on the `Torn` value itself. Each is enough alone once the seam is torn, which is what
 * this pins: it reds only when both are gone.
 *
 * ### Why a rig hook, and why it is deterministic
 * The real late add is a receive loop resolving a `Hello` after the latch, which only real threads can
 * schedule (`NwSeamConcurrencyTest`, behind `-Pconcurrency.stress.tests=true`). Under a test dispatcher
 * `close()` runs from the latch through its teardown with no suspension between, and the scope it
 * cancels takes the receive loops with it. So [NwSeam.addRemotePeerForGuardRig] runs the same
 * `addRemotePeer` under the same lock, at a moment the test chooses: after the close.
 *
 * The live arm is the rig's receipt. A hook that did nothing would leave a torn seam torn and pass, so
 * the same hook must first be seen to add a peer and weave a live seam.
 */
class NwSeamLiveAfterTornTest {

    private fun TestScope.loneSeam(id: String): NwSeam {
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-$id", serviceName = "svc-$id")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        return NwSeam(PeerId(id), api, scope, Random(0), DeliveryPolicy.Reliable)
    }

    @Test
    fun theRigAddsAPeerToALiveSeam() = runTest(StandardTestDispatcher()) {
        val seam = loneSeam("self")
        val before = seam.state.value
        seam.addRemotePeerForGuardRig(PeerId("remote"))
        val after = seam.membership.value
        seam.close()

        assertAll(
            { assertEquals(SeamState.Weaving, before, "rig: the seam starts alone") },
            { assertEquals(setOf(PeerId("self"), PeerId("remote")), after.peers, "the rig must reach the add path") },
            { assertEquals(SeamState.Woven, after.state, "an add to a live seam weaves it") },
        )
    }

    @Test
    fun aLateAddLeavesATornSeamTorn() = runTest(StandardTestDispatcher()) {
        val seam = loneSeam("self")
        seam.close()
        val torn = seam.state.value
        seam.addRemotePeerForGuardRig(PeerId("late"))
        val after = seam.membership.value

        assertAll(
            { assertIs<SeamState.Torn>(torn, "rig: the seam must be torn before the late add") },
            { assertIs<SeamState.Torn>(after.state, "a late add must not publish a live state over Torn") },
            { assertEquals(setOf(PeerId("self")), after.peers, "a late add must not put a remote in a torn roster") },
        )
    }
}
