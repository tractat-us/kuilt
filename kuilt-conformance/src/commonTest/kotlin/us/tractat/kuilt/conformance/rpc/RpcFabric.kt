package us.tractat.kuilt.conformance.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.fabric.greeted

// The fabric that `docs/extending-fabrics.md` writes. The guide shows these three declarations as they stand here, and `RpcFabricConformanceTest`
// runs the whole contract over them.

class RpcConnection(private val session: RpcSession) : Connection {
    override val traits = LinkTraits(
        sends = FrameLimit.AtMost(session.maxMessageBytes),
        receives = FrameLimit.AtMost(session.maxMessageBytes),
        encrypted = Claim.No("the RPC runs in the clear"),
        flush = Flush.No("the RPC library does not say when a message has left"),
        path = Path.No("the RPC library does not watch the network"),
        native = emptySet(), // it brings no feature that kuilt would otherwise add
    )

    override val incoming: Flow<ByteArray> = session.messages

    override suspend fun send(frame: ByteArray) {
        try {
            session.send(frame)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // the caller's own cancellation goes on
            throw IllegalStateException("the RPC session is over", e)
        }
    }

    override suspend fun close() = session.close()

    override suspend fun abort() = session.cancel() // and not close(), which leaves a waiting send where it is
}

data class RpcAddress(val server: RpcServer) : Tag {
    override val sessionName: String get() = server.address
    override val peerKey: String get() = server.address
}

class RpcLoom(
    private val selfId: PeerId,
    private val dispatcher: CoroutineDispatcher,
    private val server: RpcServer? = null,
    private val settings: LinkSettings = LinkSettings(),
) : Loom {
    override fun capability() = TransportCapability(
        roles = ROLES,
        availability = FabricAvailability.Unknown("nobody has checked for a network"),
        encrypted = Claim.No("the RPC runs in the clear"),
        confirmsFlush = Claim.No("only a far end that reports what it has read can tell"),
        watchesPath = Claim.No("the RPC library does not watch the network"),
        reach = Reach.DIRECT,
        features = LinkFeatures.of { feature ->
            when (feature) {
                Paced -> FeatureSupport.Shared // `greeted` offers it on every link
                Replaceable -> FeatureSupport.None("a session of two has one link")
            }
        },
    )

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val session = when (rendezvous) {
            is Rendezvous.New -> requireNotNull(server) { "this loom has no server to host on" }.accept()
            is Rendezvous.Existing -> (rendezvous.tag as RpcAddress).server.connect()
        }
        return greeted(RpcConnection(session), rendezvous.selfId ?: selfId, dispatcher, ROLES, settings = settings)
    }

    private companion object {
        val ROLES = setOf(TransportRole.Data)
    }
}
