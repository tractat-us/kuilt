package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * What a fabric with many links says of itself, for the mesh over it to repeat in [Seam.capability]. The rest of that is worked out from
 * the links.
 *
 * @property roles as [TransportCapability.roles].
 * @property availability whether the fabric can be used right now. For one that watches the network, it changes while the session lives.
 * @property watchesPath whether [availability] follows the network path.
 */
public class FabricStanding(
    public val roles: Set<TransportRole>,
    public val availability: FabricAvailability,
    public val watchesPath: Claim,
) {
    override fun toString(): String = "FabricStanding(roles=$roles, availability=$availability, watchesPath=$watchesPath)"
}

/**
 * The mesh for **a fabric that finds and connects its peers by itself**, as a radio does. It starts with nobody. You give it each
 * [Connection] through [Mesh.addLink] as it opens, whoever dialled, and it does the rest: who is there, which of two links to a peer stays,
 * order, slow peers, and peers that come back. You keep the discovery, the dialling, and when to dial again.
 *
 * It is a [peerMesh] in everything else, and it differs from one in this:
 *
 *  - **[whenEmpty] is yours to choose.** [EmptyRoster.Waits] is a session that anyone may come back to: [SeamState.Weaving] whenever nobody is
 *    there. [EmptyRoster.WaitsThenEnds] waits for the first peer, and is over when the last one leaves.
 *  - **[fabric] speaks for the fabric** in [Seam.capability], and may change at any time.
 *
 * **What to do after each [Mesh.addLink]** is in its answer, [AddedLink]. It also throws when a link does not open. Dial again then, with a
 * back-off that has some chance in it: both ends may be dialling.
 *
 * **It does not close by itself when the fabric is switched off.** Call [Seam.close] then.
 *
 * @param selfId this peer's id.
 * @param fabric what the fabric says of itself. It is followed until the mesh ends.
 * @param whenEmpty what it means that nobody else is there.
 * @param dispatcher where the mesh's own coroutines run.
 * @param random the source of the draws that break a tie between two links.
 * @param policy what happens to frames that the app is too slow for.
 * @param admission asked for each link, as for a [peerMesh].
 * @param limits how long the mesh waits and how much it holds. See [MeshLimits].
 * @param largestFrame the largest frame that a link of this fabric carries, if you know it. [Seam.maxPayloadBytes] goes by it while nobody is there,
 *   and by the links once there are some. Without it, the mesh cannot tell until the first link has opened.
 * @param onEvent told of a peer that stalled, a link that was lost, frames that were lost, and a link that another replaced. `kuilt-core`
 *   has no logger, so **write a log line here**. See [MeshEvent].
 * @sample us.tractat.kuilt.core.fabric.sampleFabricMesh
 */
public fun fabricMesh(
    selfId: PeerId,
    fabric: StateFlow<FabricStanding>,
    whenEmpty: EmptyRoster,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    limits: MeshLimits = MeshLimits(),
    largestFrame: Int? = null,
    onEvent: (MeshEvent) -> Unit = {},
): Mesh = buildFabricMesh(selfId, fabric, whenEmpty, dispatcher, random, policy, admission, limits, largestFrame, onEvent)
