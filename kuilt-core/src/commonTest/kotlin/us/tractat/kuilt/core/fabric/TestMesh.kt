@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random

/** As the other one, for a peer that has counted nothing yet. */
internal suspend fun TestScope.testMesh(
    id: String,
    random: Random = Random(0),
    endsWithItsLastPeer: Boolean = false,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    connections: List<Connection> = emptyList(),
    onEvent: (MeshEvent) -> Unit = {},
    limits: MeshLimits = MeshLimits(),
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    context: CoroutineContext = EmptyCoroutineContext,
): Mesh = testMesh(PeerId(id), random, endsWithItsLastPeer, policy, connections, onEvent, limits, admission, context)

/**
 * A mesh of [connections] whose links read the test's virtual time as well. With [hubMesh] or [peerMesh] they read the machine's clock
 * too, and a limit of theirs can be up a little early.
 *
 * It is closed when the test is over. A seam that a failing test leaves open could keep the test's clock running for ever.
 *
 * @param endsWithItsLastPeer `true` for a [peerMesh], `false` for a [hubMesh].
 * @param context what the mesh's own coroutines have beside the test's dispatcher.
 */
internal suspend fun TestScope.testMesh(
    selfId: PeerId,
    random: Random = Random(0),
    endsWithItsLastPeer: Boolean = false,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    connections: List<Connection> = emptyList(),
    onEvent: (MeshEvent) -> Unit = {},
    limits: MeshLimits = MeshLimits(),
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    context: CoroutineContext = EmptyCoroutineContext,
): Mesh = buildMesh(
    selfId, connections, StandardTestDispatcher(testScheduler) + context, random, policy, admission,
    whenEmpty = if (endsWithItsLastPeer) EmptyRoster.Ends(CloseReason.RemoteRequested) else EmptyRoster.SaysNothing, limits, onEvent, onLinkNotOpened = { _, _ -> }, testScheduler.timeSource,
).also { closeWhenOver(it) }

/** As [testMesh], for a [fabricMesh]. */
internal fun TestScope.testFabricMesh(
    selfId: PeerId,
    fabric: StateFlow<FabricStanding>,
    whenEmpty: EmptyRoster,
    limits: MeshLimits = MeshLimits(),
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    largestFrame: Int? = null,
    onEvent: (MeshEvent) -> Unit = {},
): Mesh = buildFabricMesh(
    selfId, fabric, whenEmpty, StandardTestDispatcher(testScheduler), Random(0), policy, LinkAdmission.AcceptAll,
    limits, largestFrame, onEvent, testScheduler.timeSource,
).also { closeWhenOver(it) }

private fun TestScope.closeWhenOver(mesh: Mesh) {
    // Undispatched, so that it is there however early the test ends.
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { mesh.close() }
        }
    }
}
