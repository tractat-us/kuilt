package us.tractat.kuilt.websocket

import io.ktor.http.URLDecodeException
import io.ktor.http.URLParserException
import io.ktor.http.Url
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.session.ActAs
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
 * The URL given to [dialContext] must be the one the loom dials. Each of kuilt's WebSocket client
 * looms checks: a dial whose proof names another origin or path than the advertisement's URL is
 * refused before the upgrade, so neither the proof nor the pass reaches a server it was not made out
 * to.
 *
 * @param keyStore The device's own store: its key signs the proof, and its passes are presented.
 * @param issuer The host whose pass is presented. A device holding no pass from it dials with the
 *   proof alone, and the server treats it as a newcomer.
 * @param roomId The room the server checks a pass against, as its gate names it. A store keeps one
 *   pass per issuer and scope, so up to two from [issuer] can cover [roomId]: one for that room and
 *   one for every room of the issuer's. The query carries one, so the one issued last is presented.
 *   Only a pass naming the key the proof is signed by is ever presented: one naming a key the device
 *   held before would tie the two keys together.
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
     * The proof names [url]'s path exactly as written, and the server checks it against the path the
     * request arrives on, so pass the path already percent-encoded: `/board/caf%C3%A9`, not
     * `/board/café`. A path a client engine would re-encode or normalise before sending is refused
     * here, before any nonce is fetched, rather than signed and then refused by the server for good.
     *
     * [url] must carry no fragment, not even an empty `#`: the dial appends the proof's query after
     * the URL, so after a `#` the proof would ride in the fragment, which a client never sends.
     *
     * @throws IllegalArgumentException when [url] is not an absolute `ws`, `wss`, `http` or `https`
     *   URL, Ktor cannot parse it (a port that is no number, for one), it has a fragment, it holds a
     *   malformed escape in its path, query or user info (the host is never decoded), its path is not already percent-encoded (a
     *   character outside RFC 3986 `pchar`, an escape that is lower-case or of an unreserved
     *   character, or a `.` or `..` segment), or the server's nonce is empty. Nothing is fetched for a
     *   refused [url].
     */
    public suspend fun dialContext(url: String): WebSocketDialContext {
        val target = DialTarget.of(url)
        val nonce = fetchNonce(url)
        // One read of the key, for the proof and the pass alike, so the two can never name two keys.
        val key = keyStore.deviceKey()
        val proof = DeviceProof.sign(key, target.audience, target.resource, nonce)
        val pass = passFor(key.id)
        return WebSocketDialContext(
            queryParams = buildMap {
                put(PROOF_QUERY_PARAM, WIRE_BASE64.encode(proof.wire))
                if (pass != null) put(PASS_QUERY_PARAM, WIRE_BASE64.encode(pass.wire))
            },
        )
    }

    /**
     * The dial a [KtorHubLinkLoom] makes to the hub at [url] as [actAs], under the label [label]: the
     * proof and pass in the query as [dialContext] puts them, the [KeyedPeerId] the link announces,
     * and, for a persona, the persona's statements to send as the link's first frame.
     *
     * - **[ActAs.Device]** is [dialContext]'s dial: a version 2 proof under the device's key naming no persona, the
     *   device's pass, and the id `KeyedPeerId(deviceKey, label)`. It sends no first frame.
     * - **[ActAs.Persona]** proves the persona's key on this device, [StoredPersona.key], with a
     *   version 2 proof that names the persona inside the signed bytes. It presents the newest of
     *   [issuer]'s passes covering [roomId] that names the persona or that key, and never the
     *   device's own, another persona's, or one issued in a persona's name: beside the persona's proof
     *   any of those would tell the hub which device, or which other persona, this is. Its id is
     *   `KeyedPeerId(personaKey, label)`. Its first frame holds the statements that show the hub the
     *   key is the persona's now, the persona's minimal proof and then whatever news fits in
     *   [PERSONA_PROOF_BUDGET_BYTES], read from [ActAs.Persona.personas] at this call. It is sent on
     *   every persona dial, an empty list when the store no longer holds the persona, so the hub
     *   always reads one frame and judges on its own graph when it holds one.
     * - **[ActAs.Ephemeral]** dials as its persona the same way, under its one in-memory key, with its
     *   inception as the first frame. It presents **no pass**: nothing of this device's is read for
     *   it, the store's passes included, so the hub admits it on its proof and inception alone.
     *
     * The label is the caller's, so one device can keep several links to a hub under one key, one per
     * tab, and a caller that needs a fresh id on every dial passes a fresh label. Two personas on
     * one device dial under two keys, so a hub cannot tell from their ids, proofs or passes that they
     * share a device.
     *
     * [url] must be the one the loom dials, as for [dialContext]: a [KtorHubLinkLoom] refuses a dial to
 * any other origin or path before the upgrade, so the proof, the pass and the graph frame go nowhere.
     *
     * @throws IllegalArgumentException when [label] is empty or contains [KeyedPeerId.SEPARATOR], or
     *   for any [url] [dialContext] refuses. Nothing is fetched then.
     * @sample us.tractat.kuilt.websocket.samplePersonaHubDial
     */
    @OptIn(IdentityInternalApi::class) // an ephemeral persona's key and graph, read only to dial as it
    public suspend fun hubDialContext(url: String, actAs: ActAs, label: String): HubDialContext {
        val target = DialTarget.of(url)
        require(label.isNotEmpty() && KeyedPeerId.SEPARATOR !in label) {
            "a hub dial's label must be non-empty with no '${KeyedPeerId.SEPARATOR}', got \"$label\""
        }
        return when (actAs) {
            ActAs.Device -> {
                val nonce = fetchNonce(url)
                val key = keyStore.deviceKey()
                val proof = DeviceProof.sign(key, target.audience, target.resource, nonce)
                HubDialContext(query(proof, passFor(setOf(GrantSubject.Key(key.id)))), KeyedPeerId(key.id, label).peerId)
            }
            is ActAs.Persona -> {
                val persona = actAs.persona
                val nonce = fetchNonce(url)
                val proof = DeviceProof.sign(persona.key, target.audience, target.resource, nonce, persona.id)
                val pass = passFor(setOf(GrantSubject.Key(persona.key.id), GrantSubject.Persona(persona.id)))
                val statements = actAs.personas.graph(persona.id)
                    ?.proofFor(persona.key.id, hostHasSeen = emptySet(), budgetBytes = PERSONA_PROOF_BUDGET_BYTES)
                    ?.statements.orEmpty()
                HubDialContext(query(proof, pass), KeyedPeerId(persona.key.id, label).peerId, PersonaGraphFrame.encode(statements.map { it.wire }))
            }
            is ActAs.Ephemeral -> {
                val persona = actAs.persona
                val nonce = fetchNonce(url)
                val proof = DeviceProof.sign(persona.key, target.audience, target.resource, nonce, persona.id)
                val statements = persona.graph
                    .proofFor(persona.key.id, hostHasSeen = emptySet(), budgetBytes = PERSONA_PROOF_BUDGET_BYTES)
                    .statements
                HubDialContext(query(proof, pass = null), KeyedPeerId(persona.key.id, label).peerId, PersonaGraphFrame.encode(statements.map { it.wire }))
            }
        }
    }

    private fun query(proof: DeviceProof, pass: Grant?): WebSocketDialContext =
        WebSocketDialContext(
            queryParams = buildMap {
                put(PROOF_QUERY_PARAM, WIRE_BASE64.encode(proof.wire))
                if (pass != null) put(PASS_QUERY_PARAM, WIRE_BASE64.encode(pass.wire))
            },
        )

    /**
     * [issuer]'s newest pass covering [roomId] that names [signer], the key the proof beside it is
     * signed by (#3872). A store can still hold a pass naming the key it had before, kept across a
     * key replacement or written after [DeviceKeyStore.forget]; beside the new key's proof it would
     * tell the server the two keys are one device.
     */
    private suspend fun passFor(signer: DidKey): Grant? = passFor(setOf(GrantSubject.Key(signer)))

    /** [issuer]'s newest pass, signed as its key, covering [roomId], that names one of [subjects]. */
    private suspend fun passFor(subjects: Set<GrantSubject>): Grant? =
        keyStore.grants()
            .filter { it.issuer == GrantAuthority.Key(issuer) && it.subject in subjects && it.covers(roomId) }
            .maxByOrNull { it.issuedAt }

    internal companion object {
        /** The query parameter carrying the proof's [DeviceProof.wire]. */
        const val PROOF_QUERY_PARAM: String = "kuilt-proof"

        /** The query parameter carrying the presented pass's [Grant.wire]. */
        const val PASS_QUERY_PARAM: String = "kuilt-pass"

        val WIRE_BASE64: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        /**
         * The bytes of persona statements a persona dial shows a hub beyond the minimal proof, news
         * included: 16 KiB, what a room's joiner shows its host. A minimal proof larger than this is
         * still sent whole, since a cut path proves nothing; the hub's own ceiling is
         * [us.tractat.kuilt.identity.DeviceProofGate.MAX_PRESENTED_BYTES].
         */
        const val PERSONA_PROOF_BUDGET_BYTES: Int = 16 * 1024
    }
}

