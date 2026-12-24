package us.tractat.kuilt.websocket.tls

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.websocket.LOOPBACK_HOST
import java.net.InetAddress
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * A Netty server started with [renewableHostTlsConnector] is handed a reissued identity while a
 * `wss` session is open on it. Real sockets on loopback, real clients each trusting only
 * [caPinningTrustManager]: the session is Ktor's OkHttp engine, the new handshakes are OkHttp and
 * Ktor CIO.
 *
 * Each client records the chain the server presented, so "the new leaf" is read off the handshake
 * itself rather than inferred from a request succeeding: the old and the new leaf share a CA and
 * a key, so either would succeed.
 *
 * Servers are built outside any `runBlocking`, as in `HostTlsServingTest`, so [tearDown] can stop
 * them.
 */
class HostTlsRenewalTest {

    private val servers = mutableListOf<EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>>()

    @AfterTest
    fun tearDown() {
        servers.forEach { it.stop(gracePeriodMillis = 100, timeoutMillis = 1_000) }
    }

    @Test
    fun aReissuedLeafReachesTheNextHandshakeWhileAnOpenSessionKeepsItsOwn() {
        val first = lanIdentity()
        val renewed = first.reissue(renewedNames, LeafLifetime.Maximum, mintClock)
        val current = AtomicReference(first)
        val server = serve(current::get)
        val port = portOf(server)
        val sessionTrust = RecordingTrustManager(caPinningTrustManager(first.caPin, mintClock))
        val okHttpTrust = RecordingTrustManager(caPinningTrustManager(first.caPin, mintClock))
        val cioTrust = RecordingTrustManager(caPinningTrustManager(first.caPin, mintClock))

        val (before, after) = wssClient(sessionTrust).use { client ->
            runBlocking {
                val session = withTimeout(FENCE) { client.webSocketSession("wss://$LOOPBACK_HOST:$port/echo") }
                val before = session.echo("before the reissue")
                current.set(renewed)
                okHttpGet(port, okHttpTrust)
                cioGet(port, cioTrust)
                val after = session.echo("after the reissue")
                session.close()
                before to after
            }
        }

        assertAll(
            { assertNotEquals(first.leafCertificate, renewed.leafCertificate, "the reissue must mint a different leaf") },
            { assertEquals(listOf(first.certificateChain), sessionTrust.presented) },
            { assertEquals("before the reissue", before) },
            { assertEquals(listOf(renewed.certificateChain), okHttpTrust.presented) },
            { assertEquals(listOf(renewed.certificateChain), cioTrust.presented) },
            { assertEquals("after the reissue", after) },
        )
    }

    @Test
    fun aPlainConnectorOnTheSameEngineStillServes() {
        val identity = lanIdentity()
        val server = start(
            embeddedServer(Netty, configure = {
                renewableHostTlsConnector({ identity }, host = LOOPBACK_HOST, port = 0)
                connector {
                    host = LOOPBACK_HOST
                    port = 0
                }
            }) { respond() },
        )
        val ports = runBlocking { server.engine.resolvedConnectors() }.associate { it.type.name to it.port }
        val trust = RecordingTrustManager(caPinningTrustManager(identity.caPin, mintClock))

        assertAll(
            { assertEquals(BODY, okHttpGet(checkNotNull(ports["HTTPS"]), trust)) },
            { assertEquals(listOf(identity.certificateChain), trust.presented) },
            {
                val plain = OkHttpClient()
                val url = "http://$LOOPBACK_HOST:${checkNotNull(ports["HTTP"])}/"
                assertEquals(BODY, plain.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() })
            },
        )
    }

    private suspend fun DefaultClientWebSocketSession.echo(text: String): String = withTimeout(FENCE) {
        send(Frame.Text(text))
        (incoming.receive() as Frame.Text).readText()
    }

    /** Passes every check to [delegate], keeping each chain a server presented. */
    private class RecordingTrustManager(private val delegate: X509TrustManager) : X509TrustManager by delegate {
        val presented = mutableListOf<List<X509Certificate>>()

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            presented += chain.orEmpty().toList()
            delegate.checkServerTrusted(chain, authType)
        }
    }

    private fun sslContext(trust: X509TrustManager) = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }

    private fun wssClient(trust: X509TrustManager) = HttpClient(OkHttp) {
        engine { config { sslSocketFactory(sslContext(trust).socketFactory, trust) } }
        install(ClientWebSockets)
    }

    private fun okHttpGet(port: Int, trust: X509TrustManager): String {
        val client = OkHttpClient.Builder()
            .sslSocketFactory(sslContext(trust).socketFactory, trust)
            .callTimeout(FENCE.toJavaDuration())
            .build()
        try {
            return client.newCall(Request.Builder().url("https://$LOOPBACK_HOST:$port/").build()).execute().use { it.body.string() }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun cioGet(port: Int, trust: X509TrustManager): String = runBlocking {
        HttpClient(CIO) { engine { https { trustManager = trust } } }.use { client ->
            withTimeout(FENCE) { client.get("https://$LOOPBACK_HOST:$port/").bodyAsText() }
        }
    }

    private fun serve(identity: () -> HostTlsIdentity) = start(
        embeddedServer(Netty, configure = { renewableHostTlsConnector(identity, host = LOOPBACK_HOST, port = 0) }) { respond() },
    )

    private fun Application.respond() {
        install(WebSockets)
        routing {
            get("/") { call.respondText(BODY) }
            webSocket("/echo") {
                for (frame in incoming) send(Frame.Text((frame as Frame.Text).readText()))
            }
        }
    }

    private fun start(server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>) =
        server.also {
            servers += it
            it.start(wait = false)
        }

    private fun portOf(server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>): Int =
        runBlocking { server.engine.resolvedConnectors().single().port }

    private companion object {
        const val BODY = "served by a renewable connector"
        val FENCE = 30.seconds

        /** What a host renews for when it moves to another address: its old names and one more. */
        val renewedNames = HostNames(hostNames.dnsNames, hostNames.ipAddresses + InetAddress.getByName("192.168.1.30"))
    }
}
