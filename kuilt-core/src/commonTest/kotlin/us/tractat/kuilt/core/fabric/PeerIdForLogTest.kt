@file:OptIn(CoreInternalApi::class)


package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A far end picks its own id, so an id must not be able to write lines of its own into this end's log. */
class PeerIdForLogTest {

    @Test
    fun anOrdinaryIdIsAsItIs() {
        listOf("server-1", "kp-3f:b/2", "Zoë 🎲", "x".repeat(64)).forEach { assertEquals(it, PeerId(it).forLog()) }
    }

    @Test
    fun whateverBreaksOrTurnsALineIsEscaped() {
        assertAll(
            { assertEquals("a\\u000a16:00 forged\\u000d", PeerId("a\n16:00 forged\r").forLog()) },
            { assertEquals("\\u001b[31m", PeerId("\u001b[31m").forLog(), "a terminal's own commands") },
            { assertEquals("\\u0085\\u2028\\u2029", PeerId("\u0085\u2028\u2029").forLog(), "the other line ends") },
            { assertEquals("\\u202egnp", PeerId("\u202egnp").forLog(), "a turn of the reading direction") },
            { assertEquals("a\\\\u000a", PeerId("a\\u000a").forLog(), "an id that spells an escape is not one") },
        )
    }

    @Test
    fun aLongIdIsCutAndSaysHowLongItWas() {
        assertEquals("y".repeat(64) + "… (60000 characters)", PeerId("y".repeat(60_000)).forLog())
    }

    /** The two halves of a character outside the basic plane stay together, or the line is no valid text. */
    @Test
    fun theCutDoesNotSplitACharacter() {
        assertEquals("y".repeat(63) + "… (66 characters)", PeerId("y".repeat(63) + "🎲z").forLog())
    }

    @Test
    fun everyRefusalThatNamesTheFarEndNamesItSafely() {
        val forged = PeerId("x)\n16:00 forged" + "y".repeat(60_000))
        listOf(
            HelloUnexpectedPeerException(PeerId("told"), forged),
            HelloUnexpectedPeerException(forged, PeerId("answered")),
            LinkRejectedException(forged, attested = false),
        ).forEach { assertNamesItSafely(it) }
    }
}

internal fun assertNamesItSafely(refusal: Throwable) {
    val message = refusal.message.orEmpty()
    assertTrue("forged" in message, "rig: it names the far end: $message")
    assertFalse('\n' in message, "it has a line of its own: $message")
    assertTrue(message.length < 400, "${message.length} characters")
}
