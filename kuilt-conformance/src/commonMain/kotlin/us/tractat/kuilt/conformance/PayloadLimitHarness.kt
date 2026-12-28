package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.session.Room

/**
 * Whether a harness can seat its rooms on a fabric that limits the size of a frame, and, when it
 * cannot, **where that is written down** (#4630).
 *
 * Two arms, as [ReturnFixture] and [PersonaFixture] have, for the same reason: declining has to name
 * the issue that would have to close for the harness to say [Supported], so a gap is declared rather
 * than merely taken (#2306).
 */
public sealed interface PayloadLimitFixture {

    /** The harness can limit its frames: the payload-limit rows run on [harness]. */
    public data class Supported(val harness: PayloadLimitHarness) : PayloadLimitFixture

    /**
     * The harness cannot limit its frames, so whether a payload that fills [Room.maxPayloadBytes]
     * arrives is **unproven** on it, on every route. [trackingUrl] as [ReturnFixture.Unsupported]'s.
     */
    public data class Unsupported(val trackingUrl: String) : PayloadLimitFixture
}

/**
 * The rig behind [RoomConformanceSuite.aPayloadFillingTheBudgetArrivesDirectly] and
 * [RoomConformanceSuite.aPayloadFillingTheBudgetArrivesThroughARelay].
 *
 * The routes are separate because the relayed one is where the fault was: a relay wraps the payload,
 * and a budget that forgets the wrapping holds on a direct route and fails only there (#2958).
 */
public class PayloadLimitHarness(
    /** Seat two members whose fabric carries a frame straight from one to the other. Called at most once. */
    public val direct: suspend () -> LimitedRoute,
    /**
     * Two members of a star. Not defaulted: a harness with no star declares
     * [RelayedRoute.Unsupported] with an issue.
     */
    public val relayed: RelayedRoute,
)

/** Whether a harness has a route whose frames a third member relays, and, when it has none, where that is written down. */
public sealed interface RelayedRoute {

    /**
     * [open] seats two spokes of a star, so what one sends the other goes through the host. The host's
     * frames are held to the same limit as the sender's. Called at most once.
     */
    public class Supported(public val open: suspend () -> LimitedRoute) : RelayedRoute

    /** The harness has no star, so the budget is **unproven** on a relayed route. [trackingUrl] as [ReturnFixture.Unsupported]'s. */
    public data class Unsupported(val trackingUrl: String) : RelayedRoute
}

/**
 * One member sending to another over a fabric that refuses a frame of more than [frameLimit] bytes.
 *
 * The rows wait for the two rooms to see each other, and leave both at the end. Everything else the
 * harness builds, a star's host among it, ends with the test's own scope.
 *
 * **The limit has to be enforced, not only published.** A fabric that carries an oversize frame anyway
 * lets a budget that is too large pass.
 *
 * Choose a [frameLimit] that is not within a few hundred bytes above 256 or 65,536. A relay's length
 * prefix grows there, so the overhead a refusal reports can differ by a few bytes from the overhead of
 * the largest payload that fits, and a correct room could fail the exactness check.
 */
public class LimitedRoute(
    public val sender: Room,
    public val receiver: Room,
    /** The largest frame the fabric under [sender] carries: what its [us.tractat.kuilt.core.Seam.maxPayloadBytes] publishes. */
    public val frameLimit: Int,
    /**
     * The peers the fabric under [sender] reaches itself, its [us.tractat.kuilt.core.Seam.peers] now.
     * The rows read the route off it: [receiver] is in it on a direct route and missing on a relayed one.
     */
    public val senderReaches: () -> Set<PeerId>,
)
