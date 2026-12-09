package us.tractat.kuilt.conformance

/**
 * What a player's co-players received in two rooms: every frame, as raw bytes, in the order it
 * arrived. One list per room. Colluding co-players in a room pool what they received into that room's
 * list.
 *
 * [RecordingLoom] captures it below a room. An app's own frames can be passed as they are.
 */
public class RoomTranscripts(roomOne: List<ByteArray>, roomTwo: List<ByteArray>) {
    /** What the co-players in room one received. */
    public val roomOne: List<ByteArray> = roomOne.map { it.copyOf() }

    /** What the co-players in room two received. */
    public val roomTwo: List<ByteArray> = roomTwo.map { it.copyOf() }

    /** How many frames and bytes each room's transcript holds, for a message. */
    override fun toString(): String =
        "room one ${roomOne.size} frames (${roomOne.sumOf { it.size }} bytes), room two ${roomTwo.size} frames (${roomTwo.sumOf { it.size }} bytes)"
}

/**
 * A value both rooms' transcripts hold: [bytes], at byte [offsetInRoomOne] of frame [frameInRoomOne]
 * in room one, and at byte [offsetInRoomTwo] of frame [frameInRoomTwo] in room two (where its first
 * 8 bytes first appear there).
 */
public class LinkingValue internal constructor(
    bytes: ByteArray,
    public val frameInRoomOne: Int,
    public val offsetInRoomOne: Int,
    public val frameInRoomTwo: Int,
    public val offsetInRoomTwo: Int,
) {
    private val value = bytes.copyOf()

    /** The value itself. */
    public val bytes: ByteArray get() = value.copyOf()

    /** [bytes] as lowercase hex. */
    public fun hex(): String = value.toHexString()

    /** [bytes] as text, each byte outside printable ASCII shown as a dot. */
    public fun text(): String = printable(value)

    override fun toString(): String =
        "${value.size} bytes at room one frame $frameInRoomOne offset $offsetInRoomOne " +
            "(room two frame $frameInRoomTwo offset $offsetInRoomTwo): hex ${hex()} text \"${text()}\""
}

/**
 * Can a co-player tell that two rooms held the same player? Compare what co-players received in
 * two worlds.
 *
 * In world A one player sits in both rooms. In world B a different player sits in each, and
 * nothing else changes. Any value of 8 bytes or more that A's two rooms share, and B's two rooms do
 * not, came from the one player and links the rooms. Values B's rooms share too are framing: the
 * protocol's constants, the co-players' own ids, the host's key.
 *
 * **Build the two worlds alike.** Everyone but the player must be the same in both: the same keys,
 * ids and seeds, and the same clock readings. A value that differs between the worlds and is common
 * to A's rooms, such as a timestamp, is not subtracted and reds. Check that the transcripts are not
 * near empty before trusting a pass: empty transcripts share nothing. [runsCompared] counts what was
 * looked at.
 *
 * **How it judges.** It slides an 8-byte window over room one of world A. A window counts when room
 * two of world A holds it, the set of windows both of world B's rooms hold does not, and at least 4
 * of its bytes are not covered by that set. The last rule stops a false red where a random id ends in
 * the same character in both rooms, just before a field name. Windows that count are merged into
 * [linkingValues].
 *
 * **What it cannot see.**
 *  - A shared value shorter than 8 bytes, inside a field, between bytes that differ.
 *  - A shared value shorter than 4 bytes, beside framing.
 *  - A value the player sends in a different encoding in each room, such as hashed with the room's
 *    name.
 *  - Anything that is not in the bytes: IP addresses, timing, which socket a frame came on.
 *  - Most of an id that world B's two players spell alike, such as `player-device-402` beside
 *    `player-device-403`: the part they share is framing, and the rest reds only with enough bytes
 *    around it that world B does not share. Give world B's players ids as random as real ones.
 *
 * @sample us.tractat.kuilt.conformance.samples.sampleTwoWorldComparison
 */
public class TwoWorldComparison private constructor(
    /** Every value that links world A's rooms, in room one's order. Empty when nothing does. */
    public val linkingValues: List<LinkingValue>,
    /** How many 8-byte windows of world A's room one were compared. */
    public val runsCompared: Int,
    /** How many distinct windows world A's rooms share that world B's rooms share too: the framing subtracted. */
    public val commonInBothWorlds: Int,
    private val straddling: Int,
    private val oneDevice: RoomTranscripts,
    private val twoDevices: RoomTranscripts,
) {
    /** Whether any value links world A's rooms. */
    public val linked: Boolean get() = linkingValues.isNotEmpty()

    /** What was compared, and every linking value with where it sits, for an assertion's message. */
    public fun report(): String =
        "${linkingValues.size} value(s) link world A's two rooms beyond what world B's share " +
            "(world A: $oneDevice; world B: $twoDevices; $runsCompared windows compared, " +
            "$commonInBothWorlds shared in both worlds, $straddling more mostly framing)" +
            linkingValues.joinToString("") { "\n  $it" }

    override fun toString(): String = report()

    public companion object {
        /**
         * Compares [oneDevice], world A, where one player sits in both rooms, with [twoDevices],
         * world B, where a different player sits in each.
         */
        public fun of(oneDevice: RoomTranscripts, twoDevices: RoomTranscripts): TwoWorldComparison {
            val framing = RunComparison.runsOf(twoDevices.roomOne).intersect(RunComparison.runsOf(twoDevices.roomTwo))
            val compared = RunComparison.of(oneDevice.roomOne, oneDevice.roomTwo, framing)
            return TwoWorldComparison(
                compared.spans.map { LinkingValue(it.bytes, it.frameInA, it.offsetInA, it.frameInB, it.offsetInB) },
                compared.compared,
                compared.commonToAll,
                compared.straddling,
                oneDevice,
                twoDevices,
            )
        }
    }
}
