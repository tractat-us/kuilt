@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.session.LeaveReason

/**
 * One thing [HostStatementJudge] made of what the host said, for the room to act on.
 *
 * [Seated], [Added], [Dropped], [Paused], [Unpaused] and [SeatTaken] change what the room shows. Applied in
 * order, they are the whole roster: the room needs to ask the judge nothing else.
 */
internal sealed interface HostVerdict {
    /** The host admitted this member. The first verdict on a `Welcome`; whoever it drops follows. */
    data class Seated(val how: Seating, val welcome: HostWelcomeV3) : HostVerdict

    /**
     * [entry]'s member is in the room. [joinedAfter] is true when the host seated it after making this
     * member's latest `Welcome`, so false for somebody who was here already. A
     * [returning mark][HostRosterEntryV2.returning] is news only when it is true.
     */
    data class Added(val entry: HostRosterEntryV2, val joinedAfter: Boolean) : HostVerdict

    /** [peerId], here as [admission], is gone. */
    data class Dropped(val peerId: PeerId, val admission: Long, val reason: LeaveReason) : HostVerdict

    /** [peerId] is away, and its seat is held until [untilEpochMillis]. May repeat, with a new deadline. */
    data class Paused(val peerId: PeerId, val untilEpochMillis: Long) : HostVerdict

    /** [peerId] is back. */
    data class Unpaused(val peerId: PeerId) : HostVerdict

    /** Another process of this device, under [by], has this member's own seat. The room is over. */
    data class SeatTaken(val by: PeerId) : HostVerdict

    /** Kept until the `Welcome` that answers the latest `Hello`, and judged then. */
    data object Held : HostVerdict

    /** Taken, and nothing to show: it is about somebody whose entry has not come. */
    data object Noted : HostVerdict

    /**
     * More came than can be held for a `Welcome`. It has all been dropped, and no answer to the latest
     * `Hello` will be taken: say it again, with a new nonce. Said once for each `Hello`.
     */
    data object SayHelloAgain : HostVerdict

    /** Not acted on, for [reason]. Nothing changes, so nothing is owed but a log line. */
    data class Refused(val reason: String) : HostVerdict
}

/** What a `Welcome` made of this member's seat. */
internal enum class Seating {
    /** Its first. */
    Admitted,

    /** The seat it had, held for it. */
    Resumed,

    /** A new seat. The old one ran out, or the host restarted. */
    Readmitted,
}

/** What a member makes of a refusal that carries a signed notice: see [HostStatementJudge.hearRefusal]. */
internal sealed interface RefusalVerdict {
    /** Another process of this device, under [by], has this member's seat. The room is over. */
    data class SeatTaken(val by: PeerId) : RefusalVerdict

    /** It ends this attempt, as any unsigned refusal does, and says no more than one. [reason] is why. */
    data class Ordinary(val reason: String) : RefusalVerdict
}
