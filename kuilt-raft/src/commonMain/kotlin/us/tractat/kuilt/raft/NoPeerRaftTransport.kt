package us.tractat.kuilt.raft

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

private val log = KotlinLogging.logger("us.tractat.kuilt.raft.NoPeerRaftTransport")

/**
 * A [RaftTransport] that reaches nobody: [peers] is always empty, [incoming] ends at once, and
 * [sendTo] drops its message.
 *
 * Use it for a group of one, such as a server that keeps its decisions in a Raft log on its own
 * disk. The sole voter is its own majority, so it elects itself and commits with no network.
 *
 * **Pass the same [selfId] after every restart.** The node records votes and the term's leader
 * ([RaftStorage.leaderForTerm]) under this id, in storage that outlives the process. Under a new id
 * the restored node is a stranger to its own records, and to a [ClusterConfig] that names the old one.
 * [SeamRaftTransport] takes its id from the seam, which may mint a fresh one per session.
 *
 * **It cannot serve a group of two or more voters.** Such a node never reaches a majority, so it
 * never leads and a `propose` waits forever. The one other use is as the inner transport of a
 * decorator that carries every message itself, as `clusterClient` does.
 *
 * @sample us.tractat.kuilt.raft.sampleNoPeerRaftTransport
 * @param selfId This node's stable id. Must match its entry in [ClusterConfig].
 */
public class NoPeerRaftTransport(override val selfId: NodeId) : RaftTransport {
    override val peers: StateFlow<Set<NodeId>> = MutableStateFlow(emptySet<NodeId>()).asStateFlow()

    override val incoming: Flow<RaftEnvelope> = emptyFlow()

    override suspend fun sendTo(peer: NodeId, message: ByteArray) {
        log.debug { "raft.send.drop self=${selfId.value} to=${peer.value} reason=no-peers" }
    }
}
