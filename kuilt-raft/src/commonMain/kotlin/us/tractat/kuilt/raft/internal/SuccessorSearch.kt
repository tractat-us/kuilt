package us.tractat.kuilt.raft.internal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.tractat.kuilt.raft.NodeId
import kotlin.time.Duration

/**
 * Whom a caretaker ([Office.Caretaker]) hands over to, and whether there is anybody. It only decides. The engine sends and starts the hand-over,
 * and sees to it that there is one at a time ([LeadershipTransferMachine]).
 *
 * A voter can take over if it has all of the caretaker's log and is not too old for it. **Its first turn comes at once.** That is so whoever else had one
 * before, since the others may be voters that only the caretaker can hear. Such a voter stands, cannot win, and ends the caretaker's term each time.
 *
 * **Another turn comes after a wait,** and goes to the one that was asked longest ago. It does not wait for a voter that has only part of the log, since that
 * one may never get the rest. The wait begins with the last hand-over, and at first is as long as a hand-over takes. It doubles with each turn that is not a
 * voter's first, up to [LONGEST_WAITS] times that. So if nobody can win, the elections become few.
 *
 * **It may grow longer than that while a snapshot gets further on its way to a voter that had no turn yet.** A turn that ends the caretaker's term makes the
 * snapshot begin again, and a wait with an end might never be enough for it. If the snapshot is refused, gets lost, or its voter goes away, it gets no further.
 * Then the longer wait ends [LONGEST_WAITS] after its last step, also if it had begun before.
 *
 * The turns and the wait are remembered from one term of this node to the next, until [forget].
 *
 * Like the rest of the engine's state it belongs to the actor alone. The coroutines that it starts in [scope] only wait, until [stopWaiting].
 */
internal class SuccessorSearch(private val scope: CoroutineScope, private val shortestWait: Duration) {
    /** Those that had a turn, and how many of its turns each has had in vain. The one that was asked longest ago comes first. */
    private val inVain = mutableMapOf<NodeId, Int>()

    /** Whose turn it is, until the turn is over. */
    private var asked: NodeId? = null

    private var wait = shortestWait
    private val longestWait = shortestWait * LONGEST_WAITS

    /** Nobody may have another turn meanwhile. */
    private val waiting = Pause()

    /** Nor meanwhile, but only as long as [aSnapshotGetsFurther]. */
    private val waitingLonger = Pause()

    /** The first moments of a term. Nobody may have another turn in that time either. */
    private val termIsNew = Pause()

    /** The time after each step of a snapshot. */
    private val aSnapshotGetsFurther = Pause()

    /** How many bytes of its snapshot each voter without a turn has had in this term, at the most. */
    private val furthest = mutableMapOf<NodeId, Long>()

    /** For each voter that has said it with all of the log in hand, whether it can read it. That stays true, since a caretaker writes only what everybody can read. */
    private val readsTheLog = mutableMapOf<NodeId, Boolean>()

    /** Who answered in the time between the last two checks for a majority. */
    private var heardBefore: Set<NodeId> = emptySet()

    /**
     * A term as a caretaker begins. Nobody has had time to answer, so each of the [voters] may turn out to be there. One that had no turn yet gets the time
     * to say so, before anybody has another.
     */
    fun begin(voters: Set<NodeId>) {
        readsTheLog.clear()
        furthest.clear()
        heardBefore = voters
        termIsNew.begin(shortestWait)
    }

    /** [voter] has [bytes] of a snapshot. One that begins again in the same term gets no further until it has passed the place where it was. */
    fun hasOfItsSnapshot(voter: NodeId, bytes: Long) {
        if (voter in inVain || bytes <= (furthest[voter] ?: 0L)) return
        furthest[voter] = bytes
        aSnapshotGetsFurther.begin(longestWait)
    }

    /** [voter] has all of the log, and says whether it is too old for it. */
    fun answered(voter: NodeId, tooOld: Boolean) {
        readsTheLog[voter] = !tooOld
    }

    /** Whether [voter] can take over, as far as is known, and has not had more than one turn in vain. */
    fun mayTakeOver(voter: NodeId): Boolean = when (readsTheLog[voter]) {
        null -> true
        false -> false
        true -> (inVain[voter] ?: 0) <= 1
    }

    /**
     * Whether [voter] is the one to choose. It is one of [upToDate], the voters that have all of the log now. [heardSince] are those that answered since the
     * last check for a majority.
     */
    fun isNext(voter: NodeId, upToDate: Set<NodeId>, heardSince: Set<NodeId>): Boolean {
        if (readsTheLog[voter] != true) return false
        if (voter !in inVain) return true
        if (waiting.goesOn || termIsNew.goesOn || (waitingLonger.goesOn && aSnapshotGetsFurther.goesOn)) return false
        val before = inVain.keys.takeWhile { it != voter }
        return upToDate.none { readsTheLog[it] == true && isThere(it, heardSince) && (it !in inVain || it in before) }
    }

    fun handedOverTo(voter: NodeId) {
        val before = inVain.remove(voter)
        inVain[voter] = before ?: 0
        asked = voter
        val longer = if (before == null) wait else wait * 2
        wait = if (aSnapshotGetsFurther.goesOn) longer else minOf(longer, longestWait)
        waiting.begin(minOf(wait, longestWait))
        waitingLonger.begin(wait)
    }

    /** The voter that was asked has not taken over in time. That comes before this node can be elected again, since a node that is too old for its log stands late. */
    fun turnIsOver() {
        asked?.let { inVain[it] = inVain.getValue(it) + 1 }
        asked = null
    }

    /** The check for a majority: only [heard] have answered since the last one. Returns whether none of the [others] among them [mayTakeOver]. */
    fun nobodyIsThere(heard: Set<NodeId>, others: Set<NodeId>): Boolean {
        heardBefore = heard
        return others.none { it in heard && mayTakeOver(it) }
    }

    /** This node follows a leader that can read the log. */
    fun forget() {
        inVain.clear()
        asked = null
        wait = shortestWait
        stopWaiting()
    }

    /** Ends what runs in [scope]. For a node that is closed: the scope is the app's, and goes on. */
    fun stopWaiting() {
        listOf(waiting, waitingLonger, termIsNew, aSnapshotGetsFurther).forEach { it.end() }
    }

    private fun isThere(voter: NodeId, heardSince: Set<NodeId>) = voter in heardBefore || voter in heardSince

    /** A time that goes by. */
    private inner class Pause {
        private var job: Job? = null
        val goesOn get() = job?.isActive == true

        fun begin(time: Duration) {
            end()
            job = scope.launch { delay(time) }
        }

        fun end() {
            job?.cancel()
        }
    }

    private companion object {
        const val LONGEST_WAITS = 32
    }
}
