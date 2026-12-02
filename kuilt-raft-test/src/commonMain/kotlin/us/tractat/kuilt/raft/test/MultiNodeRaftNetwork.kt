package us.tractat.kuilt.raft.test

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftEnvelope
import us.tractat.kuilt.raft.RaftTransport
import kotlin.coroutines.cancellation.CancellationException

/**
 * An in-process [RaftTransport] network backed by [Channel]s — the published equivalent of the
 * `:kuilt-raft` private test network. Obtain a per-node transport via [transport]; control
 * network partitions via [partition], [dropLink], and [heal].
 *
 * Designed for use with [MultiNodeRaftSim]: call [MultiNodeRaftSim.network] to reach this instance
 * rather than constructing it directly unless you need manual wiring.
 *
 * ## Partition control
 *
 * - [partition] — drop all messages in both directions between two sets of nodes.
 * - [dropLink] — drop messages from one node to another (unidirectional).
 * - [heal] — restore all links (clear every drop rule).
 *
 * Dropped messages are silently discarded; no error is delivered to the sender. This mirrors
 * real network behaviour where a partitioned peer is simply unreachable.
 *
 * @param maxPayloadBytes Reported to the engine via [RaftTransport.maxPayloadBytes]. `null`
 *   (default) means unbounded. A small value forces [us.tractat.kuilt.raft.Committed.Install]
 *   snapshot chunking to span multiple messages — useful for exercising the chunk-reassembly path.
 */
public class MultiNodeRaftNetwork(
    private val maxPayloadBytes: Int? = null,
) {
    /** Guards [channels], [dropped] and [sendsAttempted]; nothing suspends while it is held. */
    private val lock = reentrantLock()
    private val channels = mutableMapOf<NodeId, Channel<RaftEnvelope>>()
    private val _peers = MutableStateFlow<Set<NodeId>>(emptySet())
    private val dropped = mutableSetOf<Pair<NodeId, NodeId>>()
    private val sendsAttempted = mutableMapOf<NodeId, Long>()

    /**
     * How many [RaftTransport.sendTo] calls have targeted [to] so far, counted before any drop or
     * delivery — so a test can assert that a window it holds open really carried traffic.
     */
    internal fun sendsAttemptedTo(to: NodeId): Long = lock.withLock { sendsAttempted[to] ?: 0L }

    /**
     * Return a [RaftTransport] for [id], registering it with the network so other nodes can send
     * to it. Call once per node before constructing [us.tractat.kuilt.raft.RaftNode].
     */
    public fun transport(id: NodeId): RaftTransport {
        val ch = Channel<RaftEnvelope>(
            capacity = DeliveryPolicy.DEFAULT_CAPACITY,
            onBufferOverflow = BufferOverflow.SUSPEND,
        )
        lock.withLock { channels[id] = ch }
        _peers.update { it + id }
        val limit = maxPayloadBytes
        return object : RaftTransport {
            override val selfId: NodeId = id
            override val peers: StateFlow<Set<NodeId>> = _peers.asStateFlow()
            override val incoming: Flow<RaftEnvelope> = ch.receiveAsFlow()
            override val maxPayloadBytes: Int? = limit
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                val inbox = lock.withLock {
                    sendsAttempted[peer] = (sendsAttempted[peer] ?: 0L) + 1
                    channels[peer].takeIf { (id to peer) !in dropped }
                }
                if (inbox != null) offer(inbox, RaftEnvelope(id, message))
            }
        }
    }

    /**
     * Take [id] off the network, as a crash does (#3910). Later sends to [id] are dropped as a
     * partition drops them, until [transport] registers it afresh; left registered, its undrained
     * inbox filled and parked the leader's send to it, which froze the leader's whole loop. The
     * inbox is cancelled rather than closed because a close resumes waiting receivers, not waiting
     * senders: a sender already parked on a full inbox would wait for a receiver that never comes.
     */
    internal fun unregister(id: NodeId) {
        lock.withLock { channels.remove(id) }?.cancel(CancellationException("$id is down"))
    }

    private suspend fun offer(inbox: Channel<RaftEnvelope>, envelope: RaftEnvelope) {
        try {
            inbox.send(envelope)
        } catch (_: CancellationException) {
            // Mine propagates. Otherwise the inbox was cancelled by [unregister] while this send
            // was parked or in flight; drop the message, as a down peer would.
            currentCoroutineContext().ensureActive()
        }
    }

    /**
     * Partition nodes into two groups — messages in both directions between any node in [a] and
     * any node in [b] are silently dropped.
     */
    public fun partition(a: Set<NodeId>, b: Set<NodeId>) {
        lock.withLock { a.forEach { from -> b.forEach { to -> dropped += from to to; dropped += to to from } } }
    }

    /** Drop all messages from [from] to [to] (unidirectional). */
    public fun dropLink(from: NodeId, to: NodeId) { lock.withLock { dropped += from to to } }

    /** Restore all links — clear every drop and partition rule. */
    public fun heal() { lock.withLock { dropped.clear() } }

    /**
     * Inject [bytes] from [from] directly into [to]'s channel, bypassing all partition and drop
     * rules. Used in edge-case tests that need to deliver a specific crafted message regardless of
     * current partition state.
     */
    public suspend fun deliver(from: NodeId, to: NodeId, bytes: ByteArray) {
        val inbox = lock.withLock { channels[to] } ?: return
        offer(inbox, RaftEnvelope(from, bytes))
    }
}
