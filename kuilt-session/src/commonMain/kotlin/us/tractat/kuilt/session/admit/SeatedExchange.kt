@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.IdentityInternalApi

/**
 * **Host only.** Which exchanges a seated member's `Goodbye` may name, so an old one cannot end a seat its
 * member has come back to.
 *
 * A device keeps its peer id in a room, so one that leaves and returns before the host has heard is given
 * the same seat, the same admission. A `Goodbye` held back on the way would then drop a member that is here.
 * So a `Goodbye` names the `Hello` it was said after, and this compares it with the two that can be current.
 * A member that cannot tell which `Hello` this host heard last says one for each, and one of them is refused.
 *
 * @param key the key the host seated, which must have signed the `Goodbye`.
 * @param gaveSeat the joiner's nonce in the exchange that last gave [key] this seat.
 * @param open the joiner's nonce in the exchange now open with this member, if one is.
 */
internal class SeatedExchange(
    private val roomId: String,
    private val hostKey: DidKey,
    private val key: DidKey,
    private val admission: AdmissionId,
    private val gaveSeat: ByteArray,
    private val open: ByteArray?,
) {
    /** What [said] does to the seat. */
    fun judge(said: CheckedGoodbye): GoodbyeVerdict {
        val goodbye = said.goodbye
        val named = goodbye.admission
        val fault = when {
            goodbye.memberKey != key -> "it is signed by another key than the seat's"
            goodbye.hostKey != hostKey -> "it is said to another host key"
            goodbye.roomId != roomId -> "it is about another room"
            named != null && named != admission -> "it names another admission than the seat's"
            else -> null
        }
        return when {
            fault != null -> GoodbyeVerdict.Refused(fault)
            open != null && goodbye.joinerNonce.contentEquals(open) -> GoodbyeVerdict.Left(endsOpenExchange = true)
            goodbye.joinerNonce.contentEquals(gaveSeat) -> GoodbyeVerdict.Left(endsOpenExchange = false)
            else -> GoodbyeVerdict.Refused("it was said after neither the Hello that gave the seat nor the one now open")
        }
    }
}

/**
 * **Host only.** Whether [said] ends [open], an exchange with somebody who has no seat yet: only when it is
 * said to this host ([hostKey], [roomId]) after that very `Hello`, and signed by the key that `Hello` named.
 * The signature is itself the proof of that key, so it counts even while the exchange's own is being checked.
 */
internal fun endsUnseatedExchange(said: CheckedGoodbye, open: PendingChallenges.Pending, roomId: String, hostKey: DidKey): Boolean {
    val goodbye = said.goodbye
    return goodbye.hostKey == hostKey &&
        goodbye.roomId == roomId &&
        goodbye.memberKey == open.keyed.key &&
        goodbye.joinerNonce.contentEquals(open.keyed.joinerNonce)
}

/** What a host makes of a `Goodbye`: see [SeatedExchange.judge]. */
internal sealed interface GoodbyeVerdict {
    /**
     * The member left, and its seat ends. [endsOpenExchange] is false when it has said `Hello` again since:
     * it left and is coming back, so the exchange now open goes on, and gives it a new seat.
     */
    data class Left(val endsOpenExchange: Boolean) : GoodbyeVerdict

    /** Not acted on, for [reason]. The seat ends with the link, as when a `Goodbye` is lost. */
    data class Refused(val reason: String) : GoodbyeVerdict
}
