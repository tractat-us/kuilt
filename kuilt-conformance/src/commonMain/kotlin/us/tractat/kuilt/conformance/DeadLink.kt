package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.time.Duration

/**
 * What a mesh harness says about a link that only one end knows is dead (#4543), as when a phone has slept: its peer
 * let it go and dials again, and the phone still believes in the old link.
 *
 * The rule is that the pair is soon back together, on one link, and stays so. A fabric that lets a random draw choose
 * between the two links breaks it whenever the dead one wins. [MeshConformanceSuite.aLinkThatOneEndKnowsIsDead] runs
 * it with the draw going each way and for each [MeshReturn] the rig has, and holds [LetsThePeerBack] and [KeepsThePeerOut] to what is seen. For
 * [NeverTwoLinks] and [CannotStage] nothing is run: their reason is taken on trust.
 */
public sealed interface DeadLink {

    /** The fabric meets the rule, whichever link the draw favours. */
    public class LetsThePeerBack(public val rig: DeadLinkRig) : DeadLink

    /**
     * The fabric breaks the rule when the draw favours the dead link, and only then. The day it does better, the
     * property reds until the harness says so.
     *
     * @property reason why, and where it is tracked.
     */
    public class KeepsThePeerOut(public val rig: DeadLinkRig, public val reason: String) : DeadLink {
        init {
            require(reason.isNotBlank()) { "say why the peer is kept out" }
        }
    }

    /**
     * No two links of this fabric ever join the same two peers, so there is nothing to choose. Nothing is run.
     *
     * @property reason why that cannot happen.
     */
    public class NeverTwoLinks(public val reason: String) : DeadLink {
        init {
            require(reason.isNotBlank()) { "say why there are never two links" }
        }
    }

    /**
     * This harness cannot kill a link at one end only, so nothing is checked.
     *
     * @property reason why not, and where the fabric is checked instead.
     */
    public class CannotStage(public val reason: String) : DeadLink {
        init {
            require(reason.isNotBlank()) { "say why no link can be made to die at one end" }
        }
    }
}

/**
 * What a new link does while each end still lists the other through a dead one, and whoever dials says that it doubts the old link. A phone
 * that comes back to the front does that. [MeshConformanceSuite.aLinkThatNeitherEndKnowsIsDead] holds both to what is seen.
 * If the draw decides against the new link, the two hear nothing more of each other on the dead one. Any other fault is a red.
 */
public sealed interface RedialInDoubt {
    /** The new link wins at both ends, whichever the draw favours. */
    public data object Wins : RedialInDoubt

    /**
     * The draw decides, so half the time the dead link stays. The day the fabric does better, the property reds until the harness says so.
     *
     * @property reason why, and where it is tracked.
     */
    public class LeftToTheDraw(public val reason: String) : RedialInDoubt {
        init {
            require(reason.isNotBlank()) { "say why the draw decides" }
        }
    }
}

/**
 * What an app hears when two first links cross and the one that loses opens last, after the winner has brought frames. The far end wrote on the
 * loser first, so those frames are older ([Seam.incoming]). [MeshConformanceSuite.aFirstLinkThatLosesAndOpensLast] holds the first two to what is seen.
 */
public sealed interface LateLoser {
    /** The app hears them in the order they were sent. */
    public data object KeepsTheOrder : LateLoser

    /**
     * The older frames come after newer ones, and nothing is lost. The day the fabric does better, the property reds until the harness says so.
     *
     * @property reason why, and where it is tracked.
     */
    public class ComesLate(public val reason: String) : LateLoser {
        init {
            require(reason.isNotBlank()) { "say why the frames come late" }
        }
    }

    /**
     * This harness cannot hold a link back, so nothing is run.
     *
     * @property reason why not, and where the fabric is checked instead.
     */
    public class CannotStage(public val reason: String) : LateLoser {
        init {
            require(reason.isNotBlank()) { "say why no link can be held back" }
        }
    }
}

/** What came of [DeadLinkPair.crossWithALateLoser]. */
public enum class LateLoserSeen {
    /** The sender had written on its own link, which then lost. */
    YES,

    /** The reader's own link lost, so there was nothing to see. The links just opened. */
    NO,

