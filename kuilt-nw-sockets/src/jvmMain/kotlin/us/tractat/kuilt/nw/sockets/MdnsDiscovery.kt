package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.FabricAvailability
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds


/** Java does not say when an interface comes or goes, so this is how long that can go unnoticed. */
internal val NETWORK_CHECK = 3.seconds

/** How long a network that could not be used is left alone. */
internal val AFTER_FAILURE = 5.seconds

internal val NAME_CHECK = 250.milliseconds

private val FIRST_ASK_AGAIN = 5.seconds
private val SLOWEST_ASK_AGAIN = 60.seconds

/**
 * [PeerDiscovery] over multicast DNS on every network this machine is on, as one. Networks may come and go
 * while it runs. An advertisement and a browse each have an [MdnsResponder] of their own on each network, so
 * neither can disturb the other.
 *
 * Neither flow ends or fails by itself. While there is no network they wait for one, and one that cannot be
 * used is tried again.
 *
 * @param networks what this machine is on now.
 * @param open starts a responder on one of them.
 * @param blocking runs what blocks. Closing a responder can hold one of its threads for ten seconds.
 */
internal class MdnsDiscovery(
    private val networks: () -> List<LocalNetwork>,
    private val open: (LocalNetwork) -> MdnsResponder,
    private val blocking: CoroutineDispatcher,
) : PeerDiscovery {

    /** A network that drops multicast looks exactly like one with nobody on it. */
    override val availability: FabricAvailability = FabricAvailability.Unknown(
        "peers are found by multicast, and a firewall or a guest network can block that without saying so",
    )

    override fun advertise(advertisement: Advertisement): Flow<String> = channelFlow {
        onEveryNetwork { responder ->
            responder.publish(advertisement)
            while (true) {
                responder.publishedName?.let { send(it) }
                delay(NAME_CHECK)
            }
        }
    }

    override fun browse(serviceType: String): Flow<PeerSighting> = channelFlow {
        onEveryNetwork { responder ->
            responder.watch(serviceType) { trySend(it) }
            awaitCancellation()
        }
    }

    /** Every network there is at the start. */
    private suspend fun onEveryNetwork(work: suspend (MdnsResponder) -> Unit): Unit = coroutineScope {
        withContext(blocking) { networks() }.forEach { network ->
            launch {
                val responder = withContext(blocking) { open(network) }
                try {
                    work(responder)
                } finally {
                    withContext(blocking) { responder.close() }
                }
            }
        }
    }
}
