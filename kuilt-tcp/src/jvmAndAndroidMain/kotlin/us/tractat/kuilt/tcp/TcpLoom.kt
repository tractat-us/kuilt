package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.checkNotUnderTestDispatcher
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.fabric.greeted
import kotlin.coroutines.CoroutineContext

/**
 * A [Loom] backed by a raw TCP socket — the headline of the pluggable fabric kit.
 *
 * A proprietary stream RPC becomes a kuilt fabric in a handful of transport lines:
 * obtain a connected [io.ktor.network.sockets.Socket], adapt it to a [Connection] with
 * [tcpConnection] (Ktor channel → kotlinx-io Source/Sink → `framed()`), then hand that to
 * [greeted], kuilt's shared link layer, which returns a 2-peer [Seam].
 *
 * **[weave] returns once the far end has let this end in,** or throws and has cut the socket. A far end that connects
 * and says nothing is a [us.tractat.kuilt.core.fabric.HelloAbsentException] after 10 s. [greeted] lists the rest.
 *
 * **A far end that reads slowly is kept, and one that has stopped is let go,** when both ends run a kuilt that
 * offers it. An older kuilt, or a program written against `docs/tcp-wire.md` that sets no flag, gets the link that such
 * programs always had: frames both ways, and no limit on a far end that takes nothing.
 *
 * Construct with [host] (accepts one connection on a bound [ServerSocket]) or
 * [join] (dials a [TcpAddress]). The dispatcher that schedules the seam's read/write
 * loops is a real production dispatcher — TCP is real-network IO with no virtual clock;
 * the seam is thread-safe via atomics/locks, so the dispatcher is the scheduler, not a
 * mutex. Blocking socket reads run on [ioDispatcher] (see [tcpConnection]), so the scheduling
 * dispatcher only serialises seam state, never blocks on the wire.
 *
 * The woven seam presents [Rendezvous.selfId] when the rendezvous chooses one, and the loom's own
 * `selfId` otherwise. Identity crosses in [greeted]'s in-band Hello, so the far end learns the
 * chosen id off the wire and nothing about the [TcpAddress] changes (#3954).
 *
 * The woven seam's inbox obeys a [DeliveryPolicy], defaulting to [DeliveryPolicy.Reliable].
 *
 * [weave] guards against accidental virtual-time construction: building this real-IO seam
 * under a `kotlinx.coroutines.test.TestDispatcher` fails loudly (see
 * [checkNotUnderTestDispatcher]) — under virtual time the blocking socket IO would never
 * advance, deadlocking the test silently. Use an in-memory `connectionPair()`-backed seam (or
 * `greeted`/`meshSeam` over in-memory conns) for virtual-time tests instead.
 */
public class TcpLoom internal constructor(
    private val selfId: PeerId,
    private val selector: SelectorManager,
    private val seamDispatcher: CoroutineContext,
    private val ioDispatcher: CoroutineDispatcher,
    private val policy: DeliveryPolicy,
    private val serverSocket: ServerSocket?,
    private val linkSettings: LinkSettings,
) : Loom {
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = TCP_ROLES,
            availability = FabricAvailability.Available,
            encrypted = Claim.No("plain TCP encrypts nothing"),
            confirmsFlush = Claim.Yes,
            watchesPath = Claim.No("a socket is not told when the network under it goes"),
            reach = Reach.DIRECT,
            features = LinkFeatures.of { feature ->
                when (feature) {
                    Paced -> FeatureSupport.Shared
                    Replaceable -> FeatureSupport.None("a session of two has one link")
                }
            },
        )

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        // The real-IO TCP seam must never be built under a virtual TestDispatcher — its blocking
        // socket reads would never advance under virtual time, deadlocking the test silently. The
        // in-memory LinkSeam/MeshSeam are virtual-time-safe by design and deliberately omit this.
        checkNotUnderTestDispatcher(
            scope = CoroutineScope(seamDispatcher),
            typeName = "TcpLoom",
            substitute = "an in-memory connectionPair()/identified() seam",
            strict = true,
            expectVirtualTime = false,
        )
        val socket = when (rendezvous) {
            is Rendezvous.New -> requireNotNull(serverSocket) {
                "TcpLoom.host requires a bound ServerSocket"
            }.accept()
            is Rendezvous.Existing -> {
                val address = rendezvous.tag
                require(address is TcpAddress) { "TcpLoom only joins a TcpAddress, got ${address::class}" }
                aSocket(selector).tcp().connect(address.host, address.port)
            }
        }
        return open(tcpConnection(socket, ioDispatcher), rendezvous.selfId ?: selfId)
    }

    /**
     * On [ioDispatcher], since the greeting's time limit runs on its caller's clock. A test's virtual clock would jump
     * past it while the socket is still at work.
     */
    private suspend fun open(link: Connection, selfId: PeerId): Seam {
        var opened: Seam? = null
        return try {
            withContext(ioDispatcher) {
                greeted(link, selfId, seamDispatcher, TCP_ROLES, policy, linkSettings).also { opened = it }
            }
        } catch (failure: Throwable) {
            // A caller that is cancelled on the way back never gets the seam, so nobody else can close it. One that is
            // cancelled before a thread was free has not begun the greeting, which would have cut the link.
            withContext(NonCancellable) {
                try {
                    val seam = opened
                    if (seam != null) seam.close() else link.abort()
                } catch (_: Throwable) {
                    // The failure in hand is the one to report.
                }
            }
            throw failure
        }
    }

    public companion object {
        private val TCP_ROLES = setOf(TransportRole.Data)

        /**
         * A host loom: [weave] of [Rendezvous.New] accepts one connection on the
         * already-bound [serverSocket]. Bind the socket with
         * `aSocket(selector).tcp().bind(host, port)` before calling [host].
         */
        public fun host(
            serverSocket: ServerSocket,
            selfId: PeerId,
            selector: SelectorManager,
            seamDispatcher: CoroutineContext = Dispatchers.Default.limitedParallelism(1),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        ): TcpLoom = TcpLoom(selfId, selector, seamDispatcher, ioDispatcher, policy, serverSocket, LinkSettings())

        /** A joiner loom: [weave] of [Rendezvous.Existing] dials the tag's [TcpAddress]. */
        public fun join(
            selfId: PeerId,
            selector: SelectorManager,
            seamDispatcher: CoroutineContext = Dispatchers.Default.limitedParallelism(1),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        ): TcpLoom = TcpLoom(selfId, selector, seamDispatcher, ioDispatcher, policy, serverSocket = null, LinkSettings())
    }
}
