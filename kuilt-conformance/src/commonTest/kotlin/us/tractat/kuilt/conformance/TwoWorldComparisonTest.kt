package us.tractat.kuilt.conformance

import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [TwoWorldComparison] on hand-built transcripts: each room is a frame of framing, the same in every
 * room of both worlds, with a 16-byte field of its own after it. What the field holds decides the
 * verdict.
 */
class TwoWorldComparisonTest {
    private val framing = "roster{member:id=".encodeToByteArray()

    private fun frame(field: ByteArray): ByteArray = framing + field + "},next:value".encodeToByteArray()

    private fun random(seed: Int): ByteArray = Random(seed).nextBytes(16)

    private fun world(one: ByteArray, two: ByteArray) = RoomTranscripts(listOf(frame(one)), listOf(frame(two)))

    @Test
    fun roomsHoldingDifferentValuesAreNotLinked() {
        val comparison = TwoWorldComparison.of(world(random(1), random(2)), world(random(1), random(3)))
        assertAll(
            { assertFalse(comparison.linked, comparison.report()) },
            { assertTrue(comparison.runsCompared > 0, "the windows of room one were compared: ${comparison.report()}") },
            { assertTrue(comparison.commonInBothWorlds > 0, "the framing both worlds share was subtracted: ${comparison.report()}") },
        )
    }

    @Test
    fun aValueOnlyWorldAsRoomsShareLinksThemAndIsNamed() {
        val player = random(1)
        val comparison = TwoWorldComparison.of(world(player, player), world(player, random(3)))
        val value = comparison.linkingValues.single()
        assertAll(
            { assertTrue(comparison.linked) },
            { assertTrue(player.toHexString() in value.hex(), "the value named holds the player's: ${comparison.report()}") },
            { assertEquals(0, value.frameInRoomOne) },
            { assertEquals(0, value.frameInRoomTwo) },
            { assertEquals(value.offsetInRoomOne, value.offsetInRoomTwo, "the value sits at one place in each room's frame") },
            { assertTrue(value.toString() in comparison.report(), "the report lists the value: ${comparison.report()}") },
        )
    }

    /** World B's rooms share the value too, so it is not the player's: an id every room shows, such as the host's. */
    @Test
    fun aValueWorldBsRoomsShareTooIsFraming() {
        val host = random(1)
        val comparison = TwoWorldComparison.of(world(host, host), world(host, host))
        assertFalse(comparison.linked, comparison.report())
    }

    /**
     * The subtraction is what world B's two rooms share, not what either holds: world B's room one is
     * the very player of world A, and its value must still link world A's rooms.
     */
    @Test
    fun aValueInOnlyOneOfWorldBsRoomsIsNotSubtracted() {
        val player = random(1)
        val comparison = TwoWorldComparison.of(world(player, player), world(player, random(2)))
        assertTrue(comparison.linked, comparison.report())
    }

    /**
     * Two random fields that end in the same character, before the same closing framing, share a run
     * that is mostly framing: not a link.
     */
    @Test
    fun aRunStraddlingFramingIsNotALink() {
        val one = random(1).also { it[it.lastIndex] = 'x'.code.toByte() }
        val two = random(2).also { it[it.lastIndex] = 'x'.code.toByte() }
        val comparison = TwoWorldComparison.of(world(one, two), world(random(3), random(4)))
        assertFalse(comparison.linked, comparison.report())
    }

    @Test
    fun emptyTranscriptsCompareNothing() {
        val empty = RoomTranscripts(emptyList(), emptyList())
        val comparison = TwoWorldComparison.of(empty, empty)
        assertAll(
            { assertFalse(comparison.linked) },
            { assertEquals(0, comparison.runsCompared, "nothing was compared, which a caller must check before trusting a pass") },
        )
    }
}
