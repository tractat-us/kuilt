package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/** The networks a pretend machine is on, and every responder opened on them, in order. */
internal class FakeMdns(vararg networks: LocalNetwork) {
    var here: List<LocalNetwork> = networks.toList()

    /** Opening a responder on one of these fails. */
    var refusing: Set<LocalNetwork> = emptySet()

    /** While set, a responder no sooner opens than it breaks. */
    var breaksAtOnce: Boolean = false
    val opened = mutableListOf<FakeResponder>()

    fun open(network: LocalNetwork): MdnsResponder {
        if (network in refusing) throw IOException("port taken")
        // What JmDNS cannot take: a second one on an interface would contest the name the first still holds.
        check(opened.none { it.network.device == network.device && !it.isClosed }) { "opened ${network.device} twice" }
        return FakeResponder(network).also {
            it.isWorking = !breaksAtOnce
            opened += it
        }
    }

    /** The one running on [network]. */
    fun on(network: LocalNetwork): FakeResponder = opened.single { it.network == network && !it.isClosed }

    fun discovery(blocking: CoroutineDispatcher): MdnsDiscovery = MdnsDiscovery({ here }, ::open, blocking)
}

internal class FakeResponder(val network: LocalNetwork) : MdnsResponder {
    private var watched: String? = null
    private val nearby = LinkedHashMap<String, FoundPeer>()
    var published: Advertisement? = null
        private set
    var timesAsked: Int = 0
        private set
    var isClosed: Boolean = false
        private set
    override var isWorking: Boolean = true
    override var publishedName: String? = null

    override fun publish(advertisement: Advertisement) {
        check(published == null) { "published twice" }
        published = advertisement
    }

    override fun watch(serviceType: String) {
        check(watched == null) { "watched twice" }
        watched = serviceType
    }

    override fun heard(serviceType: String): List<FoundPeer> {
        check(serviceType == watched) { "nobody is looking for $serviceType" }
        return nearby.values.toList()
    }

    override fun askAgain(serviceType: String) {
        timesAsked++
    }

    override fun close() {
        isClosed = true
    }

    /** Works after [close] too, as a JmDNS thread that was already running does. */
    fun hears(sighting: PeerSighting) {
        when (sighting) {
            is PeerSighting.Found -> nearby[sighting.peer.name] = sighting.peer
            is PeerSighting.Lost -> nearby -= sighting.name
        }
    }
}

/** Runs what may block, taking [each] over every call of it, on the clock of [scope]. */
internal class SlowThreads(private val scope: CoroutineScope, private val each: Duration) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        scope.launch {
            delay(each)
            block.run()
        }
    }
}

internal fun network(device: String, index: Int, address: String, prefixLength: Int = 24): LocalNetwork =
    LocalNetwork(device, index, InetAddress.getByName(address) as Inet4Address, prefixLength)
