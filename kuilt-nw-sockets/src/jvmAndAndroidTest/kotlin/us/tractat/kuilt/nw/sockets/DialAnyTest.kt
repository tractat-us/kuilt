package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: two handshakes have to be able to finish at the same moment, on different threads
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.test.assertAll
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** How long the hosts may take, after the last round, to read every round's link. Measured under a millisecond on a quiet Mac. */
private val EVERY_LINK_READ = 5.seconds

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
     * Both addresses work and are dialled together, so both handshakes often finish. The host reads
     * every link it accepts to its end, so this finishes only if each loser was closed.
     *
     * The dialler finishes its handshake before the host does, since the host sends the last flight. So
     * the hosts are stopped only once every round's link has been read: stopping one sooner cancels a
     * handshake it has not yet finished, and the last round's link is then never accepted (#4394).
     */
    @Test
    fun whenTwoAddressesBothConnectOnlyOneIsKept() = onLoopback {
        val near = host(sockets(key))
        val far = host(sockets(key))
        val rounds = 150
        val kept = mutableListOf<Ends>()
        val accepted = ConcurrentLinkedQueue<Accepted>()
        val used = AtomicInteger()
        val allUsed = CompletableDeferred<Unit>()
        withContext(Dispatchers.Default) {
            val readers = listOf(near, far).map { host ->
                launch {
                    for (link in host.accepted) launch {
                        val ends = Ends(host = link.ownEnd?.port, client = link.peerEnd?.port)
                        val carried = link.readsAnything()
                        accepted += Accepted(ends, carried)
                        if (carried && used.incrementAndGet() == rounds) allUsed.complete(Unit)
                    }
                }
            }
            repeat(rounds) {
                val link = sockets(key).dialOne(listOf(near.address, far.address), headStart = Duration.ZERO)
                kept += Ends(host = link.peerEnd?.port, client = link.ownEnd?.port)
                link.send(byteArrayOf(7))
                link.close()
            }
            // Bounded, so that a link that is never accepted fails with the list below rather than at the backstop.
            withTimeoutOrNull(EVERY_LINK_READ) { allUsed.await() }
            listOf(near, far).forEach { host ->
                host.serving.cancelAndJoin()
                host.accepted.close()
            }
            readers.joinAll()
        }
        assertAll(
            {
                assertEquals(
                    emptyList<String>(),
                    mismatches(kept, accepted.toList()),
                    "each round must have exactly one link that carries bytes, and no other link may; ${accepted.size} accepted in all",
                )
            },
            { assertTrue(accepted.size > rounds, "both never connected, so the race under test never happened") },
        )
    }

    /** Both ports of a link, which together name it: Linux soon gives a client port out again. */
    private data class Ends(val host: Int?, val client: Int?) {
        override fun toString() = "(host $host, client $client)"
    }

    private data class Accepted(val ends: Ends, val carried: Boolean)

    /** Each round whose link no host read bytes from, then each link that carried bytes though no round kept it. */
    private fun mismatches(kept: List<Ends>, accepted: List<Accepted>): List<String> {
        val carrying = accepted.filter { it.carried }.map { it.ends }.toMutableList()
        val missing = kept.withIndex().filterNot { (_, ends) -> carrying.remove(ends) }
        return missing.map { (round, ends) ->
            val atHost = if (accepted.any { it.ends == ends }) "accepted, but carried nothing" else "never accepted"
            "round $round kept $ends: $atHost"
        } + carrying.map { "$it carried bytes, but no round kept it" }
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
