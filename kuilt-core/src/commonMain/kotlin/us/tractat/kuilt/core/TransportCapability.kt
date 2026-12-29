@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures

/**
 * What a fabric is, whether it is usable now, and what it promises: said before a connection by [Loom.capability],
 * and for one session by [Seam.capability].
 *
 * **A loom's three claims are a floor.** It says [Claim.Yes] only where every seam it weaves will, once that seam
 * has a link. A seam may then say more, such as that this one is encrypted. A seam over other seams, or over
 * several links, says the least that any of them does, [features] included, and the furthest [reach].
 *
 * @property roles what the fabric is for.
 * @property availability whether it is usable now, or cannot tell.
 * @property encrypted whether somebody on the way is kept from reading and from changing what is sent.
 * @property confirmsFlush whether [Seam.flush] can answer [FlushOutcome.Drained]. A no from a seam means it never does, and one from a
 *   loom that it can't promise it for every session.
 * @property watchesPath whether [availability] follows the device's network path. A no means that it stays as it is,
 *   or, over several links, that one of them is not followed.
 * @property reach how frames get to the peers.
 * @property features for each [us.tractat.kuilt.core.fabric.LinkFeature], whether this end offers it. A peer may still
 *   lack it, unless it is [us.tractat.kuilt.core.fabric.FeatureSupport.Native].
 */
public data class TransportCapability(
    public val roles: Set<TransportRole>,
    public val availability: FabricAvailability,
    public val encrypted: Claim,
    public val confirmsFlush: Claim,
    public val watchesPath: Claim,
    public val reach: Reach,
    public val features: LinkFeatures,
    /**
     * Whether a link this loom weaves proves a device key to a hub that admits an announced peer id
     * only when it is keyed under that key: the key's `did:key`, a `/`, and a label. A hub link loom
     * the app declared keyed says `true`, and so does a loom that only multiplexes such a link. Every
     * other loom says `false`, the default: its ids are whatever the caller chose.
     *
     * A room reads it before it weaves, to know which form of its own peer id to present, so this is
     * a pre-connect declaration about the loom. A seam's live [Seam.capability] leaves it `false`:
     * by the time a seam exists, its id has been chosen.
     */
    @IntroducedAt("0.7.9") public val keyedPeerIds: Boolean = false,
    /**
     * How far an id a room derives from its key reaches over this loom: [DerivedIdScope.PerRoom], the
     * default and every peer fabric's, or [DerivedIdScope.PerHub] for a hub link the app declared so.
     * A composite is always per room: a ply it attaches while a room is live may be a peer fabric.
     *
     * Like [keyedPeerIds], a pre-connect declaration the room reads before it weaves; a seam's live
     * [Seam.capability] leaves it [DerivedIdScope.PerRoom].
     */
    @IntroducedAt("0.7.9") public val derivedIdScope: DerivedIdScope = DerivedIdScope.PerRoom,
)

/**
 * This capability as a seam over it says it, with [transform] applied to each reading. It holds no copy and no
 * coroutine, so it cannot lag. Readings that come out equal are not repeated.
 */
public fun StateFlow<TransportCapability>.mapCapability(
    transform: (TransportCapability) -> TransportCapability,
): StateFlow<TransportCapability> = CapabilityView(this, transform)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class CapabilityView(
    private val source: StateFlow<TransportCapability>,
    private val transform: (TransportCapability) -> TransportCapability,
) : StateFlow<TransportCapability> {
    override val value: TransportCapability get() = transform(source.value)
    override val replayCache: List<TransportCapability> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<TransportCapability>): Nothing {
        source.map(transform).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}
