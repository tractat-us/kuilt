@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class InMemoryRaftNetwork(
    /**
     * The per-message payload limit reported to the engine via [RaftTransport.maxPayloadBytes],
     * or `null` (the default) for an effectively unbounded transport. A tiny value forces
     * InstallSnapshot to span many chunks so the chunking path is exercised in tests.
     *
     * **Mutable, and read live on every send** — a transport whose budget is fixed for the life of
     * the node cannot express the case `RaftEngine.checkProposeFitsTransport`'s own KDoc names:
     * *"`Seam.maxPayloadBytes` is a reading, not a lease: a mesh reports the minimum across its live
     * links, so a peer attaching over a tighter transport lowers it."* Lowering it mid-test is the
     * only route to the state where the `InstallSnapshot` envelope alone exhausts the budget and no
     * chunk can be sent at all (#2720). Every transport handed out by [transport] observes the
     * change, since both the published value and the enforcement below read this property rather
     * than a copy taken at construction.
     */
    var maxPayloadBytes: Int? = null,
    /**
     * Scope hosting delayed deliveries for links given a [setLinkLatency] — pass the test's
     * `backgroundScope` (via [RaftSimulation]'s `nodeScope`) so in-flight messages are dropped at
     * teardown. Required only when [setLinkLatency] is used; zero-latency links never touch it.
     */
    private val deliveryScope: CoroutineScope? = null,
) {
    private val channels = mutableMapOf<NodeId, Channel<RaftEnvelope>>()
    private val _peers = MutableStateFlow<Set<NodeId>>(emptySet())
    private val dropped = mutableSetOf<Pair<NodeId, NodeId>>()
    private val latencies = mutableMapOf<Pair<NodeId, NodeId>, Duration>()
    private val stopped = mutableMapOf<Pair<NodeId, NodeId>, CompletableDeferred<Unit>>()
    private val paced = mutableMapOf<Pair<NodeId, NodeId>, PacedLink>()
    private val nodeBudgets = mutableMapOf<NodeId, Int>()

    /**
     * Give [node]'s transport its own budget in place of the network-wide [maxPayloadBytes] — both
     * the value it publishes and the one its sends are held to (#2155).
     *
     * Real nodes routinely disagree: a mesh reports the minimum across its *own* live links, so a node
     * with one tight link publishes less than a peer with only fast ones. A single network-wide number
     * cannot express a forwarder whose budget is larger than its leader's, which is the only direction
     * in which a forwarder's own propose-time check is not enough.
     */
    fun setNodeMaxPayloadBytes(node: NodeId, bytes: Int) {
        nodeBudgets[node] = bytes
    }

    private fun budgetOf(node: NodeId): Int? = nodeBudgets[node] ?: maxPayloadBytes

    /** One decoded, in-order record of a send attempted on the network — see [recording] / [sent]. */
    internal data class Sent(val from: NodeId, val to: NodeId, val message: RaftMessage)

    /**
     * Opt-in message tap (default off, zero cost to every other test). When `true`, each attempted
     * send — *before* the drop filter, so it captures the sender's decision, not delivery — is decoded
     * and appended to [sent]. Used by the §3.10 leadership-transfer tests to observe *when* a leader
     * emits a `TimeoutNow` relative to the target catching up (issue #1229), a decision no external
     * cluster-state assertion can see under the deterministic in-order harness.
     */
    var recording: Boolean = false

    /** In-order log of decoded sends captured while [recording] is on. */
    internal val sent: MutableList<Sent> = mutableListOf()

    /** One frame this network refused for exceeding the [maxPayloadBytes] it publishes — see [overBudget]. */
    data class OverBudget(val from: NodeId, val to: NodeId, val bytes: Int, val limit: Int)

    /**
     * Every frame refused for exceeding [maxPayloadBytes], in order (#2150).
     *
     * The budget used to be **published but never enforced**: `transport()` reported it to the engine
     * and `sendTo` then carried a frame of any size. That made the whole class of "the engine minted a
     * frame larger than the transport it was told about" structurally invisible — a test could assert
     * an InstallSnapshot reassembled without ever proving its chunks fit, and the unbounded
     * AppendEntries batch of #2150 wedged a real follower while every simulation stayed green.
     *
     * Enforcement mirrors a budgeted [us.tractat.kuilt.core.Seam]: the seam raises `PayloadTooLarge`
     * and `SeamRaftTransport.sendTo` swallows it, because `RaftTransport.sendTo` is best-effort by
     * contract and `RaftEngine.send` invokes it unguarded. So the frame is dropped, not thrown — and
     * dropped **before** the partition filter, since a seam refuses on size independently of whether
     * the peer is reachable. A test asserting this list is empty is asserting the sender's arithmetic,
     * not the network's weather.
     */
    val overBudget: MutableList<OverBudget> = mutableListOf()

    /** Says of each message, as it is sent, whether the network loses it. It is still in [sent]. */
    internal var loses: ((Sent) -> Boolean)? = null

    /** Told of each message as it comes out of a link with a pace. With none, no message is decoded for it. */
    internal var arrived: ((Sent) -> Unit)? = null

    fun transport(id: NodeId): RaftTransport {
        val ch = Channel<RaftEnvelope>(Channel.UNLIMITED)
        channels[id] = ch
        _peers.update { it + id }
        val network = this
        return object : RaftTransport {
            override val selfId = id
            override val peers: StateFlow<Set<NodeId>> = _peers.asStateFlow()
            override val incoming: Flow<RaftEnvelope> = ch.receiveAsFlow()
            override val maxPayloadBytes: Int? get() = network.budgetOf(id)
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                fun decoded() = Sent(id, peer, raftCbor.decodeFromByteArray(RaftMessage.serializer(), message))
                if (recording) sent += decoded()
                val limit = network.budgetOf(id)
                if (limit != null && message.size > limit) {
                    // Refused on size, ahead of the partition filter — see [overBudget].
                    overBudget += OverBudget(id, peer, message.size, limit)
                    return
                }
                stopped[id to peer]?.await()
                if ((id to peer) in dropped || loses?.invoke(decoded()) == true) return
                paced[id to peer]?.let { return it.send(RaftEnvelope(id, message)) }
                handOver(id, peer, RaftEnvelope(id, message))
            }
        }
    }

    private suspend fun handOver(from: NodeId, to: NodeId, message: RaftEnvelope) {
        val latency = latencies[from to to]
        if (latency == null) {
            channels[to]?.send(message)
        } else {
            // Delayed delivery off the sender's actor loop, so latency never stalls the
            // engine. Constant per-link latency + FIFO virtual-time scheduling preserves
            // per-link message order.
            checkNotNull(deliveryScope).launch {
                delay(latency)
                channels[to]?.send(message)
            }
        }
    }

    fun partition(a: Set<NodeId>, b: Set<NodeId>) {
        a.forEach { from -> b.forEach { to -> dropped += from to to; dropped += to to from } }
    }

    fun heal() { dropped.clear() }
    fun dropLink(from: NodeId, to: NodeId) { dropped += from to to }

    /**
     * Give the directed link `from → to` a one-way delivery [latency] (virtual time). Deliveries are
     * launched on [deliveryScope] (required — fails fast here if absent) so the sender's actor loop
     * never stalls; constant latency preserves per-link FIFO order under [kotlinx.coroutines.test.StandardTestDispatcher].
     * An RTT > 0 makes a chunked InstallSnapshot's one-chunk-in-flight ack cycle consume virtual
     * time, so a multi-chunk transfer genuinely spans heartbeat intervals (issue #1226).
     */
    fun setLinkLatency(from: NodeId, to: NodeId, latency: Duration) {
        checkNotNull(deliveryScope) { "setLinkLatency requires a deliveryScope" }
        latencies[from to to] = latency
    }

    /**
     * Give the directed link `from → to` a pace. Its messages go one after another, each for as long as its size takes at
     * [bytesPerSecond]. `sendTo` returns once the link has taken the message, as a paced `Seam` does: it takes [window]
     * bytes ahead, and one message of any size when nothing else is on its way. A [setLinkLatency] comes on top. Called
     * again it changes the pace for what goes from now on, and the messages stay in their order.
     */
    fun setLinkPace(from: NodeId, to: NodeId, bytesPerSecond: Int, window: Int = 256 * 1024) {
        val scope = checkNotNull(deliveryScope) { "setLinkPace requires a deliveryScope" }
        paced[from to to]?.let { return it.become(bytesPerSecond, window) }
        paced[from to to] = PacedLink(bytesPerSecond, window) {
            arrived?.invoke(Sent(from, to, raftCbor.decodeFromByteArray(RaftMessage.serializer(), it.bytes)))
            handOver(from, to, it)
        }.also { scope.launch { it.carry() } }
    }

    /**
     * [to] stops reading what [from] sends: each such `sendTo` waits, as it does on a link whose far end has stopped,
     * until [resume]. A dropped link is the other case, where the send returns at once.
     */
    fun stopReading(from: NodeId, to: NodeId) {
        stopped[from to to] = CompletableDeferred()
    }

    /** End [stopReading]. What waited goes on its way. */
    fun resume(from: NodeId, to: NodeId) {
        stopped.remove(from to to)?.complete(Unit)
    }

    /** Inject [bytes] from [from] directly into [to]'s channel, bypassing all partition/drop rules. */
    suspend fun deliver(from: NodeId, to: NodeId, bytes: ByteArray) {
        channels[to]?.send(RaftEnvelope(from, bytes))
    }
}

/** A link that carries [bytesPerSecond] and takes [window] bytes ahead. See [InMemoryRaftNetwork.setLinkPace]. */
private class PacedLink(
    private var bytesPerSecond: Int,
    private var window: Int,
    private val deliver: suspend (RaftEnvelope) -> Unit,
) {
    private val queue = Channel<RaftEnvelope>(Channel.UNLIMITED)
    private val onItsWay = MutableStateFlow(0)

    fun become(bytesPerSecond: Int, window: Int) {
        this.bytesPerSecond = bytesPerSecond
        this.window = window
    }

    suspend fun send(message: RaftEnvelope) {
        val size = message.bytes.size
        onItsWay.first { it == 0 || it + size <= window }
        onItsWay.update { it + size }
        queue.send(message)
    }

    suspend fun carry() {
        var owed = Duration.ZERO   // a delay is a whole number of ms, which many small messages would feel
        for (message in queue) {
            val size = message.bytes.size
            owed += 1.seconds * (size.toDouble() / bytesPerSecond)
            val whole = owed.inWholeMilliseconds.milliseconds
            delay(whole)
            owed -= whole
            deliver(message)
            onItsWay.update { it - size }
        }
    }
}
