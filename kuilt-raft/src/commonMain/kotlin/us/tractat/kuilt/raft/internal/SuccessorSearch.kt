package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.NodeId

/**
 * Whom a caretaker ([Office.Caretaker]) hands over to, and whether there is anybody. It only decides. The engine sends and starts the hand-over,
 * and sees to it that there is one at a time ([LeadershipTransferMachine]).
 *
 * A voter can take over if it has all of the caretaker's log and is not too old for it. Each such voter gets one turn before any of them gets a second.
 * Otherwise a voter that only the caretaker can hear would be chosen for ever: it stands, cannot win, and ends the caretaker's term each time. Another one,
 * which could win at once, would never be asked. So the turns are remembered from one term of this node to the next, until [forget].
 *
 * Like the rest of the engine's state it belongs to the actor alone.
 */
internal class SuccessorSearch {
    private val hadATurn = mutableSetOf<NodeId>()

    /** For each voter that has said it with all of the log in hand, whether it can read it. That stays true, since a caretaker writes only what everybody can read. */
    private val readsTheLog = mutableMapOf<NodeId, Boolean>()

    /** Who answered in the time between the last two checks for a majority. */
    private var heardBefore: Set<NodeId> = emptySet()

    /** A term as a caretaker begins. Nobody has had time to answer, so each of the [voters] may turn out to be there. */
    fun begin(voters: Set<NodeId>) {
        readsTheLog.clear()
        heardBefore = voters
    }

    fun answered(voter: NodeId, hasAllOfTheLog: Boolean, tooOld: Boolean) {
        if (hasAllOfTheLog) readsTheLog[voter] = !tooOld
    }

    fun mayTakeOver(voter: NodeId): Boolean = readsTheLog[voter] != false

    /** Whether [voter], which has all of the log now, is the one to choose. [heardSince] are those that answered since the last check for a majority. */
    fun isNext(voter: NodeId, others: Set<NodeId>, heardSince: Set<NodeId>): Boolean {
        if (readsTheLog[voter] != true) return false
        if (voter !in hadATurn) return true
        return others.none { it !in hadATurn && (it in heardBefore || it in heardSince) && mayTakeOver(it) }
    }

    fun handedOverTo(voter: NodeId) {
        if (voter in hadATurn) hadATurn.clear()
        hadATurn += voter
    }

    /** The check for a majority: only [heard] have answered since the last one. Returns whether none of the [others] among them can take over. */
    fun nobodyIsThere(heard: Set<NodeId>, others: Set<NodeId>): Boolean {
        heardBefore = heard
        return others.none { it in heard && mayTakeOver(it) }
    }

    /** This node follows a leader that can read the log. */
    fun forget() = hadATurn.clear()
}