    /**
     * The links were held back for longer than the fabric waits for them, because the machine stood still. An order that is wrong says nothing
     * then. The suite does it again with a new pair.
     */
    TOO_SLOW,
}

/** Which of two links to one peer a random draw favours. A harness has to fix it, since one run can pass by luck. */
public enum class Favours {
    THE_OLDER_LINK,
    THE_NEWER_LINK,
    ;

    /**
     * The draw of one peer, for a fabric that gives each link a random nonce and keeps the smaller. Each link a peer
     * opens takes one draw of bytes. Give each peer its own, for as long as it is that peer.
     */
    public fun nonces(): Random = object : Random() {
        private var links = 0
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray {
            val nonce = if (this@Favours == THE_OLDER_LINK) 1 + links else 100 - links
            links++
            check(nonce in 1..100) { "this draw is good for 100 links" }
            return array.also { it.fill(nonce.toByte(), fromIndex, toIndex) }
        }
    }
}

/** What the end that dials again comes back with. */
public enum class MeshReturn {
    /** The seam it had, which lives on without the peer: two servers, or a member of a larger mesh. */
    ON_THE_SAME_SEAM,

    /** A new seam of the same loom, with the same id, since the old one ended with its only link: a client of a hub. */
    ON_A_NEW_SEAM,
}

/**
 * How a harness stages it.
 *
 * @property returns every way in which a peer of this fabric can come back. Each is run.
 * @property step how long after a dial the suite looks whether it held. Longer than the fabric takes to turn a link away.
 * @property patience how long the pair may take to be back together. It is watched for as long again afterwards.
 * @property inDoubt what [DeadLinkPair.redialInDoubt] does on this fabric.
 * @property lateLoser what [DeadLinkPair.crossWithALateLoser] does on this fabric.
 * @property context where it all runs. The default is the test's own virtual time. Real sockets need a real dispatcher.
 * @property strangers a new pair of peers that have no link yet. The suite has both dial at one moment ([DeadLinkPair.redialFromBothEnds]).
 * @property pair a new pair of peers, joined by one link. It is called several times, and the pairs run side by side.
 */
public class DeadLinkRig(
    public val returns: Set<MeshReturn>,
    public val step: Duration,
    public val patience: Duration,
    public val inDoubt: RedialInDoubt,
    public val lateLoser: LateLoser,
    public val context: CoroutineContext = EmptyCoroutineContext,
    public val strangers: suspend (Favours) -> DeadLinkPair,
    public val pair: suspend (Favours, MeshReturn) -> DeadLinkPair,
) {
    init {
        require(returns.isNotEmpty()) { "say how a peer can come back" }
        require(step.isPositive() && patience >= step * 3) { "patience has to be good for a few dials, a step each" }
    }
}

/** Two peers joined by one link, or by none yet ([DeadLinkRig.strangers]). */
public interface DeadLinkPair {
    /** The one that dials, and that finds the link dead after [die]. It is another seam after [dialAgain] if the first one ended. */
    public val awake: Seam

    /** The one that finds out nothing. */
    public val asleep: Seam

    /** Kill the link. [awake] finds out, and [asleep] does not. */
    public suspend fun die()

    /** Kill the link, and neither end finds out. */
    public suspend fun dieUnnoticed()

    /** Open a new link from [awake] to [asleep], as an app or its loom would. It returns once [awake] has it. */
    public suspend fun dialAgain()

    /** Open a new link from [awake] to [asleep] though each still lists the other, as an app does that doubts the link it has. */
    public suspend fun redialInDoubt()

    /**
     * Open two new links at one moment, one from each end, though each still lists the other, or before either does. **Each end has its own open before the
     * other's,** so an end that kept whichever came last would keep another one than its peer.
     */
    public suspend fun redialFromBothEnds()

    /**
     * Open two first links at one moment, one from each end, while the other end sends to [reader] without a pause.
     * Each end has its own link open first, and [reader] hears nothing of the other's until its own has brought it a few frames.
     *
     * @param reader the id of [awake] or of [asleep].
     */
    public suspend fun crossWithALateLoser(reader: PeerId): LateLoserSeen

    /** Let go of both seams, and of whatever [die] left open. */
    public suspend fun release()
}
