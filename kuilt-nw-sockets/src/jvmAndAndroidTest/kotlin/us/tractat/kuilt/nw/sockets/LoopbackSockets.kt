package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.nw.NwPsk
import us.tractat.kuilt.nw.NwPskMaterial
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
import java.security.SecureRandom
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val SERVICE_TYPE: String = "_kuilt._tcp"

internal fun keyFor(roomKey: String): NwPskMaterial = NwPsk.derive(roomKey, SERVICE_TYPE)

/** Outer bound, so that a hang fails instead of stopping the run. Far above anything measured. */
private val BACKSTOP = 60.seconds

/**
 * Real sockets on `127.0.0.1` for one test. Afterwards it asks the channel group to shut down, which it
 * does only once **every** socket opened in it is closed and its threads have ended. So each test that
 * runs in here also proves that it left no socket and no thread behind.
 */
internal fun onLoopback(body: suspend Loopback.() -> Unit) {
    val group = AsynchronousChannelGroup.withFixedThreadPool(2, daemons)
    try {
        runBlocking { withTimeout(BACKSTOP) { coroutineScope { Loopback(group, this).body() } } }
        group.shutdown()
        assertTrue(group.awaitTermination(10, TimeUnit.SECONDS), "a socket opened by this test was never closed")
    } finally {
        group.shutdownNow()
    }
}

internal val daemons = ThreadFactory { Thread(it, "psk-loopback").apply { isDaemon = true } }

internal class Loopback(val group: AsynchronousChannelGroup, val scope: CoroutineScope) {

    fun sockets(
        key: NwPskMaterial,
        handshakeTimeout: Duration = 20.seconds,
        closeTimeout: Duration = 2.seconds,
        lateness: Lateness = Lateness(),
        unfinishedLimit: HandshakeLimit = HandshakeLimit(total = 64, perAddress = 8),
    ): PskSockets = PskSockets(key, group, SecureRandom(), scope, handshakeTimeout, closeTimeout, lateness, unfinishedLimit)

    /** A server socket bound to a port the system picked, handed over still bound. */
    fun boundServer(): AsynchronousServerSocketChannel = AsynchronousServerSocketChannel.open(group)
        .bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))

    /** A plain TCP connection to [host], for a peer that does not speak TLS. */
    suspend fun rawConnection(host: InetSocketAddress): AsyncSocket =
        AsyncSocket(AsynchronousSocketChannel.open(group)).also { it.connect(host) }

    fun host(sockets: PskSockets): Host = Host(boundServer(), sockets, scope)
}

/** A running [PskSockets.serve], and what it reported. */
internal class Host(server: AsynchronousServerSocketChannel, sockets: PskSockets, scope: CoroutineScope) {
    val address: InetSocketAddress = server.localAddress as InetSocketAddress
    val accepted = Channel<PskSocketLink>(Channel.UNLIMITED)
    val refused = Channel<PskSocketException>(Channel.UNLIMITED)
    val serving: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        sockets.serve(server, onAccepted = { accepted.trySend(it) }, onRefused = { refused.trySend(it) })
    }

    suspend fun stop() {
        serving.cancel()
        serving.join()
    }
}

/** Receives until [count] bytes are in. */
internal suspend fun PskSocketLink.receiveExactly(count: Int): ByteArray {
    val got = ByteArrayOutputStream()
    while (got.size() < count) got.write(receive() ?: throw IOException("closed after ${got.size()} of $count bytes"))
    return got.toByteArray()
}

/** True once the peer has closed this connection, with or without a reset. */
internal suspend fun AsyncSocket.isHungUpOn(): Boolean {
    val buffer = ByteArray(1024)
    return try {
        do { val count = read(buffer) } while (count >= 0)
        true
    } catch (_: IOException) {
        true
    }
}

/** Every message in the failure and its causes, for checking what they say and what they give away. */
internal fun Throwable.allMessages(): String = generateSequence(this) { it.cause }.joinToString("\n") { it.toString() }
