package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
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
    /**
     * Two personas on one device, and what they send, for
     * [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommon] (personas Task 6.5) and
     * [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect] (#4206). Not
     * defaulted: a harness that cannot capture its rooms' bytes declares
     * [TwoPersonaCapture.Unsupported] with an issue.
     */
    public val twoPersonas: TwoPersonaCapture,
    /**
     * Two rooms with one player in each, and what its co-players receive, for
     * [RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers] (#4285). Not defaulted, for
     * [twoPersonas]' reason.
     */
    public val anonymousRooms: AnonymousRoomsCapture,
)

/**
 * Whether a harness can show what two personas on one device put on the wire — and, when it cannot,
 * **where that is written down** (personas Task 6.5).
 *
 * Two arms, as [PersonaFixture] has, for the same reason. A harness that hands the suite only a
 * [RoomFactory] cannot see the bytes below it, so it declares the gap rather than passing on nothing.
 */
public sealed interface TwoPersonaCapture {

    /** The harness can capture what its rooms send: the two-persona rows run on [rig]. */
    public data class Supported(val rig: TwoPersonaRig) : TwoPersonaCapture

    /**
     * The harness cannot capture its rooms' bytes, so whether two personas on one device send anything
     * in common is **unproven** on it. [trackingUrl] as [PersonaFixture.Unsupported]'s.
     */
    public data class Unsupported(val trackingUrl: String) : TwoPersonaCapture
}

/**
 * The rig behind [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommon]: two rooms, both
 * hosted by one device; one device holding two personas, [personaA] and [personaB]; and an unrelated
 * device that joins both rooms, the same device each time.
 *
 * [asPersonaA] and [asPersonaB] are **one device**: the same key store, the same persona store and
 * the same device id provider, which a room acting as a persona must never call. A rig that puts them
 * on two devices proves nothing about one device.
 *
 * [hostOne] and [hostTwo] are **one device** too, with one key, each room on a link of its own. One
 * host is the stronger setting: it sees both personas, and the pass it hands A in room one is issued by
 * the host B returns to, so nothing but the pass naming persona A keeps it out of B's Proof. On two
 * hosts the issuer alone would keep it out, and the reconnect row could not tell a room that filters
 * by persona from one that does not; it asserts the one-host setting before it compares.
 *
 * Each `sent` function returns every frame the rooms of that role have handed the fabric so far, in
 * order, as the bytes left the device: captured at the [us.tractat.kuilt.core.Seam] the loom wove,
 * below every framing the room adds, so a field the session or its multiplexer writes is in them.
 * Frames a room sends after its link heals are in them too.
 *
 * It is also the rig behind [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect]
 * (#4206), which drops and restores each role's links ([drop], [restore]), so every joiner room's loom
 * must heal a dropped seam in place, as [us.tractat.kuilt.core.MuxClientLoom] does: a room whose
 * re-weave cannot come back ends instead, and the row reds on its rig.
 */
public interface TwoPersonaRig {
    /** The device hosting room one, acting as itself. The row calls [RoomFactory.host] on it once. */
    public val hostOne: RoomFactory

    /** The session [hostOne] opens; [joinOne] reaches it. */
    public val patternOne: Pattern

    /** What a room joins to reach [patternOne]'s session. */
    public val joinOne: Tag

    /** The device hosting room two, [hostOne]'s, acting as itself. The row calls [RoomFactory.host] on it once. */
    public val hostTwo: RoomFactory

    /** The session [hostTwo] opens; [joinTwo] reaches it. */
    public val patternTwo: Pattern

    /** What a room joins to reach [patternTwo]'s session. */
    public val joinTwo: Tag

    /** The shared device, acting as [personaA]. The row joins room one through it. */
    public val asPersonaA: RoomFactory

    /** The persona [asPersonaA]'s rooms act as. */
    public val personaA: PersonaId

    /** The shared device, acting as [personaB]. The row joins room two through it. */
    public val asPersonaB: RoomFactory

    /** The persona [asPersonaB]'s rooms act as; never [personaA]. */
    public val personaB: PersonaId

    /**
     * The unrelated device, acting as a persona of its own: the same persona in both rooms. The row
     * joins both rooms through it. A persona, not the device as itself, since what it sends is what the
     * row counts as framing, and a room acting as its device sends none of a persona's.
     */
    public val unrelated: RoomFactory

    /** Every frame [asPersonaA]'s rooms have sent so far, as it left the device. */
    public fun sentAsA(): List<ByteArray>

    /** Every frame [asPersonaB]'s rooms have sent so far, as it left the device. */
    public fun sentAsB(): List<ByteArray>

    /** Every frame [unrelated]'s rooms have sent so far, in either room, as it left the device. */
    public fun sentByUnrelated(): List<ByteArray>

    /**
     * Tear the link of [role]'s rooms, as [ReturnDevice.drop] does: each room reads the tear and starts
     * its own reconnect, and every re-weave it attempts fails until [restore]. For
     * [TwoPersonaRole.Unrelated] that is its link in each room. For
     * [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect] (#4206).
     */
    public suspend fun drop(role: TwoPersonaRole)

    /** Let [role]'s links come back: each room's next re-weave heals the **same** seam, under the same peer id. */
    public suspend fun restore(role: TwoPersonaRole)

    /**
     * How many times [role]'s rooms healed their seam in place through their own re-weave, as
     * [ReturnDevice.heals] counts: what shows a row its drop was answered by the room's own reconnect.
     */
    public fun heals(role: TwoPersonaRole): Int

    /**
     * Every pass the shared device's key store holds now: [asPersonaA]'s and [asPersonaB]'s side by
     * side, since they are one device with one store. The reconnect row reads it to assert that the
     * store held a pass naming persona A when persona B came back in, so B had A's pass to hand and
     * presented none of it.
     */
    public suspend fun heldByTheDevice(): List<Grant>
}

/** Whose links [TwoPersonaRig.drop] tears: the shared device as one of its personas, or the unrelated device. */
public enum class TwoPersonaRole {
    /** The shared device's room acting as [TwoPersonaRig.personaA], in room one. */
    PersonaA,

    /** The shared device's room acting as [TwoPersonaRig.personaB], in room two. */
    PersonaB,

    /** The unrelated device's rooms, one in each room. */
    Unrelated,
}
