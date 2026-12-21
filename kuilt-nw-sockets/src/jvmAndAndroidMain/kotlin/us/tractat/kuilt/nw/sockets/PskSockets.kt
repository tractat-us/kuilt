package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.tls.crypto.TlsCrypto
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import us.tractat.kuilt.nw.NwPskMaterial
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.ClosedChannelException
import java.security.SecureRandom
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How long to wait before accepting again after the system refused to, for instance out of descriptors. */
private val ACCEPT_RETRY_DELAY = 100.milliseconds

private const val HANDSHAKE_READ_BYTES = 4 * 1024

/**
 * Opens encrypted links to peers that hold the same key, over TCP. The other end can be this class or
 * Apple's Network.framework: both speak TLS 1.2 with a pre-shared key and one cipher suite,
 * `TLS_PSK_WITH_AES_128_GCM_SHA256`. Anything else is refused, and nothing is ever sent unencrypted.
 *
 * A link has no fixed host side: [dial] and [serve] give the same [PskSocketLink].
 *
 * Everything runs in the coroutine that calls it. The timeouts are real network time, so do not call
 * this on a virtual clock.
 *
 * @param material the key and the identity that names it. Both ends derive them from the same room key.
 * @param group the threads that complete socket operations. The caller owns it and shuts it down.
 * @param random the source of the handshake's random values.
 * @param handshakeTimeout how long a peer has to prove it holds the key, connecting included.
 * @param closeTimeout how long [PskSocketLink.close] may wait to say goodbye.
 */
internal class PskSockets(
    private val material: NwPskMaterial,
    private val group: AsynchronousChannelGroup,
    random: SecureRandom,
    private val handshakeTimeout: Duration = 10.seconds,
    private val closeTimeout: Duration = 2.seconds,
) {
    private val crypto: TlsCrypto = BcTlsCrypto(random)

    /**
     * Connects to [address], which must already be resolved: looking a name up blocks and cannot be
     * cancelled. If this throws or is cancelled, no socket is left open.
     *
     * @throws PskSocketException if the peer cannot be reached, refuses the key, or takes too long.
     */
    suspend fun dial(address: InetSocketAddress): PskSocketLink {
        require(!address.isUnresolved) { "resolve the address before dialling it" }
        val socket = try {
            AsyncSocket(AsynchronousSocketChannel.open(group))
        } catch (failure: IOException) {
            throw PskSocketException("could not open a socket: ${failure.message}", failure)
        }
        return establish(socket) {
            socket.connect(address)
            PskTls.client(crypto, material)
        }
    }

    /**
     * Accepts peers on [server] until cancelled or until [server] is closed, and closes it on the way out.
     *
     * Each connection proves itself on its own, so one that says nothing, or sends something that is not
     * TLS, delays no other. A peer that proves it holds the key arrives at [onAccepted], which then owns
     * the link: links outlive this call. Everything else arrives at [onRefused]. Both run in this
     * coroutine's context, possibly at once on several threads, and must not block. A throw from either
     * ends the call.
     *
     * The number of connections still proving themselves is not limited, only the time each has to do it.
     */
    suspend fun serve(
        server: AsynchronousServerSocketChannel,
        onAccepted: (PskSocketLink) -> Unit,
        onRefused: (PskSocketException) -> Unit,
    ) {
        try {
            coroutineScope {
                while (true) {
                    val socket = nextSocket(server, onRefused) ?: break
                    // UNDISPATCHED, so that a cancellation landing here still reaches the code that closes the socket.
                    launch(start = CoroutineStart.UNDISPATCHED) { admit(socket, onAccepted, onRefused) }
                }
            }
        } finally {
            server.closeQuietly()
        }
    }

    /** The next connection, or `null` once [server] is closed. Outlasts a refusal by the system. */
    private suspend fun nextSocket(
        server: AsynchronousServerSocketChannel,
        onRefused: (PskSocketException) -> Unit,
    ): AsyncSocket? {
        while (true) {
            try {
                return server.acceptSocket()
            } catch (_: ClosedChannelException) {
                return null
            } catch (failure: IOException) {
                onRefused(PskSocketException("could not accept a connection: ${failure.message}", failure))
                delay(ACCEPT_RETRY_DELAY)
            }
        }
    }

    private suspend fun admit(
        socket: AsyncSocket,
        onAccepted: (PskSocketLink) -> Unit,
        onRefused: (PskSocketException) -> Unit,
    ) {
        val link = try {
            establish(socket) {
                socket.sendSmallFramesAtOnce()
                PskTls.server(crypto, material)
            }
        } catch (failure: PskSocketException) {
            return onRefused(failure)
        }
        try {
            onAccepted(link)
        } catch (failure: Throwable) {
            socket.close() // it did not take the link, so nobody else will close it
            throw failure
        }
    }

    /** Runs the handshake [begin] starts, within the time allowed, and closes [socket] unless it succeeds. */
    private suspend fun establish(socket: AsyncSocket, begin: suspend () -> PskTls): PskSocketLink {
        var link: PskSocketLink? = null
        try {
            link = withTimeoutOrNull(handshakeTimeout) {
                val tls = begin()
                shakeHands(socket, tls)
                PskSocketLink(socket, tls, closeTimeout)
            }
            return link ?: throw PskSocketException("no TLS handshake within $handshakeTimeout")
        } catch (failure: PskSocketException) {
            throw failure
        } catch (failure: IOException) {
            throw PskSocketException("handshake failed, ${describeTlsFailure(failure)}", failure)
        } finally {
            if (link == null) socket.close()
        }
    }

    /**
     * Returns once the peer has proved it holds the key. It may already have sent data and said goodbye
     * by then, in the same breath: that is still a link, and [PskSocketLink.receive] reports both.
     */
    private suspend fun shakeHands(socket: AsyncSocket, tls: PskTls) {
        val received = ByteArray(HANDSHAKE_READ_BYTES)
        while (true) {
            socket.writeFully(tls.takeOutput())
            if (tls.isHandshakeDone) return
            val count = socket.read(received)
            if (count < 0) throw PskSocketException("the peer hung up during the handshake")
            try {
                tls.offer(received, count)
            } catch (failure: IOException) {
                tellPeerWhy(socket, tls)
                throw failure
            }
            // The peer may be gone, so our answer to its goodbye can fail. It is the link's to send.
            if (tls.isHandshakeDone && tls.isClosed) return
        }
    }

    /** Sends the alert that says why the handshake failed. Losing it costs the peer only the reason. */
    private suspend fun tellPeerWhy(socket: AsyncSocket, tls: PskTls) {
        try {
            socket.writeFully(tls.takeOutput())
        } catch (_: IOException) {
            // The peer has gone; the failure that got us here is the one to report.
        }
    }
}
