package us.tractat.kuilt.nw.sockets

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.tls.crypto.TlsCrypto
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import us.tractat.kuilt.nw.NwPskMaterial
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.ClosedChannelException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How long to wait before accepting again after the system refused to, for instance out of descriptors. */
private val ACCEPT_RETRY_DELAY = 100.milliseconds

private const val HANDSHAKE_READ_BYTES = 4 * 1024

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.sockets.PskSockets")

/**
 * Opens encrypted links to peers that hold the same key, over TCP. The other end can be this class or
 * Apple's Network.framework: both speak TLS 1.2 with a pre-shared key and one cipher suite,
 * `TLS_PSK_WITH_AES_128_GCM_SHA256`. Anything else is refused, and nothing is ever sent unencrypted.
 *
 * A link has no fixed host side: [dial] and [serve] give the same [PskSocketLink].
 *
 * Everything runs in the coroutine that calls it, but for a closed link's wait for its peer to close too, which runs in
 * [scope]. The timeouts are real network time, so do not call this on a virtual clock.
 *
 * @param material the key and the identity that names it. Both ends derive them from the same room key.
 * @param group the threads that complete socket operations. The caller owns it and shuts it down.
 * @param random the source of the handshake's random values.
 * @param scope what the wait of a closed link runs in. Cancelling it closes their sockets. [group] has to last until then.
 * @param handshakeTimeout how long a peer has to prove it holds the key, connecting included.
 * @param closeTimeout how long [PskSocketLink.close] may wait to say goodbye.
 * @param lateness how long the wait of a closed link may take, and for how much.
 * @param unfinishedLimit how many connections [serve] lets be part way through proving themselves at once.
 */
internal class PskSockets(
    private val material: NwPskMaterial,
    private val group: AsynchronousChannelGroup,
    random: SecureRandom,
    private val scope: CoroutineScope,
    private val handshakeTimeout: Duration = 10.seconds,
    private val closeTimeout: Duration = 2.seconds,
    private val lateness: Lateness = Lateness(),
    private val unfinishedLimit: HandshakeLimit = HandshakeLimit(total = 64, perAddress = 8),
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
            group.openSocket()
        } catch (failure: IOException) {
            throw PskSocketException("could not open a socket: ${failure.message}", failure)
        }
        return establish(socket) {
            socket.connect(address)
            PskTls.client(crypto, material)
        }
    }

    /**
     * Connects to one peer that may be reached at any of [addresses], only some of which work. Tries them in
     * order, starting the next as soon as the last fails or after [headStart], so a dead one costs that and
     * not its whole timeout. The first to finish its handshake goes to [onConnected], which then owns it, and
     * every other socket is closed, one that finishes a moment later included.
     *
     * [onConnected] runs before anything here can be cancelled, so the link is never lost on the way to it.
     * It must not block or throw. Returns once it has run.
     *
     * @param within how long all of it may take.
     * @throws PskSocketException if no address answered in time.
     */
    suspend fun dialAny(
        addresses: List<InetSocketAddress>,
        headStart: Duration,
        within: Duration,
        onConnected: (PskSocketLink) -> Unit,
    ) {
        val won = AtomicBoolean(false)
        val failures = ConcurrentLinkedQueue<PskSocketException>()
        withTimeoutOrNull(within) {
            coroutineScope {
                val attempts = Job(coroutineContext.job)
                for (address in addresses) {
                    val attempt = launch(attempts) {
                        try {
                            val link = dial(address)
                            if (won.compareAndSet(false, true)) {
                                onConnected(link)
                                attempts.cancelChildren()
                            } else {
                                link.close()
                            }
                        } catch (failure: PskSocketException) {
                            failures += failure
                        }
                    }
                    withTimeoutOrNull(headStart) { attempt.join() } // a win elsewhere ends this wait too
                    if (won.get()) break
                }
                if (won.get()) attempts.cancelChildren()
                attempts.complete()
            }
        }
        if (won.get()) return
        val last = failures.lastOrNull()
        throw PskSocketException("none of ${addresses.size} addresses answered within $within: ${last?.message}", last)
    }

    /** Binds a server socket to [address], on a port the system picks, for [serve]. */
    fun listenOn(address: InetAddress): AsynchronousServerSocketChannel {
        val server = try {
            group.openServerSocket()
        } catch (failure: IOException) {
            throw PskSocketException("could not open a server socket: ${failure.message}", failure)
        }
        try {
            return server.bind(InetSocketAddress(address, 0))
        } catch (failure: IOException) {
            server.closeQuietly()
            throw PskSocketException("could not listen: ${failure.message}", failure)
        }
    }

    /**
     * Accepts peers on [server] until cancelled, or until [server] is closed or its channel group is shut down.
     * Closes [server] on the way out.
     *
     * Each connection proves itself on its own, so one that says nothing, or sends something that is not
     * TLS, delays no other. A peer that proves it holds the key arrives at [onAccepted], which then owns
     * the link: links outlive this call. Everything else arrives at [onRefused]. Both run in this
     * coroutine's context, possibly at once on several threads, and must not block. A throw from either
     * ends the call.
     *
     * Connections still proving themselves are limited in number, both altogether and from one address, by
     * [unfinishedLimit]. One over the limit is closed at once and reported to [onRefused].
     */
    suspend fun serve(
        server: AsynchronousServerSocketChannel,
        onAccepted: (PskSocketLink) -> Unit,
        onRefused: (PskSocketException) -> Unit,
    ) {
        val unfinished = UnfinishedHandshakes(unfinishedLimit)
        try {
            coroutineScope {
                while (true) {
                    val socket = nextSocket(server, onRefused) ?: break
                    val from = socket.peerAddress
                    if (from == null || !unfinished.begin(from)) {
                        socket.close()
                        onRefused(PskSocketException(if (from == null) "the peer hung up at once" else "too many unfinished handshakes"))
                        continue
                    }
                    // UNDISPATCHED, so that a cancellation landing here still reaches the code that closes the socket.
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            admit(socket, onAccepted, onRefused)
                        } finally {
                            unfinished.end(from)
                        }
                    }
                }
            }
        } finally {
            server.closeQuietly()
        }
    }

    /** The next connection, or `null` once [server] or its channel group is of no more use. Outlasts a refusal by the system. */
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
        // Taken now: a failed handshake closes the socket, and a closed socket names neither end.
        val peer = socket.peerEnd
        val serverPort = socket.ownEnd?.port
        var tls: PskTls? = null
        val link = try {
            establish(socket) {
                socket.sendSmallFramesAtOnce()
                PskTls.server(crypto, material).also { tls = it }
            }
        } catch (cancelled: CancellationException) {
            // The peer finishes first, so it may hold a link this end has just thrown away. Say so, or it reads as a lost byte.
            if (tls?.isHandshakeDone == true) log.debug { "nw.sockets.admit-cancelled-after-handshake peer=$peer serverPort=$serverPort" }
            throw cancelled
        } catch (failure: PskSocketException) {
            if (tls?.isHandshakeDone == true) {
                log.debug(failure) { "nw.sockets.admit-refused-after-handshake peer=$peer serverPort=$serverPort" }
            }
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
                PskSocketLink(socket, tls, closeTimeout, lateness, scope)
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
