package us.tractat.kuilt.nw.sockets

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.FabricAvailability
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.sockets.MdnsDiscovery")

/** Java does not say when an interface comes or goes, so this is how long that can go unnoticed. */
internal val NETWORK_CHECK = 3.seconds

/** How long a network that could not be used is left alone. */
internal val AFTER_FAILURE = 5.seconds

internal val NAME_CHECK = 250.milliseconds

/** How long a change in who is nearby can go unnoticed. It only reads memory, so it does not slow down. */
internal val HEARING_CHECK = 500.milliseconds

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

    /**
     * Emits one name, though each network settles it on its own. An altered one is reported over the one asked
     * for, since altered is what the caller has to know.
     */
    override fun advertise(advertisement: Advertisement): Flow<String> = channelFlow {
        val names = MutableStateFlow(emptyMap<LocalNetwork, String>())
        launch {
            onEveryNetwork { network, responder ->
                try {
                    mayBlock { responder.publish(advertisement) }
                    while (true) {
                        // Being contested makes it unknown for a moment. What it was then stands until that is settled.
                        responder.publishedName?.let { name -> names.update { it + (network to name) } }
                        delay(NAME_CHECK)
                    }
                } finally {
                    names.update { it - network }
                }
            }
        }
        names.mapNotNull { held -> held.values.firstOrNull { it != advertisement.name } ?: held.values.firstOrNull() }
            .distinctUntilChanged()
            .collect { send(it) }
    }

    /**
     * Compares what every network has now with what was last said, over and over. JmDNS also announces changes,
     * but not all of them: nothing about a peer that comes back after a silence, nor about one that comes back on
     * another port. Whatever is missed here is put right half a second later.
     */
    override fun browse(serviceType: String): Flow<PeerSighting> = channelFlow {
        val heard = MutableStateFlow(emptyMap<LocalNetwork, List<FoundPeer>>())
        launch {
            onEveryNetwork { network, responder ->
                try {
                    mayBlock { responder.watch(serviceType) }
                    launch { askEverMoreSlowly(serviceType, responder) }
                    while (true) {
                        val now = responder.heard(serviceType)
                        heard.update { it + (network to now) }
                        delay(HEARING_CHECK)
                    }
                } finally {
                    heard.update { it - network }
                }
            }
        }
        var known = emptyMap<String, FoundPeer>()
        heard.collect { byNetwork ->
            val now = merged(byNetwork.values.flatten())
            changes(known, now).forEach { send(it) }
            known = now
        }
    }

    private suspend fun askEverMoreSlowly(serviceType: String, responder: MdnsResponder) {
        var pause = FIRST_ASK_AGAIN
        while (true) {
            delay(pause)
            mayBlock { responder.askAgain(serviceType) }
            pause = (pause * 2).coerceAtMost(SLOWEST_ASK_AGAIN)
        }
    }

    /** Runs [work] on each network for as long as this machine is on it. Ends only by being cancelled. */
    private suspend fun onEveryNetwork(work: suspend CoroutineScope.(LocalNetwork, MdnsResponder) -> Unit): Unit = coroutineScope {
        val running = LinkedHashMap<LocalNetwork, Job>()
        val failed = FailedNetworks()
        while (true) {
            running.values.removeAll { it.isCompleted }
            val here = mayBlock(networks)
            val wanted = here.onePerLink(current = running.filterValues { it.isActive }.keys, failed = failed.latestLast)
            running.filterKeys { it !in wanted }.values.forEach { it.cancel() }
            // One still closing on the same interface would take the new one's name for a rival, so that goes first.
            val busy = running.keys.map { it.device }
            wanted.filter { it.device !in busy }.forEach { running[it] = launch { onNetwork(it, failed, work) } }
            delay(NETWORK_CHECK)
        }
    }

    /** Whatever ends the work here, the network is left alone for a while, so a failure that recurs costs little. */
    private suspend fun onNetwork(network: LocalNetwork, failed: FailedNetworks, work: suspend CoroutineScope.(LocalNetwork, MdnsResponder) -> Unit) {
        val where = "device=${network.device} address=${network.address.hostAddress}/${network.prefixLength}"
        try {
            serve(network) { responder ->
                failed.forget(network)
                log.info { "nw.mdns.joined $where" }
                work(network, responder)
            }
            log.warn { "nw.mdns.broken $where retryIn=$AFTER_FAILURE" }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            log.warn(failure) { "nw.mdns.failed $where retryIn=$AFTER_FAILURE" }
        }
        failed.add(network)
        delay(AFTER_FAILURE)
    }

    /** Runs [work] with a responder until that breaks down, and does not finish until it is closed. */
    private suspend fun serve(network: LocalNetwork, work: suspend CoroutineScope.(MdnsResponder) -> Unit) {
        // Cancelled while opening, it would otherwise open a responder and lose it.
        val responder = withContext(NonCancellable) { mayBlock { open(network) } }
        try {
            coroutineScope {
                val working = launch { work(responder) }
                while (responder.isWorking) delay(NETWORK_CHECK)
                working.cancel()
            }
        } finally {
            withContext(NonCancellable) { mayBlock { responder.close() } }
        }
    }

    private suspend fun <T> mayBlock(body: () -> T): T = withContext(blocking) { body() }
}

/** The networks that have failed since they last worked. */
private class FailedNetworks {
    private val networks = MutableStateFlow(emptyList<LocalNetwork>())
    val latestLast: List<LocalNetwork> get() = networks.value

    fun add(network: LocalNetwork): Unit = networks.update { it - network + network }
    fun forget(network: LocalNetwork): Unit = networks.update { it - network }
}
