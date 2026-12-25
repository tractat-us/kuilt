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
 * **Set `enableHttp2 = false` on the engine before calling it.** Ktor turns HTTP/2 on by default,
 * and then runs the hook this relies on only once the TLS handshake has finished, too late to
 * choose the leaf. Turning it off is an engine-wide change, so it is left to the caller: this
 * throws while HTTP/2 is on, even if a later line would have turned it off. A WebSocket upgrades
 * over HTTP/1.1 either way. Ktor reads the option when the engine starts, so turning HTTP/2 back on
 * after the call is caught later: each connection is closed after its handshake, before any request
 * is served, and the server's log says why.
 *
 * **Call it once per engine.** Ktor builds the connector's TLS context once, at start, and the
 * engine's `channelPipelineConfig` hook is the only place to swap it per connection, so this
 * replaces that hook, running any hook set before it afterwards. The hook runs for every
 * connection, so every HTTPS connector on the engine presents [identity]. Do not assign the hook
 * after calling this: that drops the swap, and the server presents its first leaf until it restarts.
 *
 * @param host the address to bind, such as `127.0.0.1` for this device only.
 * @param port the port to bind; `0` picks a free one, which `resolvedConnectors()` reports.
 * @throws IllegalStateException when the engine has HTTP/2 on; the engine is left as it was.
 */
public fun NettyApplicationEngine.Configuration.renewableHostTlsConnector(
    identity: () -> HostTlsIdentity,
    host: String,
    port: Int,
) {
    check(!enableHttp2) {
        "renewableHostTlsConnector cannot choose a connection's leaf with HTTP/2 on: " +
            "set enableHttp2 = false on the engine before calling it"
    }
    val contexts = ServedContexts()
    hostTlsConnector(identity(), host, port)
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
