package us.tractat.kuilt.session

import us.tractat.kuilt.core.ChosenHostId
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.RejectCode

/**
 * What a room hosted as a chosen id tells a joiner too old to read one (#3954).
 *
 * A hub room hosted as a chosen id refuses a client whose link has not said it reads a room's id,
 * and every client older than hub protocol 16 is one. Told nothing, such a joiner would wait out its
 * admit deadline. Told [reject], it fails at once: every joiner since protocol 7 reads a
 * [RejectCode.ProtocolMismatch] that names no Hello, before its first admission, as the host's
 * refusal, because a host older than 7 can name none.
 *
 * Wherever this layer hosts a room as a chosen id, it passes [hostAs], so no chosen host id leaves it
 * without the refusal. The bytes are pinned against the oldest field set a joiner reads in
 * `OldJoinerRefusalTest`, so a change to [AdmitMessage.Reject] that an old joiner cannot decode is
 * caught there.
 */
internal object OldJoinerRefusal {
    /** The refusal: a [RejectCode.ProtocolMismatch] answering no Hello. */
    val reject: AdmitMessage.Reject = AdmitMessage.Reject(
        "protocol-mismatch: this room is hosted as a chosen id, which a client older than hub protocol 16 cannot read",
        RejectCode.ProtocolMismatch,
        answers = null,
    )

    /** Host as [id], sending a joiner too old to read it [reject] on the room's channel. */
    fun hostAs(id: PeerId): ChosenHostId =
        ChosenHostId(id, ChosenHostId.OldClients.Refuse(AdmitMessage.encode(reject)))
}
