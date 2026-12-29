@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.websocket

import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.core.fabric.openOn
import kotlin.coroutines.CoroutineContext

/**
 * Open [link] with the far end, and weave a 2-peer [Seam] over it. Both ends of a WebSocket session come through here.
 *
 * The greeting, the pacing and the seam are the shared link layer's ([greeted]). This adds the id that the far end must
 * have, and the live [Seam.capability].
 *
 * **Wire format:** each binary WebSocket message is one frame of `docs/tcp-wire.md`, without the length prefix, which a
 * WebSocket does not need. The first is a `Hello`. Where both ends offer to pace the link, sections 2 and 8 of that page
 * say what follows.
 *
 * It throws what [greeted] throws, and cuts the link on every way out without a seam.
 *
 * @param remoteId Who the far end has to be. A client was told by its [WebSocketAdvertisement]. The server has read it
 *   in the client's Hello already.
 * @param dispatcher Runs the seam's loops, and the greeting's time limit is on its clock.
 * @param roles The fabric's static [TransportRole] set, supplied by the calling loom. Unlike
 *   `:kuilt-nearby`, these do **not** narrow with the live signal: a WebSocket relay is a
 *   `ServerRelay`/`Data` fabric whether or not the radio is up, and "what is this fabric" is a
 *   different question from "can it be used right now" (#1712).
 * @param connectivity The live reachability observer whose readings become
 *   [TransportCapability.availability]. Defaults, at the loom, to [UnobservedConnectivity].
 * @param policy Governs the seam inbox's capacity and overflow behaviour. On a link that is not paced the bound stops at
 *   the seam: the Ktor session's own frame channel one hop below is not governed by it.
 */
@OptIn(CoreInternalApi::class)
internal suspend fun WebSocketSeam(
    selfId: PeerId,
    remoteId: PeerId,
    link: Connection,
    dispatcher: CoroutineContext,
    roles: Set<TransportRole>,
    connectivity: ConnectivityObserver,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    settings: LinkSettings = LinkSettings(),
): Seam {
    val seam = link.openOn(dispatcher) { greeted(link, selfId, remoteId, dispatcher, roles, policy, settings) }
    // A link's own claims are fixed for its life, so one reading of them does.
    val said = seam.capability.value.copy(watchesPath = connectivity.watchesPath())
    return ObservedCapabilitySeam(seam, ReachabilityCapability(connectivity.reachability, said))
}

/** What a session of two shares with its far end. A mesh says its own. */
internal fun sessionOfTwoFeatures(): LinkFeatures = LinkFeatures.of { feature ->
    when (feature) {
        Paced -> FeatureSupport.Shared
        Replaceable -> FeatureSupport.None("a session of two has one link")
    }
}

/**
 * What a WebSocket loom says before it has a session to ask. The two claims it cannot make for every session are
 * a no here, and a session's own answer may be better.
 *
 * @param confirmsFlush a yes from a mesh, whose links are all [Paced].
 */
internal fun webSocketCapability(
    roles: Set<TransportRole>,
    watchesPath: Claim,
    features: LinkFeatures,
    confirmsFlush: Claim = Claim.No("that takes a far end that reports what it has read, or an HTTP engine that can tell"),
): TransportCapability =
    TransportCapability(
        roles = roles,
        availability = FabricAvailability.Available,
        encrypted = Claim.No("only the address that the client dials says whether a link is encrypted"),
        confirmsFlush = confirmsFlush,
        watchesPath = watchesPath,
        reach = Reach.DIRECT,
        features = features,
    )

internal fun ConnectivityObserver.watchesPath(): Claim =
    if (this === UnobservedConnectivity) Claim.No("the loom was given no connectivity observer") else Claim.Yes

/**
 * The [greeted] 2-peer seam with one member replaced: a live [capability] driven by a platform
 * connectivity observer instead of the `Unknown` a bare link says (#1725).
 *
 * Delegation rather than a hand-written forwarder so that a member added to [Seam] later is carried
 * through automatically and cannot be silently dropped here.
 */
private class ObservedCapabilitySeam(
    inner: Seam,
    override val capability: StateFlow<TransportCapability>,
) : Seam by inner

/**
 * A scope-free view of [source] as the seam's [TransportCapability] — what the link [said]
 * with the observer's latest reading as the availability.
 *
 * Scope-free is the point: a seam that owned a coroutine to pump this would have to cancel it on
 * tear, and a missed cancellation would freeze `capability` at a stale value forever (the class of
 * bug `CompositeSeam`'s single-writer machinery exists to kill). With no scope there is no pump and
 * nothing to leak — reads and collections go straight through to the observer, which owns the only
 * lifecycle. Mirrors `:kuilt-core`'s internal `MappedStateFlow`, which is not visible here.
 *
 * Valid as a [StateFlow] because [NetworkReachability.toAvailability] is injective over the four
 * inputs, so conflation and distinct-until-changed survive the mapping.
 */
private class ReachabilityCapability(
    private val source: StateFlow<NetworkReachability?>,
    private val said: TransportCapability,
) : StateFlow<TransportCapability> {

    private fun capabilityOf(reachability: NetworkReachability?): TransportCapability =
        said.copy(availability = reachability.toAvailability())

    override val value: TransportCapability get() = capabilityOf(source.value)

    override val replayCache: List<TransportCapability> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<TransportCapability>): Nothing {
        source.collect { collector.emit(capabilityOf(it)) }
    }
}
