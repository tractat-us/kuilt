@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import kotlin.random.Random

/**
 * A mesh of [connections] whose links read the test's virtual time as well. With [hubMesh] or [peerMesh] they read the machine's clock
 * too, and a limit of theirs can be up a little early.
 *
 * @param endsWithItsLastPeer `true` for a [peerMesh], `false` for a [hubMesh].
 */
internal suspend fun TestScope.testMesh(
    id: String,
    random: Random = Random(0),
    endsWithItsLastPeer: Boolean = false,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    connections: List<Connection> = emptyList(),
    onDisplacement: (MeshDisplacement) -> Unit = {},
): Mesh = buildMesh(
    LinkMemory(PeerId(id)), connections, StandardTestDispatcher(testScheduler), random, policy, LinkAdmission.AcceptAll,
    latchTornWhenDrained = endsWithItsLastPeer, DEFAULT_MESH_DRAIN_BOUND, DEFAULT_MESH_ORDERING_HOLD_CAPACITY, onDisplacement,
    DEFAULT_MESH_STALL_BOUND, onLinkNotOpened = { _, _ -> }, testScheduler.timeSource,
)
