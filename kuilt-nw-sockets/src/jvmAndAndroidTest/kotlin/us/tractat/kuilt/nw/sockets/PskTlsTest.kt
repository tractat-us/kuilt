package us.tractat.kuilt.nw.sockets

import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.ContentType
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsExtensionsUtils
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.TlsCrypto
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import us.tractat.kuilt.nw.NwPskMaterial
import us.tractat.kuilt.test.assertAll
import java.security.SecureRandom
import java.util.Hashtable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Each side's handshake, driven in memory by a peer these tests control. */
class PskTlsTest {
    private val crypto = BcTlsCrypto(SecureRandom())
    private val key = keyFor("swatch-oyster-42")

    /**
     * Apple's client fails with `decode_error` on a server hello that answers `status_request`, and
     * BouncyCastle's own client does not mind, so only looking at the hello shows the difference.
     */
    @Test
    fun theServerHelloNeverAnswersStatusRequest() {
        val client = RecordingClient(crypto, key)
        shakeHands(client)
        assertAll(
            { assertTrue(client.connected) },
            { assertTrue(client.offered.containsKey(TlsExtensionsUtils.EXT_status_request), "the client must ask, or this tests nothing") },
            { assertFalse(client.answered.containsKey(TlsExtensionsUtils.EXT_status_request), "answered: ${client.answered.keys}") },
        )
    }

    @Test
    fun onlyTheAes128SuiteAtTls12IsAccepted() {
        val agreed = RecordingClient(crypto, key).also(::shakeHands)
        val otherSuite = RecordingClient(crypto, key, suite = CipherSuite.TLS_PSK_WITH_AES_256_GCM_SHA384)
        val otherVersion = RecordingClient(
            crypto, key, suite = CipherSuite.TLS_AES_128_GCM_SHA256, versions = ProtocolVersion.TLSv13.only(),
        )
        assertAll(
            { assertEquals(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256, agreed.selectedSuite) },
            { assertEquals(ProtocolVersion.TLSv12, agreed.selectedVersion) },
            { assertFailsWith<TlsFatalAlert> { shakeHands(otherSuite) } },
            { assertFailsWith<TlsFatalAlert> { shakeHands(otherVersion) } },
        )
    }

    @Test
    fun ourHelloOffersOneSuiteAndOneVersion() {
        val server = RecordingServer(crypto, key)
        shakeHands(PskTls.client(crypto, key), TlsServerProtocol().apply { accept(server) })
        assertAll(
            { assertTrue(server.connected) },
            { assertEquals(listOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256), server.offeredSuites - CipherSuite.TLS_EMPTY_RENEGOTIATION_INFO_SCSV) },
            { assertEquals(ProtocolVersion.TLSv12, server.offeredVersion) },
        )
    }

    /** A reply would wait for our next send, so a peer that kept asking could make us hold any amount. */
    @Test
    fun askingToRenegotiateGetsNoReply() {
        val peer = AskingServer().apply { accept(RecordingServer(crypto, key)) }
        val ours = PskTls.client(crypto, key)
        shakeHands(ours, peer)
        repeat(100) { peer.askToRenegotiate() }
        pass(peer, ours)
        assertEquals(0, ours.takeOutput().size)

        peer.writeApplicationData("still fine".encodeToByteArray(), 0, 10)
        pass(peer, ours)
        assertEquals("still fine", ours.takePlaintext()?.decodeToString())
    }

    private fun shakeHands(ours: PskTls, peer: TlsServerProtocol) {
        while (true) {
            val toPeer = ours.takeOutput()
            if (toPeer.isEmpty()) return
            peer.offerInput(toPeer)
            pass(peer, ours)
        }
    }

    private fun pass(peer: TlsServerProtocol, ours: PskTls) {
        val bytes = ByteArray(peer.availableOutputBytes).also { peer.readOutput(it, 0, it.size) }
        ours.offer(bytes, bytes.size)
    }

    /** Passes messages between [client] and the shipped server until neither has more to say. */
    private fun shakeHands(client: RecordingClient) {
        val server = PskTls.server(crypto, key)
        val protocol = TlsClientProtocol().apply { connect(client) }
        while (protocol.availableOutputBytes > 0) {
            val toServer = ByteArray(protocol.availableOutputBytes).also { protocol.readOutput(it, 0, it.size) }
            server.offer(toServer, toServer.size)
            protocol.offerInput(server.takeOutput())
        }
    }
}

private class RecordingClient(
    crypto: TlsCrypto,
    key: NwPskMaterial,
    private val suite: Int = CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256,
    private val versions: Array<ProtocolVersion> = ProtocolVersion.TLSv12.only(),
) : PSKTlsClient(crypto, key.identity, key.psk) {
    val offered = Hashtable<Any?, Any?>()
    val answered = Hashtable<Any?, Any?>()
    var connected = false
    var selectedSuite: Int? = null
    var selectedVersion: ProtocolVersion? = null

    override fun getSupportedVersions(): Array<ProtocolVersion> = versions
    override fun getSupportedCipherSuites(): IntArray = intArrayOf(suite)
    override fun getClientExtensions(): Hashtable<*, *> = super.getClientExtensions().also { offered.putAll(it) }

    override fun processServerExtensions(serverExtensions: Hashtable<*, *>?) {
        serverExtensions?.let { answered.putAll(it) }
        super.processServerExtensions(serverExtensions)
    }

    override fun notifySelectedCipherSuite(selectedCipherSuite: Int) {
        super.notifySelectedCipherSuite(selectedCipherSuite)
        selectedSuite = selectedCipherSuite
    }

    override fun notifyServerVersion(serverVersion: ProtocolVersion) {
        super.notifyServerVersion(serverVersion)
        selectedVersion = serverVersion
    }

    override fun notifyHandshakeComplete() {
        super.notifyHandshakeComplete()
        connected = true
    }
}

/** The shipped server, noting what the client offered it. */
private class RecordingServer(crypto: TlsCrypto, key: NwPskMaterial) : PskServer(crypto, key) {
    var offeredSuites = emptyList<Int>()
    var offeredVersion: ProtocolVersion? = null
    var connected = false

    override fun notifyClientVersion(clientVersion: ProtocolVersion) {
        super.notifyClientVersion(clientVersion)
        offeredVersion = clientVersion
    }

    override fun notifyOfferedCipherSuites(offeredCipherSuites: IntArray) {
        super.notifyOfferedCipherSuites(offeredCipherSuites)
        offeredSuites = offeredCipherSuites.toList()
    }

    override fun notifyHandshakeComplete() {
        super.notifyHandshakeComplete()
        connected = true
    }
}

private class AskingServer : TlsServerProtocol() {
    /** A `hello_request`: message type 0, and no body. */
    fun askToRenegotiate(): Unit = safeWriteRecord(ContentType.handshake, ByteArray(4), 0, 4)
}
