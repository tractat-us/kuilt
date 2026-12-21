package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Bonjour on the real network, which no test scheduler can drive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Before
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.nw.appleNwLoom
import us.tractat.kuilt.test.assertAll
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * [desktopNwLoom] and Apple's own loom find each other over real Bonjour and weave: everything a Windows or
 * Linux desktop and an iPhone do, except that both are on this Mac.
 *
 * It multicasts on every network the Mac is on, so it is opt-in:
 * ```
 * ./gradlew :kuilt-nw-sockets:jvmTest --tests "*DesktopBonjourTest" -Pmdns.multicast.tests=true
 * ```
 * macOS asks before it lets a Java process reach the local network, and grants it to the app that started
 * Gradle. Refused, every send fails with `No route to host` and this test times out.
 */
class DesktopBonjourTest {
    private companion object {
        /** A type no shipping app browses, so this meets nobody else's advertisement. */
        const val OWN_TYPE = "_kuilt4362._tcp"

        const val DNS_SD = "/usr/bin/dns-sd"
    }

    @Before
    fun setUp() {
        assumeTrue("set -Pmdns.multicast.tests=true to run this", System.getProperty("mdns.multicast.tests") == "true")
    }

    @Test
    fun aDesktopAndNetworkFrameworkFindEachOtherAndWeave() = runBlocking {
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val apple = appleNwLoom(OWN_TYPE, ROOM_KEY, selfId = freshPeerId())
                assumeTrue("Network.framework is macOS-only", apple.availability() is FabricAvailability.Available)
                val desktop = desktopNwLoom(OWN_TYPE, ROOM_KEY, selfId = freshPeerId())
                val table = Pattern("table", roomKey = ROOM_KEY)
                try {
                    val listed = async { desktopNwDiscoverySource(OWN_TYPE).discoveries().first { it.peerKey == apple.selfId.value } }
                    val weaving = listOf(async { desktop.host(table) }, async { apple.host(table) })
                    // Each finds the other by itself, whoever then dials.
                    val foundApple = desktop.visiblePeers.first { peers -> peers.any { it.id == apple.selfId.value } }
                    val foundDesktop = apple.visiblePeers.first { peers -> peers.any { it.id == desktop.selfId.value } }
                    listed.await()
                    val (ours, theirs) = weaving.awaitAll()
                    val frames = listOf(theirs, ours).map { seam -> async { seam.incoming.first().toByteArray().decodeToString() } }
                    ours.broadcast("from a desktop".encodeToByteArray())
                    theirs.broadcast("from Apple".encodeToByteArray())
                    val heard = frames.awaitAll()
                    val both = setOf(desktop.selfId, apple.selfId)
                    assertAll(
                        { assertEquals(listOf("from a desktop", "from Apple"), heard) },
                        { assertEquals(both, ours.peers.value, "found: $foundApple") },
                        { assertEquals(both, theirs.peers.value, "found: $foundDesktop") },
                    )
                    ours.close()
                    theirs.close()
                } finally {
                    desktop.close()
                    apple.close()
                }
            }
        }
    }

    /** Apple's responder announces and withdraws. `dns-sd` only tells it to, and says on which port. */
    @Test
    fun aPeerThatAppleSaysLeftOrMovedIsFollowed() = runBlocking {
        assumeTrue("dns-sd is macOS-only", File(DNS_SD).canExecute())
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val name = freshPeerId().value
                val discovery = MdnsDiscovery(LocalNetwork::all, ::JmdnsResponder, Dispatchers.IO)
                val seen = Channel<PeerSighting>(Channel.UNLIMITED)
                val browse = launch { discovery.browse(OWN_TYPE).collect { seen.send(it) } }
                suspend fun awaitLoss() = seen.receiveAsFlow().first { it == PeerSighting.Lost(name) }
                suspend fun awaitPort(port: Int) = seen.receiveAsFlow().first { sighting ->
                    sighting is PeerSighting.Found && sighting.peer.name == name && sighting.peer.addresses.let { at -> at.isNotEmpty() && at.all { it.port == port } }
                }
                advertised(name, port = 47001) {
                    awaitPort(47001)
                }
                awaitLoss()
                advertised(name, port = 47002) {
                    awaitPort(47002)
                }
                advertised(name, port = 47003) { // at once, before the goodbye has taken effect
                    awaitPort(47003)
                }
                awaitLoss()
                browse.cancelAndJoin()
            }
        }
    }

    private suspend fun advertised(name: String, port: Int, body: suspend () -> Unit) {
        val advertising = ProcessBuilder(DNS_SD, "-R", name, OWN_TYPE, "local", "$port", "$TXT_KEY_PEER_ID=$name")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        try {
            body()
        } finally {
            advertising.destroy()
        }
    }
}
