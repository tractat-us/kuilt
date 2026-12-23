package us.tractat.kuilt.session

import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.loom

// Compile-checked snippet quoted verbatim by docs/agent-cookbook/session.md (#4386), and run by
// RoomOverChannelTest, whose devices build their factories over it.

/**
 * The loom a device builds its [SeamRoomFactory] over when every table rides its own channel,
 * `table/<id>`, of the device's one woven seam, with the lobby on another channel of [mux].
 */
public fun tableChannelsSample(mux: NamedMux): Loom =
    mux.loom { rendezvous ->
        when (rendezvous) {
            is Rendezvous.New -> "table/${rendezvous.pattern.sessionName}"
            is Rendezvous.Existing -> "table/${rendezvous.tag.sessionName}"
        }
    }
