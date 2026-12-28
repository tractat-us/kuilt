package us.tractat.kuilt.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.internal.ProjectedStateFlow

/**
 * Who a seam can reach, held so that nobody comes back once the seam has ended.
 *
 * A closing seam empties its roster to its own id. A transport's callback can come in after that, or have been under
 * way, and write the peers back. Nothing corrects that later, so the dead seam goes on naming peers for ever. Here
 * [tear] is final: every [update] after it changes nothing and says [RosterUpdate.REFUSED].
 *
 * **[peers] and [state] are two views of one value.** So a reader who sees [SeamState.Torn] already sees the roster
 * empty, as [Seam.peers] asks. Two reads in a row can still fall either side of a change.
 *
 * **What it means that nobody else is there** is the seam's to say, with [EmptyRoster].
 *
 * **A seam whose state follows something else than its roster** keeps a [SeamStateGate] beside this, uses [peers]
 * alone, and calls this [tear] first. [us.tractat.kuilt.core.tieredSeam] is one: its state is its two tiers'.
 *
 * It holds no lock, so it may be called under a seam's own. Like any `MutableStateFlow`, it can run a collector inside
 * the call, if that collector is on an unconfined dispatcher.
 *
 * @param selfId this peer. It is always in [peers], and no update can take it out.
 * @param whenEmpty what it means that nobody else is there.
 * @param others who is there from the start. An empty start never ends the seam.
 * @sample us.tractat.kuilt.core.sampleRosterGate
 */
public class RosterGate(
    private val selfId: PeerId,
    internal val whenEmpty: EmptyRoster,
    others: Set<PeerId> = emptySet(),
) {
    /** [others] never has [selfId] in it. A torn seam has none, and nothing follows it. */
    private data class Standing(val others: Set<PeerId>, val peers: Set<PeerId>, val state: SeamState)

    private val standing = MutableStateFlow(live(others - selfId))

    /** This peer and everybody it can reach. */
    public val peers: StateFlow<Set<PeerId>> = ProjectedStateFlow(standing) { it.peers }

    /** What [EmptyRoster] makes of [peers], until [SeamState.Torn]. */
    public val state: StateFlow<SeamState> = ProjectedStateFlow(standing) { it.state }

    /**
     * Change who else is there. [change] gets the others, without this peer, and returns who is there now.
     *
     * It may be called more than once, if another change gets in first. So it should only work out its answer.
     */
    public fun update(change: (others: Set<PeerId>) -> Set<PeerId>): RosterUpdate = update(whenEmpty, change)

    /** [update], with another [whenEmpty] for this once: for a seam that is still being built. */
    internal fun update(whenEmpty: EmptyRoster, change: (others: Set<PeerId>) -> Set<PeerId>): RosterUpdate {
        while (true) {
            val before = standing.value
            if (before.state is SeamState.Torn) return RosterUpdate.REFUSED
            val others = change(before.others) - selfId
            val ends = whenEmpty is EmptyRoster.Ends && others.isEmpty() && before.others.isNotEmpty()
            val after = if (ends) torn(whenEmpty.reason) else live(others)
            if (standing.compareAndSet(before, after)) return if (ends) RosterUpdate.ENDED else RosterUpdate.TAKEN
        }
    }

    /**
     * End the seam: [peers] is this peer alone and [state] is [SeamState.Torn], for good. Returns `true` for the one
     * caller that did it, and `false` if it had already ended, by [EmptyRoster.Ends] included.
     */
    public fun tear(reason: CloseReason): Boolean {
        while (true) {
            val before = standing.value
            if (before.state is SeamState.Torn) return false
            if (standing.compareAndSet(before, torn(reason))) return true
        }
    }

    private fun live(others: Set<PeerId>): Standing {
        val waiting = whenEmpty is EmptyRoster.Waits && others.isEmpty()
        return Standing(others, others + selfId, if (waiting) SeamState.Weaving else SeamState.Woven)
    }

    private fun torn(reason: CloseReason) = Standing(emptySet(), setOf(selfId), SeamState.Torn(reason))
}

/** What it means for a seam that nobody else is there. */
public sealed interface EmptyRoster {
    /** Nothing. A hub is [SeamState.Woven] between its joiners. */
    public data object SaysNothing : EmptyRoster

    /** It waits: [SeamState.Weaving] until somebody comes, and again when the last one has left. */
    public data object Waits : EmptyRoster

    /**
     * It is over when the last one leaves: [SeamState.Torn], for [reason]. A seam that nobody has joined yet is not
     * over.
     */
    public data class Ends(val reason: CloseReason) : EmptyRoster
}

/** What became of a [RosterGate.update]. */
public enum class RosterUpdate {
    /** The roster is as the change says. */
    TAKEN,

    /** The last peer has left, and that ended the seam ([EmptyRoster.Ends]). Only one update is told this. */
    ENDED,

    /** The seam had already ended, so nothing changed. */
    REFUSED,
}
