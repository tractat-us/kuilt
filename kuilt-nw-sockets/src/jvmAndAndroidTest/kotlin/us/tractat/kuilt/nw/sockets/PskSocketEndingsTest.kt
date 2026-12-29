package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import us.tractat.kuilt.test.assertAll
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousSocketChannel
import java.security.SecureRandom
import kotlin.experimental.xor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How a link ends, against a peer these tests drive message by message, so that what arrives together
 * is chosen here and not left to timing.
 */
class PskSocketEndingsTest {
    private val key = keyFor("swatch-oyster-42")
    private val crypto = BcTlsCrypto(SecureRandom())

    /** Accepts one connection and handshakes, sending [extra] in the same write as the last handshake message. */
    private suspend fun Loopback.acceptByHand(
        extra: (PskTls) -> ByteArray = { ByteArray(0) },
        body: suspend (InetSocketAddress, suspend () -> Pair<AsyncSocket, PskTls>) -> Unit,
    ) {
        val server = boundServer()
        body(server.localAddress as InetSocketAddress) {
            val socket = server.acceptSocket()
            val tls = PskTls.server(crypto, key)
            val buffer = ByteArray(4096)
            while (!tls.isHandshakeDone) {
                tls.offer(buffer, socket.read(buffer))
                val reply = tls.takeOutput()
                socket.writeFully(if (tls.isHandshakeDone) reply + extra(tls) else reply)
            }
            socket to tls
        }
        server.closeQuietly()
    }

    @Test
    fun aPeerThatSendsAndClosesAtOnceIsHeardInFull() = onLoopback {
        val lastWords = { tls: PskTls -> "so long".encodeToByteArray().let { tls.encrypt(it, 0, it.size) } + tls.sayGoodbye() }
        acceptByHand(lastWords) { address, accept ->
            coroutineScope {
                val accepting = async { accept().first.close() }
                val link = sockets(key).dial(address)
                assertEquals("so long", link.receive()?.decodeToString())
                assertNull(link.receive())
                assertFalse(link.isOpen)
                accepting.await()
            }
        }
    }

    /** The pair of the test above: a goodbye only ends a link once the peer has proved it holds the key. */
    @Test
    fun aGoodbyeBeforeTheHandshakeIsDoneIsNotALink() = onLoopback {
        val server = boundServer()
        coroutineScope {
            val goodbyeInTheClear = byteArrayOf(21, 3, 3, 0, 2, 1, 0)
            launch {
                val socket = server.acceptSocket()
                socket.read(ByteArray(4096))
                socket.writeFully(goodbyeInTheClear)
                socket.isHungUpOn()
                socket.close()
            }
            val failure = assertFailsWith<PskSocketException> { sockets(key).dial(server.localAddress as InetSocketAddress) }
            assertTrue("refused here: handshake_failure" in failure.message.orEmpty(), failure.allMessages())
        }
        server.closeQuietly()
    }

    @Test
    fun aTamperedRecordIsAFailureEveryTimeAndNeverAGoodbye() = onLoopback {
        acceptByHand { address, accept ->
            coroutineScope {
                val accepting = async { accept() }
                val link = sockets(key).dial(address)
                val (peer, tls) = accepting.await()
                val genuine = "good".encodeToByteArray().let { tls.encrypt(it, 0, it.size) }
                val tampered = "evil".encodeToByteArray().let { tls.encrypt(it, 0, it.size) }
                tampered[tampered.lastIndex] = tampered.last() xor 1
                peer.writeFully(genuine + tampered)

                assertEquals("good", link.receive()?.decodeToString(), "what arrived intact before it is genuine")
                val failures = List(3) { assertFailsWith<PskSocketException> { link.receive() } }
                assertAll(
                    { assertTrue(failures.all { "refused here: bad_record_mac" in it.message.orEmpty() }, failures.toString()) },
                    { assertFalse(link.isOpen) },
                )
                assertTrue(peer.isHungUpOn())
                link.close()
                assertFailsWith<PskSocketException>("closing afterwards must not hide it") { link.receive() }
                peer.close()
            }
        }
    }

