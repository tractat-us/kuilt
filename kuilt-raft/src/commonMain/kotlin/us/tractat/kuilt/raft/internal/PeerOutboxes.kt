@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft.internal

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftTransport

/**
 * Sends to each peer on its own, so a peer that has stopped reading holds up nobody else (#4572).
 *
 * A transport may keep `sendTo` waiting for as long as its link waits, which can be many seconds. The engine used to
 * wait with it, and the leader's other followers then got no heartbeat. Now [send] never waits. While one message is
 * on its way to a peer, later ones for that peer wait here.
 *
 * **What waits stays small.** Of most kinds only the newest message is kept, in the place of the one before: see
 * [onlyNewestCounts]. To Raft, the one it replaces is a lost message, and Raft sends again. So a peer that does not
 * read costs at most one message of each of those kinds, and every [RaftMessage.Forward] and
 * [RaftMessage.ForwardResponse], which are not sent again.
 *
 * **After the engine closes**, what waits is still sent, as it was before the close. Cancelling [scope] ends it all.
 *
 * Safe to call from any coroutine: the engine's loop sends, and so does the reply to a forward.
 *
 * @param failed told of anything that [transport] throws. After it, nothing more is sent to that peer.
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
                transport.sendTo(peer, raftCbor.encodeToByteArray(next))
                next = takeNext(peer)
            }
        } catch (failure: Throwable) {
            failed(failure)
        }
    }

    private fun takeNext(peer: NodeId): RaftMessage? = lock.withLock {
        val next = waiting.getValue(peer).removeFirstOrNull()
        if (next == null) waiting.remove(peer)
        next
    }

    /** In place, and not at the end: a kind that is renewed often would otherwise never reach the front. */
    private fun ArrayDeque<RaftMessage>.put(message: RaftMessage) {
        val older = if (message.onlyNewestCounts) indexOfFirst { it::class == message::class } else -1
        if (older >= 0) this[older] = message else addLast(message)
    }
}

/**
 * Whether a newer message of this kind says all that matters. Raft sends these again when one is lost, or asks again
 * for the answer. A forwarded proposal and its answer are each sent once, and a caller waits for them.
 */
private val RaftMessage.onlyNewestCounts: Boolean
    get() = when (this) {
        is RaftMessage.Forward,
        is RaftMessage.ForwardResponse -> false
        is RaftMessage.AppendEntries,
        is RaftMessage.AppendEntriesResponse,
        is RaftMessage.InstallSnapshot,
        is RaftMessage.InstallSnapshotResponse,
        is RaftMessage.PreVote,
        is RaftMessage.PreVoteResponse,
        is RaftMessage.RequestVote,
        is RaftMessage.RequestVoteResponse,
        is RaftMessage.TimeoutNow -> true
    }

/** This message, apart from the log. The entries can be a view of the engine's log, which changes while this waits. */
private fun RaftMessage.detached(): RaftMessage =
    if (this is RaftMessage.AppendEntries) copy(entries = entries.toList()) else this
