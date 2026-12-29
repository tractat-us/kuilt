@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import kotlin.random.Random
import kotlin.time.Duration

/** As the other one, for a peer that has counted nothing yet. */
internal suspend fun TestScope.testMesh(
    id: String,
    random: Random = Random(0),
    endsWithItsLastPeer: Boolean = false,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    connections: List<Connection> = emptyList(),
    onDisplacement: (MeshDisplacement) -> Unit = {},
    maxQueuedBytes: Int = DEFAULT_MESH_MAX_QUEUED_BYTES,
    stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
): Mesh = testMesh(LinkMemory(PeerId(id)), random, endsWithItsLastPeer, policy, connections, onDisplacement, maxQueuedBytes, stallBound, admission)

/**
 * A mesh of [connections] whose links read the test's virtual time as well. With [hubMesh] or [peerMesh] they read the machine's clock
 * too, and a limit of theirs can be up a little early.
 *
 * It is closed when the test is over. A seam that a failing test leaves open could keep the test's clock running for ever.
 *
 * @param endsWithItsLastPeer `true` for a [peerMesh], `false` for a [hubMesh].
 */
internal suspend fun TestScope.testMesh(
    memory: LinkMemory,
    random: Random = Random(0),
    endsWithItsLastPeer: Boolean = false,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    connections: List<Connection> = emptyList(),
    onDisplacement: (MeshDisplacement) -> Unit = {},
    maxQueuedBytes: Int = DEFAULT_MESH_MAX_QUEUED_BYTES,
    stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
): Mesh = buildMesh(
    memory, connections, StandardTestDispatcher(testScheduler), random, policy, admission,
    latchTornWhenDrained = endsWithItsLastPeer, DEFAULT_MESH_DRAIN_BOUND, DEFAULT_MESH_ORDERING_HOLD_CAPACITY, onDisplacement,
    stallBound, onLinkNotOpened = { _, _ -> }, testScheduler.timeSource, maxQueuedBytes,
).also { mesh ->
    // Undispatched, so that it is there however early the test ends.
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { mesh.close() }
        }
    }
}
