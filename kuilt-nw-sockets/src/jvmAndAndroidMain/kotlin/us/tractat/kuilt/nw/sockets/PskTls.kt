package us.tractat.kuilt.nw.sockets

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.PSKTlsServer
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsFatalAlertReceived
import org.bouncycastle.tls.TlsPSKIdentityManager
import org.bouncycastle.tls.TlsProtocol
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.TlsCrypto
import us.tractat.kuilt.nw.NwPskMaterial
import java.io.IOException
import java.security.MessageDigest

/** What Network.framework negotiates for a TLS 1.2 pre-shared key. There is no fallback from it. */
private val ONLY_SUITE = intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)

internal class PskClient(crypto: TlsCrypto, material: NwPskMaterial) :
    PSKTlsClient(crypto, material.identity, material.psk) {
    override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()
    override fun getSupportedCipherSuites(): IntArray = ONLY_SUITE.copyOf()
}

internal open class PskServer(crypto: TlsCrypto, material: NwPskMaterial) :
    PSKTlsServer(crypto, OneIdentity(material)) {
    override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()
    override fun getSupportedCipherSuites(): IntArray = ONLY_SUITE.copyOf()

    /**
     * Never answer `status_request`. BouncyCastle does by default, although a pre-shared-key handshake
     * has no certificate to give a status for, and Apple's client then fails with `decode_error`.
     */
    override fun allowCertificateStatus(): Boolean = false
}

/** Knows one key. Any other identity gets no key, which BouncyCastle answers with `unknown_psk_identity`. */
private class OneIdentity(private val material: NwPskMaterial) : TlsPSKIdentityManager {
    override fun getHint(): ByteArray? = null

    /** A copy each time: BouncyCastle zeroes the array it is given once it has used it. */
    override fun getPSK(identity: ByteArray?): ByteArray? =
        if (MessageDigest.isEqual(identity, material.identity)) material.psk.copyOf() else null
}

/**
 * One side of a TLS session, turning bytes from the network into bytes for the app and back. It does no
 * IO: BouncyCastle's non-blocking mode takes what arrived and hands back what to send, so a slow or
 * silent peer never holds a thread, and a cancelled coroutine has nothing to interrupt.
 *
 * Safe to use from several threads. Bytes to send come out in the order they must go on the wire, so a
 * caller that takes and writes them must not let another caller do the same in between.
 */
internal class PskTls private constructor(private val protocol: TlsProtocol) {
    private val lock = reentrantLock()

    val isConnected: Boolean get() = lock.withLock { protocol.isConnected }

    /** True once either side has said goodbye, or the session has failed. */
    val isClosed: Boolean get() = lock.withLock { protocol.isClosed }

    /** Hands over [count] bytes from the network. Bytes arriving after the session closed are dropped. */
    fun offer(ciphertext: ByteArray, count: Int): Unit = lock.withLock {
        if (!protocol.isClosed) protocol.offerInput(ciphertext, 0, count)
    }

    /** The app bytes decrypted so far, or `null` when there are none. */
    fun takePlaintext(): ByteArray? = lock.withLock {
        protocol.availableInputBytes.takeIf { it > 0 }
            ?.let { size -> ByteArray(size).also { protocol.readInput(it, 0, size) } }
    }

    /** Encrypts part of [plaintext] and returns everything that is now waiting to be sent. */
    fun encrypt(plaintext: ByteArray, offset: Int, count: Int): ByteArray = lock.withLock {
        protocol.writeApplicationData(plaintext, offset, count)
        takeOutput()
    }

    /** Everything waiting to be sent: handshake messages and alerts. Empty when there is nothing. */
    fun takeOutput(): ByteArray = lock.withLock {
        ByteArray(protocol.availableOutputBytes).also { if (it.isNotEmpty()) protocol.readOutput(it, 0, it.size) }
    }

    /** Ends the session, returning the goodbye the peer should see. Empty if it was already over. */
    fun sayGoodbye(): ByteArray = lock.withLock {
        if (!protocol.isClosed) protocol.close()
        takeOutput()
    }

    companion object {
        fun client(crypto: TlsCrypto, material: NwPskMaterial): PskTls =
            PskTls(TlsClientProtocol().apply { connect(PskClient(crypto, material)) })

        fun server(crypto: TlsCrypto, material: NwPskMaterial): PskTls =
            PskTls(TlsServerProtocol().apply { accept(PskServer(crypto, material)) })
    }
}

/** Says why TLS failed, in terms of the alert either side raised. Neither carries key bytes. */
internal fun describeTlsFailure(failure: IOException): String = when (failure) {
    is TlsFatalAlertReceived -> "the peer refused it: ${AlertDescription.getName(failure.alertDescription)}"
    is TlsFatalAlert -> "refused here: ${AlertDescription.getName(failure.alertDescription)}"
    else -> "${failure::class.java.simpleName}: ${failure.message}"
}