    /** A receive woken while the goodbye is still going out must leave the socket to `close`. */
    @Test
    fun aReceiveDoesNotCutOffOurOwnGoodbye() = onLoopback {
        val host = host(sockets(key))
        val channel = HeldWriteChannel(AsynchronousSocketChannel.open(group))
        val socket = AsyncSocket(channel).also { it.connect(host.address) }
        val tls = PskTls.client(crypto, key)
        val buffer = ByteArray(4096)
        while (!tls.isHandshakeDone) {
            socket.writeFully(tls.takeOutput())
            tls.offer(buffer, socket.read(buffer))
        }
        val link = PskSocketLink(socket, tls, closeTimeout = 20.seconds, Lateness(), scope)
        val accepted = host.accepted.receive()

        coroutineScope {
            val receiving = async(start = CoroutineStart.UNDISPATCHED) { link.receive() }
            channel.hold()
            launch(start = CoroutineStart.UNDISPATCHED) { link.close() }
            assertTrue(channel.isHoldingAWrite, "the goodbye must still be on its way, or this tests nothing")
            accepted.send("wake up".encodeToByteArray())
            assertNull(receiving.await())
            assertTrue(link.isOpen, "the goodbye had not gone out yet")
            channel.release()
        }
        assertAll({ assertFalse(link.isOpen) }, { assertTrue(link.holdsSocket, "until the peer has closed too") })
        assertNull(accepted.receive(), "the peer must hear the goodbye")
        link.awaitSocketGone()
        accepted.close()
        host.stop()
    }

    // ── a closed link waits for its peer to close too (#4784) ────────────────

    /** Closes a link to a peer that never closes, and gives [body] both. The peer has heard the goodbye by then. */
    private suspend fun Loopback.closedTowardAPeerThatStays(
        lateness: Lateness,
        scope: CoroutineScope = this.scope,
        body: suspend (PskSocketLink, AsyncSocket) -> Unit,
    ) = acceptByHand { address, accept ->
        coroutineScope {
            val accepting = async { accept() }
            val link = PskSockets(key, group, SecureRandom(), scope, lateness = lateness).dial(address)
            val (peer, tls) = accepting.await()
            link.close()
            val buffer = ByteArray(4096)
            while (!tls.isClosed) tls.offer(buffer, peer.read(buffer))
            assertEquals(-1, peer.read(buffer), "our end of the stream comes right behind the goodbye")
            assertAll({ assertFalse(link.isOpen) }, { assertTrue(link.holdsSocket) })
            body(link, peer)
            peer.close()
        }
    }

    private suspend fun PskSocketLink.awaitSocketGone(): Duration {
        val start = TimeSource.Monotonic.markNow()
        while (holdsSocket) delay(5.milliseconds)
        return start.elapsedNow()
    }

    @Test
    fun aClosedLinkGivesUpOnAPeerThatIsSilent() = onLoopback {
        closedTowardAPeerThatStays(Lateness(silence = 300.milliseconds, total = 50.seconds)) { link, _ ->
            val took = link.awaitSocketGone()
            assertTrue(took in 200.milliseconds..10.seconds, "$took")
        }
    }

    @Test
    fun aClosedLinkGivesUpOnAPeerThatGoesOnSending() = onLoopback {
        closedTowardAPeerThatStays(Lateness(silence = 40.seconds, total = 1.seconds)) { link, peer ->
            assertFailsWith<IOException> {
                while (true) {
                    peer.writeFully(ByteArray(10))
                    delay(10.milliseconds)
                }
            }
            assertFalse(link.holdsSocket)
        }
    }

