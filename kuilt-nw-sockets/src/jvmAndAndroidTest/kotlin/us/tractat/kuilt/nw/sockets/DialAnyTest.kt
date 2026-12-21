package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: two handshakes have to be able to finish at the same moment, on different threads
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.test.assertAll
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Trying several addresses for one peer: which one wins, and that nothing is left of the others. */
class DialAnyTest {
    private val key = keyFor(ROOM_KEY)

    /** An address that takes the connection and never says a word, as a firewall or a stale address may. */
    private suspend fun Loopback.withAMuteAddress(body: suspend (InetSocketAddress) -> Unit) {
        val mute = boundServer()
        try {
            body(mute.localAddress as InetSocketAddress)
        } finally {
            mute.closeQuietly()
        }
    }

    private suspend fun PskSockets.dialOne(
        addresses: List<InetSocketAddress>,
        headStart: Duration = 100.milliseconds,
        within: Duration = 20.seconds,
    ): PskSocketLink {
        val links = Channel<PskSocketLink>(Channel.UNLIMITED)
        dialAny(addresses, headStart, within) { links.trySend(it) }
        val link = links.receive()
        assertNull(links.tryReceive().getOrNull(), "only one connection may be kept")
        return link
    }

    @Test
    fun aMuteAddressCostsItsHeadStartAndNotItsTimeout() = onLoopback {
        val host = host(sockets(key))
        withAMuteAddress { mute ->
            val started = TimeSource.Monotonic.markNow()
            val link = sockets(key, handshakeTimeout = 20.seconds).dialOne(listOf(mute, host.address))
            assertTrue(started.elapsedNow() < 10.seconds, "it waited for the mute one: ${started.elapsedNow()}")
            host.accepted.receive().close()
            link.close()
        }
        host.stop()
    }

    @Test
    fun anAddressThatRefusesGivesWayAtOnce() = onLoopback {
        val host = host(sockets(key))
        val refusing = boundServer().run { (localAddress as InetSocketAddress).also { close() } }
        // The head start is longer than this test may take, so only the failure can have started the second.
        val link = sockets(key).dialOne(listOf(refusing, host.address), headStart = 120.seconds)
        host.accepted.receive().close()
        link.close()
        host.stop()
    }

    @Test
    fun noAddressAnsweringFailsWithinTheOverallLimit() = onLoopback {
        withAMuteAddress { one ->
            withAMuteAddress { another ->
                val failure = withTimeout(10.seconds) {
                    assertFailsWith<PskSocketException> {
                        sockets(key, handshakeTimeout = 60.seconds).dialAny(listOf(one, another), 50.milliseconds, within = 300.milliseconds) {
                            error("nothing connected")
                        }
                    }
                }
                assertTrue("none of 2 addresses answered within 300ms" in failure.message.orEmpty(), failure.allMessages())
            }
        }
    }

    /** The reason is worth having: a wrong key reads nothing like an unplugged cable. */
    @Test
    fun aFailureNamesTheLastReason() = onLoopback {
        val host = host(sockets(keyFor("another room")))
        val failure = assertFailsWith<PskSocketException> { sockets(key).dialOne(listOf(host.address)) }
        assertTrue("the peer refused it: unknown_psk_identity" in failure.message.orEmpty(), failure.allMessages())
        host.stop()
    }

    @Test
    fun cancellingTheCallerLeavesNoSocket() = onLoopback {
        withAMuteAddress { mute ->
            val dialling = scope.launch { sockets(key).dialOne(listOf(mute, mute), headStart = 1.milliseconds) }
            delay(50.milliseconds)
            dialling.cancelAndJoin() // and onLoopback checks for the sockets
        }
    }

    /**
     * Both addresses work and are dialled almost together, so both handshakes often finish. The host reads
     * every link it accepts to its end, so this finishes only if each loser was closed.
     */
    @Test
    fun whenTwoAddressesBothConnectOnlyOneIsKept() = onLoopback {
        val near = host(sockets(key))
        val far = host(sockets(key))
        val random = Random(11)
        val rounds = 150
        val accepted = AtomicInteger()
        val used = AtomicInteger()
        withContext(Dispatchers.Default) {
            val readers = listOf(near, far).map { host ->
                launch {
                    for (link in host.accepted) launch {
                        accepted.incrementAndGet()
                        if (link.readsAnything()) used.incrementAndGet()
                    }
                }
            }
            repeat(rounds) {
                val link = sockets(key).dialOne(listOf(near.address, far.address), headStart = random.nextInt(3_000).microseconds)
                link.send(byteArrayOf(7))
                link.close()
            }
            listOf(near, far).forEach { host ->
                host.serving.cancelAndJoin()
                host.accepted.close()
            }
            readers.joinAll()
        }
        assertAll(
            { assertEquals(rounds, used.get(), "each round must have exactly one link that carries bytes") },
            { assertTrue(accepted.get() > rounds, "both never connected, so the race under test never happened") },
        )
    }

    /** Reads to the end, and says whether there was anything before it. */
    private suspend fun PskSocketLink.readsAnything(): Boolean {
        var any = false
        try {
            while (receive() != null) any = true
        } catch (_: PskSocketException) {
            // A loser cancelled just as its handshake finished is cut off rather than told goodbye.
        }
        return any
    }
}
