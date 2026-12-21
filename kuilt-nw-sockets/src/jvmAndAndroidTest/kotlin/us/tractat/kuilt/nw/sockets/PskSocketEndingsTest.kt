package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import us.tractat.kuilt.test.assertAll
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousSocketChannel
import java.security.SecureRandom
import kotlin.experimental.xor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
        val link = PskSocketLink(socket, tls, closeTimeout = 20.seconds)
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
        assertFalse(link.isOpen)
        assertNull(accepted.receive(), "the peer must hear the goodbye")
        accepted.close()
        host.stop()
    }

    @Test
    fun runningOutOfDescriptorsIsReportedLikeAnyOtherFailure() = onLoopback {
        val starved = PskSockets(key, groupWithNoSocketsLeft(), SecureRandom())
        val failure = assertFailsWith<PskSocketException> { starved.dial(InetSocketAddress("127.0.0.1", 9)) }
        assertTrue("Too many open files" in failure.allMessages(), failure.allMessages())
    }
}
