package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets and Network.framework's own threads, which no test scheduler can drive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * An `NwLoom` over sockets and an `NwLoom` over Apple's real Network.framework, weaving one session and
 * talking to each other, with either one dialling. The room key goes in as the string an app holds, so this
 * also shows that [socketNwLoom] turns it into the same key.
 *
 * Loopback on one Mac, as in [PskAppleInteropTest], and skipped off macOS in the same way.
 */
class AppleWeaveTest {
    private val apple = PeerId("apple")
    private val jvm = PeerId("jvm")
    private val session = Pattern("table")

    @Test
    fun weDialNetworkFramework() = onLoopback {
        Apple(keyFor(ROOM_KEY), dials = false).use { runtime ->
            val network = InMemoryNetwork()
            withLooms(network, runtime) { ours, theirs ->
                val weavingTheirs = async { theirs.host(session) }
                val port = InetSocketAddress(InetAddress.getLoopbackAddress(), runtime.meeting.awaitPort())
                network.list(SERVICE_TYPE, FoundPeer("apple", apple.value, listOf(port)))
                val woven = listOf(async { ours.host(session) }, weavingTheirs).awaitAll()
                talk(woven[0], woven[1])
                leave(woven[0], woven[1])
                woven[1].close()
            }
        }
    }

    @Test
    fun networkFrameworkDialsUs() = onLoopback {
        Apple(keyFor(ROOM_KEY), dials = true).use { runtime ->
            val network = InMemoryNetwork()
            withLooms(network, runtime) { ours, theirs ->
                val weavingOurs = async { ours.host(session) }
                runtime.meeting.setPort(network.awaitListed("jvm").addresses.single().port)
                val woven = listOf(weavingOurs, async { theirs.host(session) }).awaitAll()
                talk(woven[0], woven[1])
                leave(woven[1], woven[0])
                woven[0].close()
            }
        }
    }

    private suspend fun Loopback.withLooms(network: PeerDiscovery, runtime: Apple, body: suspend CoroutineScope.(NwLoom, NwLoom) -> Unit) {
        withContext(Dispatchers.Default) {
            val ours = socketNwLoom(
                SERVICE_TYPE, ROOM_KEY, network, InetAddress.getLoopbackAddress(), group, scope, SecureRandom(), selfId = jvm,
            )
            val theirs = NwLoom(runtime.api, SERVICE_TYPE, selfId = apple)
            body(ours, theirs)
            ours.close()
            theirs.close()
        }
    }

    /** A frame each way, one of them many TLS records long. */
    private suspend fun talk(ours: Seam, theirs: Seam) = coroutineScope {
        val big = ByteArray(300_000) { it.toByte() }
        val atOurs = async { ours.incoming.first() }
        val atTheirs = async { theirs.incoming.first() }
        ours.broadcast(big)
        theirs.broadcast("hello from an iPhone".encodeToByteArray())
        val (toUs, toThem) = listOf(atOurs, atTheirs).awaitAll()
        assertAll(
            { assertEquals("hello from an iPhone", toUs.toByteArray().decodeToString()) },
            { assertEquals(apple, toUs.sender) },
            { assertEquals(big.toList(), toThem.toByteArray().toList()) },
            { assertEquals(jvm, toThem.sender) },
            { assertEquals(setOf(jvm, apple), ours.peers.value) },
            { assertEquals(setOf(jvm, apple), theirs.peers.value) },
        )
    }

    /**
     * Closes [leaver] and waits for [other] to see that it has gone. We see it in milliseconds.
     * Network.framework takes close to 3 s, and just as long when it is another Network.framework that left.
     */
    private suspend fun leave(leaver: Seam, other: Seam) {
        leaver.close()
        withTimeout(20.seconds) { other.peers.first { it == setOf(other.selfId) } }
    }
}
