package us.tractat.kuilt.core

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A [Pattern]'s room key is a secret on some fabrics — on kuilt-nw the TLS pre-shared key is derived
 * from it — and a pattern reaches exception messages through [Rendezvous.New] (#4122). Its string
 * form says whether a room key is set, never what it is.
 */
class PatternToStringTest {
    @Test
    fun aPatternAndItsRendezvousNameNoRoomKey() {
        val pattern = Pattern("lobby", roomKey = SECRET)
        assertAll(
            { assertFalse(SECRET in pattern.toString(), "the pattern: $pattern") },
            { assertFalse(SECRET in Rendezvous.New(pattern).toString(), "its rendezvous: ${Rendezvous.New(pattern)}") },
            { assertTrue("lobby" in pattern.toString(), "the session name still shows: $pattern") },
            { assertTrue("roomKey=null" in Pattern("lobby").toString(), "a pattern with no room key still says so: ${Pattern("lobby")}") },
        )
    }

    private companion object {
        const val SECRET = "room-secret-5e1d07"
    }
}
