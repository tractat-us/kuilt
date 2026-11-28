package us.tractat.kuilt.websocket

import io.ktor.http.Url
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantScope
import kotlin.io.encoding.Base64

/**
 * Proves this device's key to a server on every dial, for a request that carries nothing but a URL:
 * a browser's WebSocket upgrade, or a plain HTTP request.
 *
 * Each [dialContext] call fetches a fresh nonce from the server, signs a [DeviceProof] over it with
 * the device's own key, and answers the [WebSocketDialContext] that carries the proof, and the pass
 * the device holds from [issuer], in the query. Hand it to a loom as its `weft`, so a reconnect
 * proves the key again instead of replaying the proof the server has already spent:
 *
 * ```kotlin
 * val loom = KtorMeshClientLoom(httpClient, weft = { dialer.dialContext(boardUrl) })
 * ```
 *
 * Two things it never takes from the server:
 *
 * - **The audience.** It is the origin of the URL passed to [dialContext], as `scheme://host[:port]`
 *   with `ws` as `http` and `wss` as `https`. A hostile server that relays a real server's nonce
 *   gets a proof made out to itself, which the real server refuses. The [fetchNonce] answer is
 *   opaque bytes and nothing else, so there is nothing else in it to take.
 * - **The issuer.** The pass presented is the one [issuer] granted, named by the app, which knows it
 *   from the pass it was given. A server cannot fish for the device's other passes by naming
 *   another host.
 *
 * The URL given to [dialContext] must be the one the loom dials: a proof for any other origin or path
 * is refused, so a mismatch fails closed.
 *
 * @param keyStore The device's own store: its key signs the proof, and its passes are presented.
 * @param issuer The host whose pass is presented. A device holding no pass from it dials with the
 *   proof alone, and the server treats it as a newcomer.
 * @param roomId The room the server checks a pass against, as its gate names it. A store keeps one
 *   pass per issuer and scope, so up to two from [issuer] can cover [roomId]: one for that room and
 *   one for every room of the issuer's. The query carries one, so the one issued last is presented.
 * @param fetchNonce Fetches a fresh nonce from the server for the URL being dialled, and answers
 *   its bytes as served, decoded from the server's base64url. Called once per [dialContext], never
 *   cached. A throw propagates out of [dialContext], and so out of the dial.
 * @sample us.tractat.kuilt.websocket.sampleDeviceProofDialer
 */
public class DeviceProofDialer(
    private val keyStore: DeviceKeyStore,
    private val issuer: DidKey,
    private val roomId: String,
    private val fetchNonce: suspend (dialUrl: String) -> ByteArray,
) {
    /**
     * The query a dial to [url] carries: `kuilt-proof`, a [DeviceProof] over a nonce fetched for this
     * call alone, and `kuilt-pass`, [issuer]'s pass covering [roomId], when the device holds one.
     * Both are base64url without padding.
     *
     * @throws IllegalArgumentException when [url] is not an absolute `ws`, `wss`, `http` or `https`
     *   URL, or the server's nonce is empty.
     */
    public suspend fun dialContext(url: String): WebSocketDialContext {
        val target = DialTarget.of(url)
        val nonce = fetchNonce(url)
        val proof = DeviceProof.sign(keyStore.deviceKey(), target.audience, target.resource, nonce)
        val pass = passFor()
        return WebSocketDialContext(
            queryParams = buildMap {
                put(PROOF_QUERY_PARAM, WIRE_BASE64.encode(proof.wire))
                if (pass != null) put(PASS_QUERY_PARAM, WIRE_BASE64.encode(pass.wire))
            },
        )
    }

    private suspend fun passFor(): Grant? =
        keyStore.grants()
            .filter { it.issuer == issuer && it.covers(roomId) }
            .maxByOrNull { it.issuedAt }

    internal companion object {
        /** The query parameter carrying the proof's [DeviceProof.wire]. */
        const val PROOF_QUERY_PARAM: String = "kuilt-proof"

        /** The query parameter carrying the presented pass's [Grant.wire]. */
        const val PASS_QUERY_PARAM: String = "kuilt-pass"

        val WIRE_BASE64: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    }
}

private fun Grant.covers(roomId: String): Boolean = when (val scope = scope) {
    is GrantScope.Room -> scope.roomId == roomId
    GrantScope.AnyRoomOfIssuer -> true
}

/**
 * What a proof for a dial to one URL names: the [audience], its origin as `scheme://host[:port]`
 * (`ws` as `http`, `wss` as `https`, the port only when it is not the scheme's default, the host in
 * lower case), and the [resource], its path as written, with no query. An empty path is `/`, the path
 * the request carries.
 */
internal class DialTarget private constructor(val audience: String, val resource: String) {
    companion object {
        private val ORIGIN_SCHEMES = mapOf("ws" to "http", "wss" to "https", "http" to "http", "https" to "https")
        private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443)

        fun of(url: String): DialTarget {
            // Ktor reads a URL with no scheme as relative to http://localhost, which would sign a
            // proof for an origin nobody named. Read the scheme before Ktor does.
            val written = url.substringBefore("://", missingDelimiterValue = "").lowercase()
            val scheme = requireNotNull(ORIGIN_SCHEMES[written]) {
                "a device proof is made for an absolute ws, wss, http or https URL, got $url"
            }
            val parsed = Url(url)
            val host = parsed.host.lowercase()
            require(host.isNotEmpty()) { "a device proof's URL names no host: $url" }
            val authority = if (':' in host) "[$host]" else host
            val port = if (parsed.port == DEFAULT_PORTS.getValue(scheme)) "" else ":${parsed.port}"
            return DialTarget(audience = "$scheme://$authority$port", resource = parsed.encodedPath.ifEmpty { "/" })
        }
    }
}
