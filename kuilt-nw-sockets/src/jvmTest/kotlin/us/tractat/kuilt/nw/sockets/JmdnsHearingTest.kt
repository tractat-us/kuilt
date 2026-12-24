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
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList
import javax.jmdns.impl.Announcement
import javax.jmdns.impl.DNSRecord
import javax.jmdns.impl.malformedAddress
import javax.jmdns.impl.multicastOnLoopback
import javax.jmdns.impl.stopListeningAtTheNextRecord
import javax.jmdns.impl.takeIn
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * What a browse makes of what the real JmDNS hears. JmDNS runs on loopback and is handed the records a peer would
 * send.
 *
 * Loopback is not private: multicast sent there reaches every process on the machine, another worktree's run of
 * this class included. So each test browses for a [type] of its own, and what another run announces is never what
 * it listens for.
 */
class JmdnsHearingTest {
    private val type = aTypeOfItsOwn()
    private val device = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
    private val loopback = network(device.name, device.index, "127.0.0.1", prefixLength = 8)
    private val opened = CopyOnWriteArrayList<JmdnsResponder>()

    /** The responder now in use. */
    private val current get() = opened.last()

    private fun phone(port: Int = 7000, lasting: Int = 120) =
        Announcement("phone", type, port, listOf("192.168.1.30"), lasting = lasting.seconds)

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
                val browse = launch { discovery.browse(type).collect { seen.send(it) } }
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
                multicastOnLoopback(Announcement("tablet", type, 7002, listOf("192.168.1.31")).everything)
                delay(500.milliseconds)
                while (true) {
                    val sighting = seen.tryReceive().getOrNull() ?: break
                    if (sighting is PeerSighting.Found && sighting.peer.name == "tablet" && sighting.peer.addresses.isNotEmpty()) return@withTimeoutSaying
                }
            }
        }
    }

    /** Its name is remembered for over an hour after the rest has run out. */
    @Test
    fun aPeerThatLeftDoesNotComeBackByItself() = browsing { seen ->
        current.dns.takeIn(phone(lasting = 2).everything)
        seen.awaitPort(7000, "it is listed")
        withTimeoutSaying("it is lost") { seen.receiveAsFlow().first { it is PeerSighting.Lost } }
        current.askAgain(type)
        delay(4.seconds)
        assertEquals(null, seen.tryReceive().getOrNull())
    }

    @Test
    fun aPeerIsHeldBackUntilItsIdArrives() = browsing { seen ->
        val phone = phone()
        current.dns.takeIn(phone.everything - phone.text)
        delay(HEARING_CHECK * 4)
        val beforehand = seen.tryReceive().getOrNull()
        current.dns.takeIn(listOf(phone.text))
        assertAll(
            { assertEquals(null, beforehand) },
            { assertEquals(PeerSighting.Found(FoundPeer("phone", "phone", listOf(InetSocketAddress("192.168.1.30", 7000)))), runBlocking { seen.receive() }) },
        )
    }

    /** Sent for real, as another run sends it. The phone comes after it, so the stranger would be heard first. */
    @Test
    fun anotherRunsPeerIsNotHeard() = browsing { seen ->
        multicastOnLoopback(Announcement("stranger", aTypeOfItsOwn(), 7003, listOf("192.168.1.32")).everything)
        multicastOnLoopback(phone().everything)
        val heard = mutableListOf<PeerSighting>()
        withTimeoutSaying("the rig: what is sent on loopback is heard") {
            seen.receiveAsFlow().first { heard += it; it is PeerSighting.Found && it.peer.addresses.any { at -> at.port == 7000 } }
        }
        delay(HEARING_CHECK * 2)
        while (true) heard += seen.tryReceive().getOrNull() ?: break
        assertEquals(listOf("phone"), heard.filterIsInstance<PeerSighting.Found>().map { it.peer.name }.distinct())
    }

    @Test
    fun aNameMayHoldCapitalsAndDots() {
        assertEquals(listOf("Ann's No. 1"), hearing(Announcement("Ann's No. 1", type, 7000, listOf("192.168.1.30"), id = "ann").everything).map { it.name })
    }

    /** Anybody can announce it for somebody else's name. */
    @Test
    fun aMalformedAddressDoesNotHideTheOthers() {
        assertEquals(
            listOf(InetSocketAddress("192.168.1.30", 7000)),
            hearing(phone().everything + malformedAddress(phone().host)).single().addresses,
        )
    }

    private fun hearing(records: List<DNSRecord>): List<FoundPeer> = JmdnsResponder(loopback).use { responder ->
        responder.dns.takeIn(records)
        responder.heard(type)
    }

    /** Asking about each takes a fifth of a second, and nothing else is done meanwhile, closing included. */
    @Test
    fun hundredsOfMadeUpNamesAreNotAllAskedAboutAtOnce() = JmdnsResponder(loopback).use { responder ->
        responder.watch(type)
        responder.dns.takeIn((1..300).map { Announcement("nobody-$it", type, 7000, emptyList()).pointer })
        val taken = measureTime { responder.askAgain(type) }
        assertTrue(taken < 20.seconds, "took $taken, and all of them would take a minute")
    }

    @Test
    fun oneThatNoLongerListensIsNotWorking() = JmdnsResponder(loopback).use { responder ->
        val before = responder.dns.hasAllItsThreads
        responder.dns.stopListeningAtTheNextRecord()
        multicastOnLoopback(phone().everything)
        val givenUp = System.nanoTime() + 10.seconds.inWholeNanoseconds
        while (responder.dns.hasAllItsThreads && System.nanoTime() < givenUp) Thread.sleep(20)
        assertAll(
            { assertTrue(before, "the rig: they were found, and were running") },
            { assertFalse(responder.dns.hasAllItsThreads) },
            { assertFalse(responder.isWorking) },
        )
    }

    private fun <T> JmdnsResponder.use(body: (JmdnsResponder) -> T): T = try {
        body(this)
    } finally {
        close()
    }
}

/**
 * A service type for one test, so that nothing another run sends on loopback is of it: `_kuilt-` and eight hex
 * digits, fourteen characters where a service name may have fifteen.
 */
internal fun aTypeOfItsOwn(): String = "_kuilt-%08x._tcp".format(Random.nextInt())
