package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.session.RoomFactory

/**
 * Whether a harness can show what co-players receive from a player in two rooms, and, when it
 * cannot, **where that is written down** (#4285). Two arms, as [TwoPersonaCapture] has, for the same
 * reason.
 */
public sealed interface AnonymousRoomsCapture {

    /** The harness can record what its co-players receive: [RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers] runs on [rig]. */
    public data class Supported(val rig: AnonymousRoomsRig) : AnonymousRoomsCapture

    /**
     * The harness cannot record what its rooms receive, so whether anonymous rooms are unlinkable is
     * **unproven** on it. [trackingUrl] as [PersonaFixture.Unsupported]'s.
     */
    public data class Unsupported(val trackingUrl: String) : AnonymousRoomsCapture
}

/** Which of the two worlds [AnonymousRoomsRig.world] builds. */
public enum class AnonymousWorld {
    /** World A: one device is the player in both rooms. */
    OneDevice,

    /** World B: the player in room two is another device. Everything else is as in [OneDevice]. */
    TwoDevices,
}

/**
 * The rig behind [RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers]: builds the two worlds
 * [TwoWorldComparison] compares.
 *
 * Each call builds a fresh world on fresh fabric. **Everything but the player in room two must be
 * the same in both worlds**: the same host device, the same observer, the same keys, ids and seeds,
 * and the same clock readings at each step, so a world's own clock should start where the other's
 * did. A value that differs between the worlds and that the rooms share, such as a timestamp both
 * rooms carry, is not subtracted as framing and reds the row on the rig.
 *
 * Random draws count too. Seed each device's randomness the same way in both worlds (for a
 * [us.tractat.kuilt.session.SeamRoomFactory], its `entropy`), so two draws in world A that match by
 * chance, such as the last byte of two membership ids, match in world B as well and are subtracted
 * (#4324). The row gives each room an explicit id for the same reason.
 */
public interface AnonymousRoomsRig {
    /** Builds [world], with nothing yet hosted or joined. The row calls it once for each world. */
    public suspend fun world(world: AnonymousWorld): AnonymousRooms
}

/**
 * One world of [AnonymousRoomsRig]: two rooms, both hosted by one device acting as itself, an
 * observer device that joins both, and the player.
 *
 * The host and the observer are the co-players whose view is compared: one co-player in both rooms,
 * and a room host colluding with it. [receivedInOne] and [receivedInTwo] pool what both of them
 * received in each room, below every framing the room adds, as [RecordingLoom.received] gives it.
 *
 * In [AnonymousWorld.OneDevice] [playerInOne] and [playerInTwo] are one device. In an anonymous
 * harness the device acts as a fresh `ActAs.Ephemeral` in each room it opens, the way an app keeping
 * two tables apart would.
 */
public interface AnonymousRooms {
    /** The host device, acting as itself. The row hosts [patternOne] and [patternTwo] on it, once each. */
    public val host: RoomFactory

    /** Room one's session; [joinOne] reaches it. */
    public val patternOne: Pattern

    /** What a room joins to reach [patternOne]'s session. */
    public val joinOne: Tag

    /** Room two's session; [joinTwo] reaches it. */
    public val patternTwo: Pattern

    /** What a room joins to reach [patternTwo]'s session. */
    public val joinTwo: Tag

    /** The observer device. The row joins both rooms through it. */
    public val observer: RoomFactory

    /** The player's device in room one. The row joins room one through it, once. */
    public val playerInOne: RoomFactory

    /** The player's device in room two: [playerInOne]'s in [AnonymousWorld.OneDevice]. The row joins room two through it, once. */
    public val playerInTwo: RoomFactory

    /** Every frame the host and the observer have received in room one so far. */
    public fun receivedInOne(): List<ByteArray>

    /** Every frame the host and the observer have received in room two so far. */
    public fun receivedInTwo(): List<ByteArray>
}

/** The app frame every member sends in [RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers]. */
internal val ANONYMOUS_APP_FRAME: ByteArray = "one app frame, the same from every member of every room".encodeToByteArray()

/**
 * The fewest bytes a room's transcript may hold before [RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers]
 * compares it. On the reference, admission, the roster and the app frames come to 2,675 to 3,456
 * bytes per room, the host's and the observer's together; a transcript under a third of that recorded
 * too little for a pass to mean anything.
 */
internal const val ANONYMOUS_TRANSCRIPT_FLOOR_BYTES: Int = 1024
