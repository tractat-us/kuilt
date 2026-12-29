@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft.internal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftTransport

private val log = KotlinLogging.logger("us.tractat.kuilt.raft.PeerOutboxes")

/**
 * Sends to each peer on its own, so a peer that has stopped reading holds up nobody else (#4572).
 *
 * A transport may keep `sendTo` waiting for as long as its link waits, which can be many seconds. The engine used to
 * wait with it, and the leader's other followers then got no heartbeat. Now [send] never waits. While one message is
 * on its way to a peer, later ones for that peer wait here.
 *
 * **What waits stays small.** Of most kinds only the newest message is kept, in the place of the one before: see
 * [onlyNewestCounts]. To Raft, the one it replaces is a lost message, and Raft sends again. So a peer that does not
 * read costs at most one message of each of those kinds, the batches of entries, and every [RaftMessage.Forward] and
 * [RaftMessage.ForwardResponse], which are not sent again. The batches together hold at most [LARGEST_WINDOW_BYTES] of entries, or
 * one entry that is larger: the engine sends no more until the peer answers, and takes back what waits when it begins again.
 * The messages around them add about 80 bytes each. That counts when each holds one small entry: with commands of 16 bytes,
 * 1784 KiB waited.
 *
 * **After the engine closes**, what waits is still sent, as it was before the close. Cancelling [scope] ends it all.
 *
 * Safe to call from any coroutine: the engine's loop sends, and so does the reply to a forward.
 *
 * @param failed told of what [transport] throws, never as a cancellation: thrown again, one would end the engine without
 *   a word. After it, nothing more is sent to that peer. Only a refused [RaftMessage.ForwardResponse] is not told of. It
 *   is one caller's answer, that caller has its own time limit, and the leader goes on.
 */
internal class PeerOutboxes(
    private val transport: RaftTransport,
    private val scope: CoroutineScope,
    private val failed: (Throwable) -> Unit,
) {
    private val lock = reentrantLock()

    /** What waits for each peer that has a message on its way. A peer with none on its way has no entry. */
    private val waiting = mutableMapOf<NodeId, ArrayDeque<RaftMessage>>()

    /** Send [message] to [peer], after what was sent there before. Returns without waiting for the peer. */
    fun send(peer: NodeId, message: RaftMessage) {
        val first = lock.withLock {
            val queue = waiting[peer]
            if (queue == null) waiting[peer] = ArrayDeque() else queue.put(message.detached())
            queue == null
        }
        // Undispatched, so a transport that does not wait has the message before this returns.
        if (first) scope.launch(start = CoroutineStart.UNDISPATCHED) { sendAll(peer, message) }
    }

    private suspend fun sendAll(peer: NodeId, first: RaftMessage) {
        try {
            var next: RaftMessage? = first
            while (next != null) {
                deliver(peer, next)
                next = takeNext(peer)
            }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            failed(
                if (failure is CancellationException) IllegalStateException("the transport cancelled a send", failure)
                else failure,
            )
        }
    }

    private suspend fun deliver(peer: NodeId, message: RaftMessage) {
        try {
            transport.sendTo(peer, raftCbor.encodeToByteArray(message))
        } catch (refused: Exception) {
            currentCoroutineContext().ensureActive()
            if (message !is RaftMessage.ForwardResponse) throw refused
            log.debug(refused) { "the answer to a forward from ${peer.value} is lost: the transport refused it" }
        }
    }

    /**
     * Take back a [RaftMessage.TimeoutNow] that still waits for [peer], since the transfer it belongs to has ended. Sent
     * later it would unseat a leader that has told its caller that it stays.
     */
    fun withdrawTimeoutNow(peer: NodeId) {
        lock.withLock { waiting[peer]?.removeAll { it is RaftMessage.TimeoutNow } }
    }

    /**
     * Take back the entries and heartbeats that still wait for [peer], or for every peer: the leader begins again with other
     * ones, or leads no more.
     */
    fun withdrawAppendEntries(peer: NodeId? = null) {
        lock.withLock {
            val queues = if (peer == null) waiting.values else listOfNotNull(waiting[peer])
            queues.forEach { queue -> queue.removeAll { it is RaftMessage.AppendEntries } }
        }
    }

    private fun takeNext(peer: NodeId): RaftMessage? = lock.withLock {
        val next = waiting.getValue(peer).removeFirstOrNull()
        if (next == null) waiting.remove(peer)
        next
    }

    /**
     * In place, and not at the end: a kind that is renewed often would otherwise never reach the front. A heartbeat behind
     * which entries or a chunk of a snapshot wait goes to the end all the same, since it says what was sent before it
     * ([EntryStream], [SnapshotSender.lost]). Those are as good a sign of life. So does the answer to one, behind the answer
     * to a chunk.
     */
    private fun ArrayDeque<RaftMessage>.put(message: RaftMessage) {
        val older = if (message.onlyNewestCounts) indexOfFirst { it::class == message::class && it.onlyNewestCounts } else -1
        when {
            older < 0 -> addLast(message)
            subList(older, size).any { message.speaksOf(it) } -> {
                val replaced = removeAt(older)
                addLast(message.withWhatItReplaces(replaced))
            }
            else -> this[older] = message.withWhatItReplaces(this[older])
        }
    }
}

/**
 * Whether a newer message of this kind says all that matters. Raft sends these again when one is lost, or asks again
 * for the answer. A forwarded proposal and its answer are each sent once, and a caller waits for them. Each batch of
 * entries begins behind the one before it, so none can stand for another.
 */
private val RaftMessage.onlyNewestCounts: Boolean
    get() = when (this) {
        is RaftMessage.Forward,
        is RaftMessage.ForwardResponse -> false
        is RaftMessage.AppendEntries -> entries.isEmpty()
        is RaftMessage.AppendEntriesResponse,
        is RaftMessage.InstallSnapshot,
        is RaftMessage.InstallSnapshotResponse,
        is RaftMessage.PreVote,
        is RaftMessage.PreVoteResponse,
        is RaftMessage.RequestVote,
        is RaftMessage.RequestVoteResponse,
        is RaftMessage.TimeoutNow -> true
    }

/** Whether the far end reads this message as sent after [earlier], and would take [earlier] for lost if it came later. */
private fun RaftMessage.speaksOf(earlier: RaftMessage): Boolean = when (this) {
    is RaftMessage.AppendEntries ->
        earlier is RaftMessage.InstallSnapshot || earlier is RaftMessage.AppendEntries && earlier.entries.isNotEmpty()
    is RaftMessage.AppendEntriesResponse -> earlier is RaftMessage.InstallSnapshotResponse
    else -> false
}

/**
 * This answer, saying no less than [older], whose place it takes. Without that an [EntryStream] would take its probe for lost.
 * It is true: within a term a leader only adds to its log, so what matched it still does.
 */
private fun RaftMessage.withWhatItReplaces(older: RaftMessage): RaftMessage =
    if (this is RaftMessage.AppendEntriesResponse && older is RaftMessage.AppendEntriesResponse && success && older.success && term == older.term) {
        copy(matchIndex = maxOf(matchIndex, older.matchIndex))
    } else {
        this
    }

/** This message, apart from the log. The entries can be a view of the engine's log, which changes while this waits. */
private fun RaftMessage.detached(): RaftMessage =
    if (this is RaftMessage.AppendEntries) copy(entries = entries.toList()) else this
