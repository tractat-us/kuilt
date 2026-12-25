package us.tractat.kuilt.websocket.tls

import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.sslConnector
import java.security.KeyStore
import java.security.SecureRandom
import kotlin.io.encoding.Base64

/**
 * A new in-memory [KeyStore] holding this identity's leaf key under [alias], with the certificate
 * chain [HostTlsIdentity.certificateChain]: the leaf, then the CA.
 *
 * A server engine that reads its key from a `KeyStore` presents the entry's whole chain, so a peer
 * pinning the CA ([caPinningTrustManager]) finds the CA certificate it checks the leaf against.
 * [hostTlsConnector] builds one for a Ktor server; this is for wiring a connector or another engine
 * by hand, passing it the same [alias] and [password].
 *
 * The store is PKCS#12, which the JVM and Android both provide. [password] protects the entry and the
 * store; both live only in memory.
 *
 * **Hand an engine a fresh copy of [password] each time it asks.** Ktor's connector takes the
 * passwords as suppliers, and Netty zeroes the array a supplier returns once it has read the key,
 * so a supplier returning the same array, or [password] itself, gives the next reader zeros:
 * `keyStorePassword = { password.copyOf() }`.
 */
public fun HostTlsIdentity.keyStore(alias: String, password: CharArray): KeyStore =
    KeyStore.getInstance("PKCS12").apply {
        load(null, password)
        setKeyEntry(alias, leafPrivateKey, password, certificateChain.toTypedArray())
    }

/**
 * Add an HTTPS connector to a Ktor server that presents [identity]'s leaf and its CA.
 *
 * Call it inside `embeddedServer(Netty, configure = { hostTlsConnector(identity, host, port) }) { … }`.
 * A peer that holds [HostTlsIdentity.caPin] connects with [caPinningTrustManager] in its client
 * engine; the leaf's names are the ones that client's own hostname check sees.
 *
 * **A reissued leaf is served only after a restart.** The engine reads the key and chain once, when
 * the server starts: Netty builds its TLS context from the store then and keeps it, and Ktor's
 * connector has no hook for a key manager that could answer from a newer identity. So when
 * [HostTlsIdentity.needsReissue] says to renew, [reissue][HostTlsIdentity.reissue], keep the new
 * identity, stop the server and start one with it. Peers keep their pin: the CA is the same. On
 * the JVM, a Netty server can renew in place instead with `renewableHostTlsConnector`.
 *
 * It needs an engine that serves HTTPS, such as Netty. Ktor's CIO server engine refuses an HTTPS
 * connector when it starts.
 *
 * @param host the address to bind, such as `127.0.0.1` for this device only.
 * @param port the port to bind; `0` picks a free one, which `resolvedConnectors()` reports.
 */
public fun ApplicationEngine.Configuration.hostTlsConnector(identity: HostTlsIdentity, host: String, port: Int) {
    // Never written anywhere: it guards an in-memory store that dies with the engine.
    val password = Base64.Default.encode(ByteArray(PASSWORD_BYTES).also(SecureRandom()::nextBytes)).toCharArray()
    sslConnector(
        keyStore = identity.keyStore(HOST_KEY_ALIAS, password),
        keyAlias = HOST_KEY_ALIAS,
        // A copy each time: Netty zeroes the array it is handed once it has read the key.
        keyStorePassword = { password.copyOf() },
        privateKeyPassword = { password.copyOf() },
    ) {
        this.host = host
        this.port = port
    }
}

private const val HOST_KEY_ALIAS = "kuilt-host"
private const val PASSWORD_BYTES = 18
