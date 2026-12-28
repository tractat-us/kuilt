package us.tractat.kuilt.core

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** Samples for [RosterGate] used by `@sample` KDoc tags. Compiled and run as part of commonTest. */

/** A session between peers: it is over when the last one leaves, and a late callback brings nobody back. */
@Suppress("unused")
internal fun sampleRosterGate() {
    val me = PeerId("me")
    val ann = PeerId("ann")
    val roster = RosterGate(me, EmptyRoster.Ends(CloseReason.RemoteRequested))

    // Nobody has come yet, so nothing is over.
    assertIs<SeamState.Woven>(roster.state.value)

    assertEquals(RosterUpdate.TAKEN, roster.update { it + ann })
    assertEquals(setOf(me, ann), roster.peers.value)

    // The last peer leaves. One caller is told that this ended the seam, and does the cleaning up.
    assertEquals(RosterUpdate.ENDED, roster.update { it - ann })
    assertIs<SeamState.Torn>(roster.state.value)

    // A callback that was still under way. It cannot put a peer on a dead seam.
    assertEquals(RosterUpdate.REFUSED, roster.update { it + ann })
    assertEquals(setOf(me), roster.peers.value)

    // So a close that comes now has nothing left to do.
    assertFalse(roster.tear(CloseReason.Normal))
}
