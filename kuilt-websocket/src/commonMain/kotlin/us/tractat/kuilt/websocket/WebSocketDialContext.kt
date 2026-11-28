package us.tractat.kuilt.websocket

import io.ktor.http.encodeURLParameter
import us.tractat.kuilt.core.PeerId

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
 */
internal fun WebSocketDialContext.dialUrl(
    url: String,
    selfPeerId: PeerId,
): String {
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
