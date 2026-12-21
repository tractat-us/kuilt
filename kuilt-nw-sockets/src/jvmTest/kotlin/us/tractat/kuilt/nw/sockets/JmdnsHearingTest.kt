package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the real JmDNS, whose threads and timers no test scheduler can drive
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList
import javax.jmdns.impl.Announcement
import javax.jmdns.impl.malformedAddress
import javax.jmdns.impl.multicastOnLoopback
import javax.jmdns.impl.takeIn
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a browse makes of what the real JmDNS hears. JmDNS runs on loopback, where nobody else is, and is handed
 * the records a peer would send.
 */
class JmdnsHearingTest {
    private val device = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
    private val loopback = network(device.name, device.index, "127.0.0.1", prefixLength = 8)
    private val opened = CopyOnWriteArrayList<JmdnsResponder>()

    /** The responder now in use. */
    private val current get() = opened.last()

    private fun phone(port: Int = 7000, lasting: Int = 120) =
        Announcement("phone", SERVICE_TYPE, port, listOf("192.168.1.30"), lasting = lasting.seconds)

    /** Never replaced. JmDNS cannot send on macOS's loopback, and would be taken for broken because of it. */
    private fun openForGood(network: LocalNetwork): MdnsResponder {
        val real = JmdnsResponder(network).also { opened += it }
        return object : MdnsResponder by real {
            override val isWorking: Boolean = true
        }
    }

    private fun browsing(body: suspend CoroutineScope.(Channel<PeerSighting>) -> Unit) = runBlocking {
        withContext(Dispatchers.Default) {
            withTimeout(60.seconds) {
                val discovery = MdnsDiscovery({ listOf(loopback) }, ::openForGood, Dispatchers.IO)
                val seen = Channel<PeerSighting>(Channel.UNLIMITED)
                val browse = launch { discovery.browse(SERVICE_TYPE).collect { seen.send(it) } }
                while (opened.isEmpty()) delay(10.milliseconds)
                delay(200.milliseconds) // until it has been told what to look for
                coroutineScope { body(seen) }
                browse.cancelAndJoin()
            }
        }
    }

    private suspend fun Channel<PeerSighting>.awaitPort(port: Int, why: String) {
        withTimeoutSaying(why) { receiveAsFlow().first { it is PeerSighting.Found && it.peer.addresses.any { at -> at.port == port } } }
    }

    private suspend fun <T> withTimeoutSaying(why: String, body: suspend () -> T): T =
        withTimeoutOrNull(20.seconds) { body() } ?: throw AssertionError("never happened: $why")

    @Test
    fun aPeerThatFellSilentIsListedAgainWhenItReturns() = browsing { seen ->
        current.dns.takeIn(phone(lasting = 2).everything)
        seen.awaitPort(7000, "it is listed")
        withTimeoutSaying("it is lost once its records run out") { seen.receiveAsFlow().first { it is PeerSighting.Lost } }
        current.dns.takeIn(phone().everything)
        seen.awaitPort(7000, "it is listed again")
    }

    @Test
    fun aPeerThatReturnsOnAnotherPortIsListedThere() = browsing { seen ->
        current.dns.takeIn(phone(port = 7000).everything)
        seen.awaitPort(7000, "it is listed")
        current.dns.takeIn(phone(port = 7001).everything)
        seen.awaitPort(7001, "its new port is listed")
    }

    /** Sent for real, since it is JmDNS's own listening thread that such a packet ends. */
    @Test
    fun aMalformedPacketDoesNotStopItHearing() = browsing { seen ->
        multicastOnLoopback(phone().everything)
        seen.awaitPort(7000, "the rig: what is sent on loopback is heard")
        multicastOnLoopback(listOf(malformedAddress("elsewhere.local.")))
        delay(500.milliseconds)
        withTimeoutSaying("another peer is heard") {
            while (true) {
                multicastOnLoopback(Announcement("tablet", SERVICE_TYPE, 7002, listOf("192.168.1.31")).everything)
                delay(500.milliseconds)
                while (true) {
                    val sighting = seen.tryReceive().getOrNull() ?: break
                    if (sighting is PeerSighting.Found && sighting.peer.name == "tablet" && sighting.peer.addresses.isNotEmpty()) return@withTimeoutSaying
                }
            }
        }
    }
}
