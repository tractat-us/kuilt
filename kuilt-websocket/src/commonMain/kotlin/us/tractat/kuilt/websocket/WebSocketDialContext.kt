package us.tractat.kuilt.websocket

import io.ktor.http.encodeURLParameter
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PROOF_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64

/**
 * Per-dial request decoration for [KtorClientLoom], supplied fresh on every attempt by a
 * [us.tractat.kuilt.core.Weft]. Named for what it carries generically, not for the one use case
 * (auth) that motivated it — [queryParams]/[headers] are equally at home carrying a trace id or
 * a client-version header as a ticket.
 *
 * @property queryParams Appended to the dial URL alongside the existing `?peer=` query param,
 *   percent-encoded.
 * @property headers Set on the WebSocket-upgrade HTTP request.
 */
public data class WebSocketDialContext(
    val queryParams: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
)

/**
 * [url] with this context's [WebSocketDialContext.queryParams] and the `?peer=` fabric identity
 * appended, every key and value percent-encoded. The peer is set last, so it wins over a `peer` key
 * the context carries: a weft cannot override the fabric identity (#544). The one composition every
 * client loom dials through, so the two cannot drift apart.
 *
 * A context carrying a device proof goes only to the origin and path the proof names: the proof is
 * made out to the URL its weft was given, and [url] is the advertisement's, which a hostile
 * advertisement chooses. Sent to any other URL, the proof, with the pass beside it, would be a fresh
 * credential for the real server on its own unspent nonce, there for the taking. So a mismatch, or a
 * proof that does not decode, is refused here, before any byte leaves.
 *
 * @throws IllegalArgumentException when the context carries a proof made out to another origin or
 *   path than [url]'s, or one that is no proof.
 */
internal fun WebSocketDialContext.dialUrl(
    url: String,
    selfPeerId: PeerId,
): String {
    requireProofFor(url)
    val params = linkedMapOf<String, String>()
    params.putAll(queryParams)
    params[PEER_QUERY_PARAM] = selfPeerId.value
    val separator = if ('?' in url) "&" else "?"
    val encoded =
        params.entries.joinToString("&") { (key, value) ->
            "${key.encodeURLParameter()}=${value.encodeURLParameter()}"
        }
    return "$url$separator$encoded"
}

/** Refuses a dial to [url] when this context carries a device proof that is not made out to [url]. */
private fun WebSocketDialContext.requireProofFor(url: String) {
    val written = queryParams[PROOF_QUERY_PARAM] ?: return
    val notAProof = "a dial's $PROOF_QUERY_PARAM is not a device proof, so nothing is sent: refused a dial to $url"
    // The catch names a type that is no supertype of CancellationException, around a call that cannot suspend.
    val bytes = try {
        WIRE_BASE64.decode(written)
    } catch (malformed: IllegalArgumentException) {
        throw IllegalArgumentException(notAProof, malformed)
    }
    val proof = requireNotNull(DeviceProof.decode(bytes)) { notAProof }
    val target = DialTarget.of(url)
    require(proof.audience == target.audience && proof.resource == target.resource) {
        "a dial's device proof is made out to ${proof.audience}${proof.resource}, and goes nowhere else: refused a dial to $url"
    }
}
