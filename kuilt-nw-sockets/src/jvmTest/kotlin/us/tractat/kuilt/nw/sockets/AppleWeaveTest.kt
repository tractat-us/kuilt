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
import us.tractat.kuilt.nw.NwConnState
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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

    /** Closes [leaver], and returns how long [other] took to see that it had gone. */
    private suspend fun leave(leaver: Seam, other: Seam): Duration = withTimeout(20.seconds) {
        val started = TimeSource.Monotonic.markNow()
        leaver.close()
        other.peers.first { it == setOf(other.selfId) }
        started.elapsedNow()
    }

    @Test
    fun measure() = onLoopback {
        val key = keyFor(ROOM_KEY)
        suspend fun CoroutineScope.show(what: String, runtime: Apple?, block: suspend () -> Duration) {
            val took = block()
            println("LEAVE $what $took reasons=${runtime?.api?.connectionStates?.value?.values?.filterIsInstance<NwConnState.Closed>()?.map { it.reason }}")
        }
        repeat(4) {
            Apple(key, dials = false).use { runtime ->
                val network = InMemoryNetwork()
                withLooms(network, runtime) { ours, theirs ->
                    val w = async { theirs.host(session) }
                    network.list(SERVICE_TYPE, FoundPeer("apple", "apple", listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), runtime.meeting.awaitPort()))))
                    val o = ours.host(session); val t = w.await()
                    if (it % 2 == 0) { show("sockets leave, apple notices", runtime) { leave(o, t) }; t.close() }
                    else { show("apple leaves, sockets notice", runtime) { leave(t, o) }; o.close() }
                }
            }
        }
        repeat(4) {
            val meeting = AppleMeeting()
            Apple(key, dials = false, meeting).use { a -> Apple(key, dials = true, meeting).use { b ->
                withContext(Dispatchers.Default) {
                    val la = NwLoom(a.api, SERVICE_TYPE, selfId = PeerId("a")); val lb = NwLoom(b.api, SERVICE_TYPE, selfId = PeerId("b"))
                    val (sa, sb) = listOf(async { la.host(session) }, async { lb.host(session) }).awaitAll()
                    if (it % 2 == 0) { show("apple host leaves, apple dialler notices", b) { leave(sa, sb) }; sb.close() }
                    else { show("apple dialler leaves, apple host notices", a) { leave(sb, sa) }; sa.close() }
                    la.close(); lb.close()
                }
            } }
        }
        repeat(3) {
            val looms = SocketLooms()
            val network = InMemoryNetwork()
            val (sa, sb) = withContext(Dispatchers.Default) { listOf(async { looms.loom(network, 0).host(session) }, async { looms.loom(network, 1).host(session) }).awaitAll() }
            show("sockets leave, sockets notice", null) { leave(sa, sb) }
            sb.close(); looms.close()
        }
    }
}
