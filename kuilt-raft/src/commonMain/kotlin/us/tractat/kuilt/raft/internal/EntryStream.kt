package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.LogEntry

/** The most bytes of entries in one [RaftMessage.AppendEntries] (#4833). One entry larger than that goes alone. */
internal const val BATCH_BYTES: Int = 4 * 1024

/** The most bytes of entries on their way to one peer (#4833). One entry larger than that goes when nothing else does. */
internal const val WINDOW_BYTES: Int = 64 * 1024

/**
 * What the leader has sent to one peer, and where its next message to that peer begins (#4833).
 *
 * **First a probe, then a stream.** After an election, a refusal or a loss, one batch goes alone until the peer takes it.
 * Then the leader knows where the peer's log ends, and each batch begins behind the one sent before it, with up to
 * [window] bytes on their way. So an entry goes over the link once, unless it is lost, and a batch is small enough that a
 * slow link brings a sign of life often.
 *
 * **How a loss shows.** In a stream every message, a heartbeat too, begins at the end of what was sent before it. A peer
 * that lacks something before that refuses it. While a probe is on its way a heartbeat begins where the probe does, so
 * there an answer to a later round that does not reach the probe's end says that the probe is lost. Links keep order. One
 * that does not can make this wrong, and then the peer gets some entries twice, which changes nothing in its log.
 *
 * **One loss is one restart.** Behind a lost batch every later one is refused too. The leader steps the heartbeat round at
 * each [restart], so an answer that echoes an earlier round is to a message from before it, and says nothing here.
 *
 * It sends nothing and decides nothing about the commit. Like the other per-peer state it is used by the engine's loop only.
 *
 * @param nextIndex the first entry the peer may lack.
 * @param since the heartbeat round from which on messages belong to this stream.
 */
internal class EntryStream(nextIndex: Long, since: Long, private val window: Int = WINDOW_BYTES) {
    private class Batch(val lastIndex: Long, val bytes: Int, val round: Long)

    /** The first entry that the peer is not known to have. */
    var nextIndex: Long = nextIndex
        private set

    private var since = since
    private var streaming = false
    private var sentThrough = nextIndex - 1L
    private val onTheirWay = ArrayDeque<Batch>()

    /** The entry that the next message to the peer names as the one before it. */
    val prevLogIndex: Long get() = if (streaming) sentThrough else nextIndex - 1L

    val bytesOnTheirWay: Int get() = onTheirWay.sumOf { it.bytes }

    /** Whether a batch of [bytes] can go now. */
    fun takes(bytes: Int): Boolean = onTheirWay.isEmpty() || streaming && bytesOnTheirWay + bytes <= window

    /** A batch that begins behind [prevLogIndex] was sent in [round]. */
    fun sent(lastIndex: Long, bytes: Int, round: Long) {
        onTheirWay += Batch(lastIndex, bytes, round)
        sentThrough = lastIndex
    }

    /** Begin again with a probe from [nextIndex]. [since] is a round that no message has carried yet. */
    fun restart(nextIndex: Long, since: Long) {
        this.nextIndex = nextIndex
        this.since = since
        streaming = false
        sentThrough = nextIndex - 1L
        onTheirWay.clear()
    }

    /**
     * The peer has all through [matchIndex]. Returns whether the answer shows that the probe is lost: then call [restart].
     */
    fun accepted(matchIndex: Long, echoedRound: Long): Boolean {
        if (echoedRound < since) return false
        val probe = if (streaming) null else onTheirWay.firstOrNull()
        if (probe != null && matchIndex < probe.lastIndex) return echoedRound > probe.round
        // The first answer to a probe says where the peer's log is, even if that is lower than it once was.
        nextIndex = if (streaming) maxOf(nextIndex, matchIndex + 1L) else matchIndex + 1L
        sentThrough = if (streaming) maxOf(sentThrough, matchIndex) else matchIndex
        streaming = true
        while (onTheirWay.isNotEmpty() && onTheirWay.first().lastIndex <= matchIndex) onTheirWay.removeFirst()
        return false
    }

    /**
     * Where to [restart] after the refusal [m], or `null` if it is to a message from before the last restart.
     *
     * A refusal in a stream says that something was lost on the way, and not that the peer lacks what it once took. If it
     * does lack that, it refuses the probe as well, and only then does the index go back, by §5.3's fast backup in [log].
     */
    fun restartAfter(m: RaftMessage.AppendEntriesResponse, log: List<LogEntry>): Long? = when {
        m.echoedRound < since -> null
        streaming -> nextIndex
        else -> nextIndexAfterFailure(nextIndex, m, log)
    }
}
