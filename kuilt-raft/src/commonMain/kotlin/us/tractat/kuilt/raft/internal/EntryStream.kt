package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.LogEntry

/** The most bytes of entries in one [RaftMessage.AppendEntries] (#4833). One entry larger than that goes alone. */
internal const val BATCH_BYTES: Int = 4 * 1024

/**
 * The bytes of entries that may always be on their way to one peer (#4833), and all that a slow link gets. One entry larger
 * than that goes when nothing else does.
 */
internal const val SMALLEST_WINDOW_BYTES: Int = 64 * 1024

/**
 * The most bytes of entries on their way to one peer whose answers come quickly. It bounds what waits for a peer that stops
 * reading, and what goes twice after a loss. In a round trip of 50 ms it is 20 MiB each second. A load above that makes a
 * backlog that grows.
 *
 * So does a way back that is too narrow for the answers. Each batch gets one of 54 bytes, and those that a transport has taken
 * are no longer merged. That is about 1.3% of the load. For 1 KiB 1000 times a second, 100 KB/s back is plenty. At 25 KB/s a
 * commit takes up to 0.8 s, and at 12 KB/s the backlog grows for as long as the load lasts.
 */
internal const val LARGEST_WINDOW_BYTES: Int = 1024 * 1024

/** After a late answer a batch goes alone again, but no sooner than so many heartbeats after the last one that did. */
private const val HEARTBEATS_BETWEEN_LONE_BATCHES = 16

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
 * that does not can make this wrong, and then the peer gets some entries more than once, which changes nothing in its log.
 *
 * **This needs something of the peer:** an answer that takes the place of one that still waited must say no less than that
 * one did, as [PeerOutboxes] has it. If it said only what the heartbeat covered, the leader would take each probe for lost,
 * and the peer would never catch up.
 *
 * **One loss is one restart.** Behind a lost batch every later one is refused too. The leader steps the heartbeat round at
 * each [restart], so an answer that echoes an earlier round is to a message from before it, and says nothing of a loss.
 * But what the peer has it has, so such an answer counts if it covers the probe: that one was late, and not lost.
 *
 * **The window grows while answers come quickly.** With a fixed one, a load of more than that in each round trip would make a
 * backlog that grows for as long as the load lasts. A full window whose answers are quick grows by what they cover. A late
 * answer takes it back to the smallest, since then more on its way would only wait on the link, and a read would wait behind
 * it. Late is measured in heartbeats, against how long a batch takes that goes alone. That one does not wait for others, so
 * a long distance or a busy way back does not count as late.
 *
 * It sends nothing and decides nothing about the commit. Like the other per-peer state it is used by the engine's loop only.
 *
 * @param nextIndex the first entry the peer may lack.
 * @param since the heartbeat round from which on messages belong to this stream.
 * @param patience an answer is late if it takes more than so many heartbeats longer than a batch alone does.
 */
internal class EntryStream(
    nextIndex: Long,
    since: Long,
    private val patience: Int,
    private val smallest: Int = SMALLEST_WINDOW_BYTES,
    private val largest: Int = LARGEST_WINDOW_BYTES,
) {
    /**
     * @property sentAt how many heartbeats there had been.
     * @property filled whether another batch of its size would not have fitted behind it.
     * @property alone whether nothing else was on its way, nor followed before the answer.
     */
    private class Batch(val lastIndex: Long, val bytes: Int, val round: Long, val sentAt: Int, val filled: Boolean, val alone: Boolean)

    /** The first entry that the peer is not known to have. */
    var nextIndex: Long = nextIndex
        private set

    private var since = since
    private var streaming = false
    private var sentThrough = nextIndex - 1L
    private val onTheirWay = ArrayDeque<Batch>()

    /** All that this knows of time. */
    private var heartbeats = 0

    /** How many heartbeats the last batch took that went alone, and when that was. */
    private var aloneTook = 0
    private var aloneAt = 0
    private var nextGoesAlone = false

    /** The most bytes that may be on their way now. */
    var window: Int = smallest
        private set

    /** The entry that the next message to the peer names as the one before it. */
    val prevLogIndex: Long get() = if (streaming) sentThrough else nextIndex - 1L

    var bytesOnTheirWay: Int = 0
        private set

    /** Whether a batch of [bytes] can go now. */
    fun takes(bytes: Int): Boolean = onTheirWay.isEmpty() || streaming && !nextGoesAlone && bytesOnTheirWay + bytes <= window

    /** Heartbeats are due. Not told of a message that goes between two of them. */
    fun heartbeat() {
        heartbeats++
    }

    /** A batch that begins behind [prevLogIndex] was sent in [round]. */
    fun sent(lastIndex: Long, bytes: Int, round: Long) {
        val alone = !streaming || nextGoesAlone
        bytesOnTheirWay += bytes
        onTheirWay += Batch(lastIndex, bytes, round, heartbeats, filled = bytesOnTheirWay + bytes > window, alone)
        sentThrough = lastIndex
    }

    /** Begin again with a probe from [nextIndex]. [since] is a round that no message has carried yet. */
    fun restart(nextIndex: Long, since: Long) {
        this.nextIndex = nextIndex
        this.since = since
        streaming = false
        sentThrough = nextIndex - 1L
        onTheirWay.clear()
        bytesOnTheirWay = 0
        window = smallest
        nextGoesAlone = false
    }

    /**
     * The peer has all through [matchIndex]. Returns whether the answer shows that the probe is lost: then call [restart].
     */
    fun accepted(matchIndex: Long, echoedRound: Long): Boolean {
        val probe = if (streaming) null else onTheirWay.firstOrNull()
        if (echoedRound < since && matchIndex < (probe?.lastIndex ?: nextIndex)) return false
        if (probe != null && matchIndex < probe.lastIndex) return echoedRound > probe.round
        streaming = true
        nextIndex = maxOf(nextIndex, matchIndex + 1L)
        sentThrough = maxOf(sentThrough, matchIndex)
        val arrived = buildList {
            while (onTheirWay.isNotEmpty() && onTheirWay.first().lastIndex <= matchIndex) add(onTheirWay.removeFirst())
        }
        if (arrived.isNotEmpty()) resize(arrived)
        return false
    }

    /** One answer said that the peer has [arrived]. */
    private fun resize(arrived: List<Batch>) {
        val bytes = arrived.sumOf { it.bytes }
        bytesOnTheirWay -= bytes
        val last = arrived.last()
        val took = heartbeats - last.sentAt
        when {
            last.alone -> {
                // One that is itself more than a window takes long on a slow link. Against that, nothing would be late.
                if (last.bytes <= smallest) aloneTook = took
                aloneAt = heartbeats
                nextGoesAlone = false
            }
            took > aloneTook + patience -> {
                window = smallest
                nextGoesAlone = heartbeats - aloneAt >= HEARTBEATS_BETWEEN_LONE_BATCHES
            }
            arrived.any { it.filled } -> window = minOf(window + bytes, largest)
        }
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
