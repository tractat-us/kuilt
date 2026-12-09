@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.core

/**
 * A transport's self-report: the [roles] it plays and whether its fabric is
 * usable now ([availability]). Produced pre-connect by [Loom.capability] and
 * live per-session by [Seam.capability].
 */
public data class TransportCapability(
    public val roles: Set<TransportRole>,
    public val availability: FabricAvailability,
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
