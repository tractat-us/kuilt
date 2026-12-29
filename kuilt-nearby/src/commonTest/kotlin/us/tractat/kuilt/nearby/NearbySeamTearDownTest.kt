@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How a [NearbySeam] ends: by [NearbySeam.close], and when the radio says that its peer has gone. What the mesh does then, the order of the
 * roster and the state among it, is in `:kuilt-core`'s `RosterGateTest` and in [NearbyConformanceTest].
 */
class NearbySeamTearDownTest {

    private val self = PeerId("self")
    private val remote = PeerId("remote")

    private suspend fun TestScope.woven(advertiserRetired: Job = Job().apply { complete() }): SeamRig =
        SeamRig(this, self, advertiserRetired = advertiserRetired).also {
            it.meet(ENDPOINT, remote)
            assertIs<SeamState.Woven>(it.seam.state.value, "rig: the seam has its peer")
        }

    @Test
    fun aPeerThatLeavesEndsTheSeamAndCompletesIncoming() = nearbyTest {
        val rig = woven()
        val incoming = async { rig.seam.incoming.toList() }
        runCurrent()

        rig.api.disconnects.tell(EndpointDisconnected(ENDPOINT))
        advanceTimeBy(NearbySeam.LAST_PAYLOADS + 1.milliseconds)

        assertAll(
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.seam.state.value) },
            { assertEquals(setOf(self), rig.seam.peers.value) },
            { assertTrue(incoming.isCompleted, "incoming must complete, not go quiet") },
            { assertFalse(rig.scope.coroutineContext.job.isActive, "and nothing of it listens any more") },
            { assertEquals(emptyList(), rig.api.disconnected, "nobody hangs up on an endpoint that has gone: its id may be another's by now") },
        )
        incoming.cancel()
    }

    /** The radio reports the end on another stream than the payloads, so it can be seen first. */
    @Test
    fun theLastPayloadsOfAPeerThatLeavesAreDelivered() = nearbyTest {
        val rig = woven()
        val incoming = async { rig.seam.incoming.toList().map { it.toByteArray().decodeToString() } }
        rig.phone.isHeld = true
        val before = rig.phone.said.size
        rig.phone.say("last words")
        runCurrent()
        val lastWords = rig.phone.said.drop(before)
        assertTrue(lastWords.isNotEmpty(), "rig: they are on their way")

        rig.api.disconnects.tell(EndpointDisconnected(ENDPOINT))
        runCurrent()
        lastWords.forEach { rig.api.payloads.tell(PayloadReceived(ENDPOINT, it)) }
        advanceTimeBy(NearbySeam.LAST_PAYLOADS + 1.milliseconds)

        assertEquals(listOf("last words"), incoming.await())
    }

    /** One radio serves every session of a process, so each hears of the others' endpoints. */
    @Test
    fun anotherEndpointsEndIsNotThisSeams() = nearbyTest {
        val rig = woven()

        rig.api.disconnects.tell(EndpointDisconnected("ep-other"))
        advanceTimeBy(1.seconds)

        assertIs<SeamState.Woven>(rig.seam.state.value)
        rig.seam.close()
    }

    /** Every refusal of a send is a [SeamTorn] from the moment that the state says so, and there is no moment before that (#3048). */
    @Test
    fun aSendAfterCloseIsRefusedAsSeamTorn() = nearbyTest {
        val rig = woven()
        rig.api.hangUpGate = CompletableDeferred()

        val closing = launch { rig.seam.close() }
        runCurrent()
        assertFalse(closing.isCompleted, "rig: the radio is still hanging up")
        val state = rig.seam.state.value

        assertAll(
            { assertIs<SeamState.Torn>(state) },
            { assertEquals(setOf(self), rig.seam.peers.value) },
        )
        assertFailsWith<SeamTorn> { rig.seam.broadcast(byteArrayOf(1)) }
        assertFailsWith<SeamTorn> { rig.seam.sendTo(remote, byteArrayOf(1)) }
        rig.api.hangUpGate?.complete(Unit)
    }

    /** What runs for a seam ends with it. When it does, the seam already says that it is over, so nothing sees one that looks well (#3048). */
    @Test
    fun theSeamIsTornBeforeWhatRunsForItEnds() = nearbyTest {
        val rig = woven()
        val seen = mutableListOf<SeamState>()
        Job(rig.scope.coroutineContext.job).invokeOnCompletion { seen += rig.seam.state.value }

        rig.seam.close()

        assertIs<SeamState.Torn>(seen.single())
    }

    /** A link left up would outlive the session, and so would an advertiser. */
    @Test
    fun closeHangsUpAndWaitsForTheAdvertiserEvenIfItsCallerIsCancelled() = nearbyTest {
        val advertiserRetired = Job()
        val rig = woven(advertiserRetired)
        val hangUp = CompletableDeferred<Unit>()
        rig.api.hangUpGate = hangUp

        val closing = launch { rig.seam.close() }
        runCurrent()
        val cancelling = launch { closing.cancelAndJoin() }
        runCurrent()
        assertFalse(closing.isCompleted, "it must not return while the radio is still hanging up")
        hangUp.complete(Unit)
        runCurrent()
        assertFalse(closing.isCompleted, "nor while its advertising is still up")
        advertiserRetired.complete()
        cancelling.join()

        assertEquals(listOf(ENDPOINT), rig.api.disconnected)
    }

    private companion object {
        const val ENDPOINT = "ep-remote"
    }
}
