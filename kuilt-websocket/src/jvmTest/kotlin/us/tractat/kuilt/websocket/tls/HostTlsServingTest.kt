package us.tractat.kuilt.websocket.tls

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.websocket.LOOPBACK_HOST
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.fail
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * A real Netty server on a loopback socket serves a [HostTlsIdentity] through [hostTlsConnector],
 * and two real client engines, each trusting only [caPinningTrustManager], make a request to it:
 * OkHttp (through JSSE) and Ktor CIO (through Ktor's own TLS).
 *
 * Every refusal row runs the honest case on the same fixture first, so a refusal is the condition's
 * doing and not a rig that never reaches a handshake; and a refusal counts only when the failure
 * carries the trust manager's own [CertificateException] with the message of the check that fired.
 *
 * Both clients also check the dialled host against the leaf's names (OkHttp's hostname verifier
 * after the handshake, CIO inside it); every leaf here names `127.0.0.1`, which is what they dial,
 * so a refusal below is never that check.
 *
 * Servers are built outside any `runBlocking`, so their jobs are roots that [tearDown] stops; inside
 * a `runBlocking` the scoped `embeddedServer` overload would parent the server to it and deadlock.
 */
class HostTlsServingTest {

    private val servers = mutableListOf<EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>>()

    @AfterTest
    fun tearDown() {
        servers.forEach { it.stop(gracePeriodMillis = 100, timeoutMillis = 1_000) }
    }

    @Test
    fun okHttpAndCioCompleteAPinnedRequestAndTheServerSendsTheLeafThenTheCa() {
        val identity = lanIdentity()
        val port = serve(identity)
        val trust = caPinningTrustManager(identity.caPin, mintClock)

        val okHttp = okHttpGet(port, trust)
        assertAll(
            { assertEquals(BODY, okHttp.body) },
            { assertEquals(identity.certificateChain, okHttp.peerCertificates) },
            { assertEquals(BODY, cioGet(port, trust)) },
        )
    }

    @Test
    fun aClientPinningAnotherCaIsRefused() {
        val identity = lanIdentity()
        val port = serve(identity)
        val otherPin = lanAuthority("another host's CA").pin

        assertBothAccept(port, caPinningTrustManager(identity.caPin, mintClock))
        assertBothRefuse(port, caPinningTrustManager(otherPin, mintClock), NO_PINNED_CA)
    }

    @Test
    fun anExpiredLeafIsRefused() {
        val identity = lanAuthority().issue(hostNames, LeafLifetime(1), mintClock)
        val port = serve(identity)

        assertBothAccept(port, caPinningTrustManager(identity.caPin, mintClock))
        assertBothRefuse(port, caPinningTrustManager(identity.caPin, clockAfter(2.days)), CHAIN_DOES_NOT_HOLD, "expired")
    }

    @Test
    fun aLeafNamingAHostOutsideTheCaNameConstraintsIsRefused() {
        val authority = lanAuthority()
        val honestPort = serve(authority.issue(hostNames, LeafLifetime.Maximum, mintClock))
        // `issue` refuses these names, so sign the leaf directly. It still names 127.0.0.1, so each
        // client's hostname check passes and only the CA's constraints can refuse it.
        val outside = HostNames(listOf("bank.example.com"), listOf(InetAddress.getByName(LOOPBACK_HOST)))
        val honest = lanIdentity(authority)
        val leaf = authority.signLeaf(honest.leafCertificate.publicKey, outside, LeafLifetime.Maximum, mintedAt)
        val outsidePort = serve(HostTlsIdentity(authority, leaf, honest.leafPrivateKey))
        val trust = caPinningTrustManager(authority.pin, mintClock)

        assertBothAccept(honestPort, trust)
        assertBothRefuse(outsidePort, trust, CHAIN_DOES_NOT_HOLD, "name constraints")
    }

    @Test
    fun aServerSendingOnlyItsLeafIsRefused() {
        val identity = lanIdentity()
        val fullChainPort = serve(identity)
        val leafOnlyPort = serveLeafOnly(identity)
        val trust = caPinningTrustManager(identity.caPin, mintClock)

        assertBothAccept(fullChainPort, trust)
        assertBothRefuse(leafOnlyPort, trust, NO_PINNED_CA)
    }

    private fun assertBothAccept(port: Int, trust: X509TrustManager) = assertAll(
        { assertEquals(BODY, okHttpGet(port, trust).body) },
        { assertEquals(BODY, cioGet(port, trust)) },
    )

    private fun assertBothRefuse(port: Int, trust: X509TrustManager, vararg because: String) = assertAll(
        { assertRefused(because) { okHttpGet(port, trust) } },
        { assertRefused(because) { cioGet(port, trust) } },
    )

    /** The handshake failed on the pin's own check, and on the one [because] names. */
    private fun assertRefused(because: Array<out String>, request: () -> Unit) {
        val failure = assertFails(request)
        val refusal = generateSequence(failure) { it.cause }.filterIsInstance<CertificateException>().firstOrNull()
            ?: fail("refused for a reason other than the server's certificate: $failure", failure)
        val reasons = generateSequence<Throwable>(refusal) { it.cause }.joinToString(" <- ") { it.message.orEmpty() }
        because.forEach { assertContains(reasons, it, ignoreCase = true) }
    }

    private class OkHttpResult(val body: String, val peerCertificates: List<X509Certificate>)

    private fun okHttpGet(port: Int, trust: X509TrustManager): OkHttpResult {
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val client = OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trust)
            // A fence for a hang, not a verdict: a refusal is read from the failure's type.
            .callTimeout(FENCE.toJavaDuration())
            .build()
        try {
            client.newCall(Request.Builder().url("https://$LOOPBACK_HOST:$port/").build()).execute().use { response ->
                return OkHttpResult(
                    body = response.body.string(),
                    peerCertificates = response.handshake?.peerCertificates.orEmpty().map { it as X509Certificate },
                )
            }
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

    /** Serve [identity] through [hostTlsConnector] on a free loopback port, and return the port. */
    private fun serve(identity: HostTlsIdentity): Int = start(
        embeddedServer(Netty, configure = { hostTlsConnector(identity, host = LOOPBACK_HOST, port = 0) }) { respond() },
    )

    /** What a misconfigured host does: the leaf's key with a chain of the leaf alone. */
    private fun serveLeafOnly(identity: HostTlsIdentity): Int {
        val password = "leaf-only".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("leaf", identity.leafPrivateKey, password, arrayOf(identity.leafCertificate))
        }
        return start(
            embeddedServer(Netty, configure = {
                sslConnector(store, "leaf", { password.copyOf() }, { password.copyOf() }) {
                    host = LOOPBACK_HOST
                    port = 0
                }
            }) { respond() },
        )
    }

    private fun io.ktor.server.application.Application.respond() {
        routing { get("/") { call.respondText(BODY) } }
    }

    private fun start(server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>): Int {
        servers += server
        server.start(wait = false)
        return runBlocking { server.engine.resolvedConnectors().single().port }
    }

    private companion object {
        const val BODY = "served over the pinned chain"
        const val NO_PINNED_CA = "no certificate in the server's chain carries the pinned CA key"
        const val CHAIN_DOES_NOT_HOLD = "does not hold under the pinned CA"
        val FENCE = 60.seconds
    }
}