private fun Grant.covers(roomId: String): Boolean = when (val scope = scope) {
    is GrantScope.Room -> scope.roomId == roomId
    GrantScope.AnyRoomOfIssuer -> true
}

/**
 * What a proof for a dial to one URL names: the [audience], its origin as `scheme://host[:port]`
 * (`ws` as `http`, `wss` as `https`, the port only when it is not the scheme's default, the host in
 * lower case, an IPv6 host in its one pair of brackets), and the [resource], its path as written,
 * with no query. An empty path is `/`, the path the request carries. A URL with a fragment has no target: the dial appends its query after the URL,
 * which puts the proof in the fragment, and a client never sends one (#3855).
 *
 * The server checks the resource against the path the request arrives on, byte for byte, so the path
 * must be one no client engine or normaliser rewrites before sending (#3827). A browser's `WebSocket`
 * and OkHttp percent-encode a space or a non-ASCII character and resolve a `.` or `..` segment, and
 * an RFC 3986 normaliser upper-cases an escape's hex and decodes an escaped unreserved character. A
 * proof signed over the path as written would then name a resource the request never reaches: a
 * permanent `WrongAudience`. So [of] accepts only a path already in the one form all of them send
 * unchanged, and refuses every other:
 *
 * - every character is an RFC 3986 `pchar` or the `/` between segments: an unreserved or sub-delim
 *   character, `:`, `@`, or a percent escape;
 * - every escape is `%` and two upper-case hex digits, and encodes a character that must be escaped,
 *   so `%41` for `A` and `%2E` for `.` are refused (a browser resolves `%2E%2E` as `..`);
 * - no segment is `.` or `..`.
 */
