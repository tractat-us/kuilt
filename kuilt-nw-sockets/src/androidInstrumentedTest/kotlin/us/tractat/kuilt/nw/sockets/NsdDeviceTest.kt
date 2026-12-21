package us.tractat.kuilt.nw.sockets

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the real NsdManager and real sockets, which no test scheduler can drive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.test.assertAll
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val TAG = "NsdDeviceTest"

/** The two public functions and [NsdDiscovery] over the real `NsdManager`, with everybody on this one phone. */
class NsdDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Another in each test, since Android goes on listing a peer for a second after its goodbye. */
    private val ownType = "_k${freshPeerId().value.take(8)}._tcp"

    private val nsd = AndroidNsd(context.applicationContext)
    private val discovery = NsdDiscovery(nsd)

    private fun onThePhone(body: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) { withTimeout(120.seconds) { body() } }

    /** Collects [flow] while [body] runs, which reads what arrives from the channel it is given. */
    private suspend fun <T> watching(flow: Flow<T>, body: suspend (ReceiveChannel<T>) -> Unit) = coroutineScope {
        val began = TimeSource.Monotonic.markNow()
        val seen = Channel<T>(Channel.UNLIMITED)
        val collecting = launch {
            flow.collect {
                Log.i(TAG, "API ${Build.VERSION.SDK_INT} after ${began.elapsedNow()}: $it")
                seen.send(it)
            }
        }
        body(seen)
        collecting.cancelAndJoin()
    }

    private suspend fun ReceiveChannel<PeerSighting>.awaitPort(name: String, port: Int): FoundPeer {
        for (sighting in this) {
            if (sighting is PeerSighting.Found && sighting.peer.name == name && sighting.peer.addresses.let { at -> at.isNotEmpty() && at.all { it.port == port } }) {
                return sighting.peer
            }
        }
        error("the browse ended")
    }

    private suspend fun ReceiveChannel<PeerSighting>.awaitLoss(name: String) {
        for (sighting in this) if (sighting == PeerSighting.Lost(name)) return
        error("the browse ended")
    }

    /** Says so over and over while [body] runs, as a device does that is asked, or that holds on to its name. */
    private suspend fun PretendPeer.announcing(
        port: Int,
        seconds: Int,
        addresses: List<InetAddress> = listOf(InetAddress.getByName("192.168.77.7")),
        body: suspend () -> Unit,
    ) = coroutineScope {
        val saying = launch {
            while (true) {
                announce(port, addresses, seconds)
                delay(200.milliseconds)
            }
        }
        body()
        saying.cancelAndJoin()
    }

    @Test
    fun twoLoomsFindEachOtherWeaveAndPart() = onThePhone {
        val others = socketThreads()
        val looms = List(2) { androidNwLoom(context, ownType, ROOM_KEY, weaveTimeout = 60.seconds) }
        val ours = socketThreads() - others
        val (one, two) = looms
        watching(androidNwDiscoverySource(context, ownType).discoveries()) { listed ->
            watching(androidNwDiscoverySource(context, ownType).departures()) { gone ->
                val table = Pattern("table", roomKey = ROOM_KEY)
                val (first, second) = looms.map { async { it.host(table) } }.awaitAll()
                val frames = listOf(second, first).map { seam -> async { seam.incoming.first().toByteArray().decodeToString() } }
                first.broadcast("from one".encodeToByteArray())
                second.broadcast("from two".encodeToByteArray())
                val heard = frames.awaitAll()
                val both = setOf(one.selfId, two.selfId)
                val names = setOf(listed.receive().peerKey, listed.receive().peerKey)
                assertAll(
                    { assertEquals(listOf("from one", "from two"), heard) },
                    { assertEquals(both, first.peers.value) },
                    { assertEquals(both, second.peers.value) },
                    { assertEquals(both.map { it.value }.toSet(), names) },
                )
                second.close()
                two.close()
                first.peers.first { two.selfId !in it }
                assertEquals(two.selfId.value, gone.receive())
                first.close()
            }
        }
        one.close()
        assertNotEquals(emptySet(), ours, "the rig: the looms run on threads of this name")
        awaitEnd(ours)
    }

    @Test
    fun aNameIsKeptWhenItIsTakenAgainAtOnceAndAlteredWhenItIsTaken() = onThePhone {
        val name = freshPeerId().value
        fun advertise(port: Int) = discovery.advertise(Advertisement(ownType, name, port, peerId = name))
        repeat(3) { round ->
            watching(advertise(port = 47101 + round)) { names -> assertEquals(name, names.receive(), "round $round") }
        }
        PretendPeer(ownType, name).use { rival ->
            rival.announcing(port = 47111, seconds = 120) {
                watching(discovery.browse(ownType)) { seen ->
                    lateinit var altered: String
                    watching(advertise(port = 47112)) { names ->
                        altered = names.receive()
                        assertNotEquals(name, altered)
                        // Whatever Android makes of it, it is heard under the name that was reported, with the right id.
                        assertEquals(name, seen.awaitPort(altered, port = 47112).peerId)
                    }
                    seen.awaitLoss(altered)
                }
            }
        }
    }

    @Test
    fun aNameLostToSomebodyLaterIsReportedToo() = onThePhone {
        val name = freshPeerId().value
        PretendPeer(ownType, name).use { rival ->
            watching(discovery.advertise(Advertisement(ownType, name, port = 47121, peerId = name))) { names ->
                assertEquals(name, names.receive())
                rival.announcing(port = 47122, seconds = 120) { assertNotEquals(name, names.receive()) }
            }
        }
    }

    /** Before Android 14 a lookup that nobody answers never ends, and the next on that connection is refused. */
    @Test
    fun namesWithNobodyBehindThemDoNotHideAPeer() = onThePhone {
        val name = freshPeerId().value
        val nobodies = List(5) { "nobody-$it" }
        watching(discovery.browse(ownType)) { seen ->
            val heard = Channel<DiscoveryEvent>(Channel.UNLIMITED)
            val listening = nsd.discover(ownType) { heard.trySend(it) }
            // Android remembers only what somebody is looking for, so they are announced until it has heard all five.
            val announcing = launch {
                while (true) {
                    nobodies.forEach { PretendPeer(ownType, it).use { nobody -> nobody.announceNameOnly(seconds = 120) } }
                    delay(200.milliseconds)
                }
            }
            val missing = nobodies.toMutableSet()
            while (missing.isNotEmpty()) missing -= assertIs<DiscoveryEvent.Found>(heard.receive()).service.name
            announcing.cancelAndJoin()
            listening.stop()
            delay(1.seconds) // for the browse to ask about them
            PretendPeer(ownType, name).use { peer ->
                peer.announcing(port = 47131, seconds = 120) {
                    val first = seen.receive()
                    assertEquals(name, assertIs<PeerSighting.Found>(first).peer.name)
                }
            }
        }
    }

    /**
     * Everything here is started before the Wi-Fi goes, and nothing is started again. Only on an emulator, which
     * nobody else is using and which is not tested over its own Wi-Fi.
     */
    @Test
    fun aPhoneIsBackWithItsPeersWhenItsWifiIs() = onThePhone {
        assumeTrue("only on an emulator: this turns the Wi-Fi off", Build.HARDWARE == "ranchu")
        val looms = List(2) { androidNwLoom(context, ownType, ROOM_KEY, weaveTimeout = 60.seconds, wovenPathGrace = 1.seconds) }
        val (first, second) = looms.map { async { it.host(Pattern("table", roomKey = ROOM_KEY)) } }.awaitAll()
        val both = looms.map { it.selfId }.toSet()
        val listed = discovery.browse(ownType).runningFold(emptySet<String>()) { names, sighting ->
            when (sighting) {
                is PeerSighting.Found -> names + sighting.peer.name
                is PeerSighting.Lost -> names - sighting.name
            }
        }
        watching(listed) { names ->
            watching(first.peers) { peers ->
                assertEquals(both, peers.receive())
                shell("svc wifi disable")
                try {
                    // The emulator's mobile network has multicast too. Android 12 uses it, and there the two may still
                    // be together on that. Later versions leave mobile networks alone.
                    if (Build.VERSION.SDK_INT >= 34) assertEquals(setOf(looms.first().selfId), peers.receive())
                    while (hasIpv4("wlan0")) delay(100.milliseconds)
                } finally {
                    shell("svc wifi enable")
                }
                while (!hasIpv4("wlan0")) delay(100.milliseconds)
                first.peers.first { it == both }
            }
            PretendPeer(ownType, "latecomer", onlyOn = "wlan0").use { peer ->
                peer.announcing(port = 47301, seconds = 120) {
                    val everybody = both.map { it.value }.toSet() + "latecomer"
                    for (now in names) if (now == everybody) break
                }
            }
        }
        watching(second.incoming) { heard ->
            first.broadcast("still here".encodeToByteArray())
            assertEquals("still here", heard.receive().toByteArray().decodeToString())
        }
        first.close()
        second.close()
        looms.forEach { it.close() }
    }

    private fun hasIpv4(device: String) =
        NetworkInterface.getByName(device)?.inetAddresses?.asSequence().orEmpty().any { it is Inet4Address }

    private fun shell(command: String) {
        val said = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(said).use { it.readBytes() }
    }

    /** The peers here are made up, but the packets are real, and it is Android that hears and remembers them. */
    @Test
    fun aPeerIsFollowedToAnotherPortAndThroughSilence() = onThePhone {
        val name = freshPeerId().value
        val addresses = listOf("192.168.77.7", "192.168.77.8", "fd00::7", "fe80::7").map(InetAddress::getByName)
        PretendPeer(ownType, name).use { peer ->
            watching(discovery.browse(ownType)) { seen ->
                peer.announcing(port = 47201, seconds = 10, addresses) {
                    val found = seen.awaitPort(name, 47201)
                    val places = found.addresses.map { it.place() }
                    Log.i(TAG, "found at $places")
                    assertAll(
                        { assertEquals(name, found.peerId) },
                        { assertEquals(places.distinct(), places) },
                        // All of them, or before Android 14 one.
                        { assertTrue(Build.VERSION.SDK_INT < 34 || found.addresses.map { it.address.address.toList() }.toSet() == addresses.map { it.address.toList() }.toSet(), "$places") },
                    )
                }
                // At once, and without a goodbye.
                peer.announcing(port = 47202, seconds = 10, addresses) { seen.awaitPort(name, 47202) }
                // Silent for longer than it is to be remembered.
                seen.awaitLoss(name)
                peer.announcing(port = 47203, seconds = 120, addresses) { seen.awaitPort(name, 47203) }
                peer.announce(47203, addresses, seconds = 0)
                seen.awaitLoss(name)
            }
        }
    }
}