    @Test
    fun aClosedLinkGivesUpOnAPeerThatSendsTooMuch() = onLoopback {
        closedTowardAPeerThatStays(Lateness(silence = 40.seconds, total = 50.seconds, bytes = 100_000)) { link, peer ->
            peer.writeFully(ByteArray(99_999))
            delay(300.milliseconds)
            assertTrue(link.holdsSocket, "one byte short of too much")
            peer.writeFully(ByteArray(1))
            val took = link.awaitSocketGone()
            assertTrue(took < 10.seconds, "no other limit is that near: $took")
        }
    }

    @Test
    fun theDefaultLimitsAreTheOnesThatAreDocumented() {
        val limits = Lateness()
        assertAll(
            { assertEquals(10.seconds, limits.silence) },
            { assertEquals(60.seconds, limits.total, "what `desktopNwLoom` and `androidNwLoom` say a closed loom can take") },
            { assertEquals(17L * 1024 * 1024, limits.bytes) },
        )
    }

    /** The frame takes more on the wire than its size, and more can follow it before the peer reads our last bytes. */
    @Test
    fun aPeerInTheMiddleOfTheLargestFrameGetsTheLastBytes() = onLoopback {
        val host = host(sockets(key))
        val link = sockets(key).dial(host.address)
        val peer = host.accepted.receive()
        val last = Random(4).nextBytes(200_000)
        link.send(last)
        link.close()

        peer.send(ByteArray(DEFAULT_MAX_FRAME_SIZE + 4)) // with the length in front of it
        delay(200.milliseconds)
        peer.send(ByteArray(1_000))
        delay(20.milliseconds) // for a reset to arrive, if there is one
        assertContentEquals(last, peer.receiveExactly(last.size))
        assertNull(peer.receive())
        host.stop()
    }

    /** The close is still waiting to say goodbye, so the first receive leaves the socket open, and its read on it. */
    @Test
    fun aReceiveAfterACancelledOneDuringAClose() = onLoopback {
        val host = host(sockets(key))
        val link = sockets(key).dial(host.address)
        val peer = host.accepted.receive()
        val sending = scope.launch { assertFailsWith<PskSocketException> { link.send(ByteArray(32 * 1024 * 1024)) } }
        delay(500.milliseconds)
        assertTrue(sending.isActive, "the peer reads nothing, so the send must be stuck, or the close has nothing to wait for")
        val closing = scope.launch(start = CoroutineStart.UNDISPATCHED) { link.close() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { link.receive() }.cancelAndJoin()
        assertTrue(link.isOpen, "the goodbye had not gone out yet")

        assertNull(link.receive())
        closing.join()
        sending.join()
        peer.drop()
        host.stop()
    }

    @Test
    fun droppingAClosedLinkEndsItsWait() = onLoopback {
        closedTowardAPeerThatStays(Lateness(silence = 40.seconds, total = 50.seconds)) { link, _ ->
            link.drop()
            assertFalse(link.holdsSocket)
        }
    }

    @Test
    fun cancellingTheScopeEndsTheWaitOfAClosedLink() = onLoopback {
        val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
        closedTowardAPeerThatStays(Lateness(silence = 40.seconds, total = 50.seconds), owner) { link, _ ->
            owner.coroutineContext.job.cancelAndJoin()
            assertFalse(link.holdsSocket)
        }
    }

    @Test
    fun closingInACancelledScopeHoldsNoSocket() = onLoopback {
        val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
        acceptByHand { address, accept ->
            coroutineScope {
                val accepting = async { accept() }
                val link = PskSockets(key, group, SecureRandom(), owner).dial(address)
                owner.cancel()
                link.close()
                assertTrue(link.awaitSocketGone() < 5.seconds, "nothing waits for the peer in a scope that has gone")
                accepting.await().first.close()
            }
        }
    }

    @Test
    fun runningOutOfDescriptorsIsReportedLikeAnyOtherFailure() = onLoopback {
        val starved = PskSockets(key, groupWithNoSocketsLeft(), SecureRandom(), scope)
        val failure = assertFailsWith<PskSocketException> { starved.dial(InetSocketAddress("127.0.0.1", 9)) }
        assertTrue("Too many open files" in failure.allMessages(), failure.allMessages())
    }
}
