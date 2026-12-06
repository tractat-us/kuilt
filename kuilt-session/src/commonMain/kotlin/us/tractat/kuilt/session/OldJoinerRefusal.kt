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
 * admit deadline. Told [reject], a [RejectCode.ProtocolMismatch] that names no Hello, it fails at once:
 * `v0.7.1` to `v0.7.6` fail admission on any Reject they can decode, and `v0.7.7` on takes one that
 * names no Hello, before its first admission, as the host's refusal. Only `v0.7.0` ignores a Reject,
 * and waits out its deadline as it would have untold.
 *
 * Wherever this layer hosts a room as a chosen id, it passes [hostAs], so no chosen host id leaves it
 * without the refusal. The bytes are pinned against the `v0.7.8` field set, which `v0.7.7`
 * shares, in `OldJoinerRefusalTest`, so a change to [AdmitMessage.Reject] that an old joiner cannot decode is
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
