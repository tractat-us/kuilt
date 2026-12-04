package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.session.RoomFactory

/**
 * Whether a harness can make a room act as a persona — and, when it cannot, **where that is written
 * down** (personas Task 5.2).
 *
 * The same two-armed shape as [ReturnFixture], for the same reason: declining has to name the issue
 * that would have to close for the harness to say [Supported], so a gap is declared rather than
 * merely taken (#2306).
 */
public sealed interface PersonaFixture {

    /** The harness can build rooms acting as a persona: the persona rows run on [harness]. */
    public data class Supported(val harness: PersonaHarness) : PersonaFixture

    /**
     * The harness cannot make a room act as a persona, so whether every member sees a member's
     * persona is **unproven** on it. [trackingUrl] as [ReturnFixture.Unsupported]'s.
     */
    public data class Unsupported(val trackingUrl: String) : PersonaFixture
}

/**
 * The rig behind [RoomConformanceSuite]'s persona rows: a host, rooms acting as their devices, and
 * rooms acting as one persona, all on one fabric.
 *
 * Every room [deviceFactory] makes is a **device of its own**, as
 * [RoomConformanceSuite.RoomHarness.joinerFactory]'s are. [personaFactory]'s rooms are all one more
 * device, the one holding the persona's key; the rows make one room from it. None is the host's device.
 *
 * [personaKey] is the key a room [personaFactory] makes proves: the persona's key on that device,
 * which is not the device's own. The rows read it back off the host's roster, so a rig whose rooms
 * joined as their devices reds as the rig's own failure rather than passing on a roster with no
 * persona to see.
 *
 * [siblingFactory]'s rooms are a second device of the persona, which the first endorsed, proving
 * [siblingKey]. [revokeSibling] has the first device revoke it (personas Task 5.4): from then on the
 * first device's rooms carry the revocation to a host, and the sibling's own statements never do.
 */
public class PersonaHarness(
    /** The host's device, acting as itself. The rows call [RoomFactory.host] on it exactly once. */
    public val hostFactory: RoomFactory,
    /** The session the host opens; [joinTag] must reach it. */
    public val hostPattern: Pattern,
    /** What every other room joins to reach [hostPattern]'s session. */
    public val joinTag: Tag,
    /** Rooms acting as their devices, a new device for each. */
    public val deviceFactory: RoomFactory,
    /** Rooms acting as [persona]. */
    public val personaFactory: RoomFactory,
    /** The persona every room [personaFactory] makes acts as. */
    public val persona: PersonaId,
    /** The key a room [personaFactory] makes proves, which a host admits it under. */
    public val personaKey: DidKey,
    /** Rooms acting as [persona] from a second device, which the one behind [personaFactory] endorsed. */
    public val siblingFactory: RoomFactory,
    /** The key a room [siblingFactory] makes proves. */
    public val siblingKey: DidKey,
    /**
     * Has the device behind [personaFactory] revoke [siblingKey], so the proofs of its rooms carry the
     * revocation from then on. [siblingFactory]'s rooms never hear of it. The rows call it at most once.
     */
    public val revokeSibling: suspend () -> Unit,
    /**
     * A new, empty persona cache for a host the persona rows open, checking signatures in the scheme
     * this harness's keys sign in: a cache in another scheme would refuse every statement it is shown.
     */
    public val newPersonaCache: () -> PersonaCache,
)