internal class DialTarget private constructor(val audience: String, val resource: String) {
    companion object {
        private val ORIGIN_SCHEMES = mapOf("ws" to "http", "wss" to "https", "http" to "http", "https" to "https")
        private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443)
        private const val SUB_DELIMS_AND_PCHAR_EXTRAS = "!\$&'()*+,;=:@"
        private const val UPPER_HEX = "0123456789ABCDEF"

        fun of(url: String): DialTarget {
            // Ktor reads a URL with no scheme as relative to http://localhost, which would sign a
            // proof for an origin nobody named. Read the scheme before Ktor does.
            val written = url.substringBefore("://", missingDelimiterValue = "").lowercase()
            val scheme = requireNotNull(ORIGIN_SCHEMES[written]) {
                "a device proof is made for an absolute ws, wss, http or https URL, got $url"
            }
            // Ktor's own reading: everything after the first `#`, an empty fragment included, which
            // Url's fields cannot tell from no fragment at all.
            require('#' !in url) {
                "a device proof's URL must have no fragment: the proof is sent in the query appended after the URL, " +
                    "and a client never sends the fragment, got $url"
            }
            // Both catches name a Ktor type, neither a supertype of CancellationException, around a call
            // that cannot suspend, so neither can swallow a cancellation.
            val parsed = try {
                Url(url)
            } catch (unparseable: URLParserException) {
                throw IllegalArgumentException("a device proof's URL cannot be parsed: $url", unparseable)
            } catch (malformed: URLDecodeException) {
                // Ktor decodes the path, query and user info in build(), which Url(url) calls, so a malformed
                // escape in any of them throws here, before rewriteOf sees the path.
                throw IllegalArgumentException(
                    "a device proof's URL must be already percent-encoded, as the request sends it: " +
                        "a malformed escape (${malformed.message}), in $url",
                    malformed,
                )
            }
            // Ktor keeps an IPv6 literal's brackets in Url.host, so the host is the authority as it is (#4341).
            val host = parsed.host.lowercase()
            require(host.isNotEmpty()) { "a device proof's URL names no host: $url" }
            val port = if (parsed.port == DEFAULT_PORTS.getValue(scheme)) "" else ":${parsed.port}"
            val path = parsed.encodedPath.ifEmpty { "/" }
            rewriteOf(path)?.let { reason -> throw IllegalArgumentException(refusal(reason, url)) }
            return DialTarget(audience = "$scheme://$host$port", resource = path)
        }

        private fun refusal(reason: String, url: String): String =
            "a device proof's URL must name its path already percent-encoded, as the request sends it: $reason, in $url"

        /** Why an engine or normaliser would send [path] other than as written, or `null` when none would. */
        private fun rewriteOf(path: String): String? {
            var i = 0
            while (i < path.length) {
                val c = path[i]
                when {
                    c == '%' -> {
                        val escape = path.substring(i, minOf(i + 3, path.length))
                        if (escape.length < 3 || escape[1] !in UPPER_HEX || escape[2] !in UPPER_HEX) {
                            return "`$escape` is not `%` and two upper-case hex digits"
                        }
                        val decoded = escape.substring(1).toInt(16).toChar()
                        if (decoded.isUnreserved()) return "`$escape` escapes `$decoded`, which is sent bare"
                        i += 3
                    }
                    c == '/' || c.isUnreserved() || c in SUB_DELIMS_AND_PCHAR_EXTRAS -> i++
                    else -> return "`$c` must be percent-encoded"
                }
            }
            return path.split('/').firstOrNull { it == "." || it == ".." }
                ?.let { "a `$it` segment is resolved away" }
        }

        private fun Char.isUnreserved(): Boolean =
            this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "-._~"
    }
}
