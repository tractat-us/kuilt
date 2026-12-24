package us.tractat.kuilt.websocket.tls

import io.ktor.server.netty.NettyApplicationEngine
import io.netty.channel.ChannelPipeline
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslHandler
import java.util.concurrent.atomic.AtomicReference

/**
 * Add an HTTPS connector to a Netty server that presents whichever identity [identity] returns when
 * a connection arrives, so a reissued leaf reaches new connections with no restart.
 *
 * It is [hostTlsConnector] for a host that renews in place: keep the current identity somewhere
 * [identity] reads it, such as an `AtomicReference`, and when [HostTlsIdentity.needsReissue] says
 * to, store the [reissue][HostTlsIdentity.reissue] there. The next handshake presents the new leaf
 * and its CA. A connection already open keeps the leaf it was opened with, and stays open: an
 * established `wss` session never sees the change. Peers keep their pin, since the CA is the same.
 *
 * [identity] is called once per connection, on a Netty event-loop thread, so it must be cheap and
 * thread-safe. Its first value is read here, to start the connector. Each distinct identity it
 * returns is turned into a TLS context once and reused until it returns another; a connection
 * whose call throws is closed.
 *
 * **It sets two engine-wide options, so call it once per engine.** Ktor builds the connector's TLS
 * context once, at start, and a Netty `channelPipelineConfig` hook is the only place to swap it per
 * connection, so this replaces that hook (running any hook set before it afterwards). That hook
 * runs for every connection, so every HTTPS connector on the engine presents [identity]. And it
 * turns HTTP/2 off: with HTTP/2 on, Ktor runs the hook only once the TLS handshake has finished,
 * too late to choose the leaf. A WebSocket upgrades over HTTP/1.1 either way. Set neither option
 * after calling it; a connection that finds its handshake already done is closed, saying why.
 *
 * @param host the address to bind, such as `127.0.0.1` for this device only.
 * @param port the port to bind; `0` picks a free one, which `resolvedConnectors()` reports.
 */
public fun NettyApplicationEngine.Configuration.renewableHostTlsConnector(
    identity: () -> HostTlsIdentity,
    host: String,
    port: Int,
) {
    val contexts = ServedContexts()
    hostTlsConnector(identity(), host, port)
    enableHttp2 = false
    val before = channelPipelineConfig
    channelPipelineConfig = {
        presentCurrent(contexts.forIdentity(identity()))
        before()
    }
}

/**
 * Swap the handler Ktor added for one built from [context], before any byte of the handshake.
 *
 * @throws IllegalStateException when the handshake has already run, which is what HTTP/2 being
 *   turned back on after [renewableHostTlsConnector] looks like here. Swapping then would tear the
 *   connection mid-stream with no word why; the throw closes it with one.
 */
private fun ChannelPipeline.presentCurrent(context: SslContext) {
    // A pipeline without one belongs to a plain connector on the same engine.
    val startup = get(SSL_HANDLER) as? SslHandler ?: return
    check(!startup.handshakeFuture().isDone) {
        "the TLS handshake ran before the leaf could be chosen: renewableHostTlsConnector needs enableHttp2 = false"
    }
    replace(SSL_HANDLER, SSL_HANDLER, SslHandler(context.newEngine(channel().alloc())))
}

/**
 * The TLS context of the identity served last. Lock-free: two connections racing past a reissue may
 * both build the new context, and the loser's is dropped; each connection still gets a context
 * built from one whole identity, never a leaf from one and a key from another.
 */
private class ServedContexts {
    private class Served(val identity: HostTlsIdentity, val context: SslContext)

    private val last = AtomicReference<Served?>(null)

    fun forIdentity(identity: HostTlsIdentity): SslContext {
        last.get()?.takeIf { it.identity === identity }?.let { return it.context }
        val built = Served(identity, SslContextBuilder.forServer(identity.leafPrivateKey, identity.certificateChain).build())
        last.set(built)
        return built.context
    }
}

/** The name Ktor gives its TLS handler in each connection's pipeline. */
private const val SSL_HANDLER = "ssl"
