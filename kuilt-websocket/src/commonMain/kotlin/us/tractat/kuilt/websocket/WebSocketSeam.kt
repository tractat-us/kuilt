@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.websocket

import io.ktor.websocket.DefaultWebSocketSession
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.identified
import kotlin.coroutines.CoroutineContext

/**
 * A 2-peer [Seam] backed by a raw Ktor [DefaultWebSocketSession].
 *
 * Works for both the client path ([io.ktor.client.plugins.websocket.DefaultClientWebSocketSession])
 * and the server path ([io.ktor.server.websocket.DefaultWebSocketServerSession]) — both
 * extend [DefaultWebSocketSession].
 *
 * The seam itself is the shared [identified] 2-peer fabric; this factory only adapts the
 * Ktor session into a [WebSocketConnection], supplies the known identities, and layers the live
 * [Seam.capability] view on top. The receive loop, outbound serialization, sequence numbering and
 * single-shot teardown all live in `identified`.
 *
 * **Wire format:** byte-transparent. Each binary WebSocket frame's payload is delivered
 * verbatim as the [us.tractat.kuilt.core.Swatch]'s logical bytes; no framing prefix, no in-band
 * handshake (see [WebSocketConnection]).
 *
 * **PeerId discovery:** both [selfId] and [remoteId] are supplied at construction time by
 * the calling factory. Identity is exchanged out of band — the client passes its [PeerId]
 * in the URL query (`?peer=<id>`), and the server's [PeerId] is part of the
 * [WebSocketAdvertisement].
 *
 * @param dispatcher Scheduling scope for the seam's read/write loops. `identified` is
 *   thread-safe via atomics, so this is purely a scheduler — the Looms default it to
 *   `Dispatchers.Default.limitedParallelism(1)`.
 * @param roles The fabric's static [TransportRole] set, supplied by the calling loom. Unlike
 *   `:kuilt-nearby`, these do **not** narrow with the live signal: a WebSocket relay is a
 *   `ServerRelay`/`Data` fabric whether or not the radio is up, and "what is this fabric" is a
 *   different question from "can it be used right now" (#1712).
 * @param connectivity The live reachability observer whose readings become
 *   [TransportCapability.availability]. Defaults, at the loom, to [UnobservedConnectivity].
 * @param policy Governs the seam inbox's capacity and overflow behaviour, forwarded verbatim to
 *   [identified]. Until #2686 this parameter did not exist and `identified` was called without
 *   one, so every WebSocket seam's inbox was hard-wired to [DeliveryPolicy.Reliable] and a
 *   `policy` knob on a WebSocket loom would have been an argument accepted and then ignored —
 *   the failure the #1430 shape convention exists to prevent. The bound stops at the seam: the
 *   Ktor session's own frame channel one hop below is not governed by it.
 */
internal fun WebSocketSeam(
    selfId: PeerId,
    remoteId: PeerId,
    session: DefaultWebSocketSession,
    dispatcher: CoroutineContext,
    roles: Set<TransportRole>,
    connectivity: ConnectivityObserver,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
): Seam {
    val link = identified(WebSocketConnection(session), selfId, remoteId, dispatcher, policy)
    // A link's own claims are fixed for its life, so one reading of them does.
    val said = link.capability.value.copy(roles = roles, watchesPath = connectivity.watchesPath())
    return ObservedCapabilitySeam(link, ReachabilityCapability(connectivity.reachability, said))
}

/**
 * What a WebSocket loom says before it has a session to ask. The two claims it cannot make for every session are
 * a no here, and a session's own answer may be better.
 */
internal fun webSocketCapability(
    roles: Set<TransportRole>,
    watchesPath: Claim,
    features: LinkFeatures = LinkFeatures.none("this fabric does not open its links with the shared layer (#4572)"),
): TransportCapability =
    TransportCapability(
        roles = roles,
        availability = FabricAvailability.Available,
        encrypted = Claim.No("only the address that the client dials says whether a link is encrypted"),
        confirmsFlush = Claim.No("that depends on the HTTP engine under the session"),
        watchesPath = watchesPath,
        reach = Reach.DIRECT,
        features = features,
    )

internal fun ConnectivityObserver.watchesPath(): Claim =
    if (this === UnobservedConnectivity) Claim.No("the loom was given no connectivity observer") else Claim.Yes

/**
 * The [identified] 2-peer seam with one member replaced: a live [capability] driven by a platform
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
