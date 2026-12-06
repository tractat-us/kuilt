package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag

/**
 * [Tag] for WebSocket transports.
 *
 * Carries the `ws://` or `wss://` URL needed by [KtorClientLoom.join]
 * plus the server's [PeerId] so both ends arrive at the same membership view
 * without any in-band handshake.
 *
 * @property url WebSocket endpoint URL, e.g. `ws://192.168.1.1:8080/live/session`.
 * @property serverPeerId The server's [PeerId] for this endpoint. Must match the id the
 *   [KtorServerLoom] at [url] presents: the one its weave's rendezvous chose, or else the
 *   `selfPeerId` it was constructed with. For a [KtorRoomHost], that is its `advertisedPeerId`: the
 *   `serverPeerId` it was built with while it acts as the device, and the derived `kp-` id while it
 *   acts as a persona. The client signs this id into its admission proof, so a client told another
 *   is refused. It never sends the id on connecting, and the loom hands each connection to
 *   whichever weave is waiting, so a loom must present one id at a time for it to match: one loom,
 *   on its own path, per id.
 * @property sessionName Human-readable name for the local peer.
 * @property roomKey The stable room identity this joiner targets, matched against the
 *   host's room before admission. Defaults to `null` (**permissive**) — a WebSocket relay
 *   binds the room by URL path, so the transport already names the target and no host-side
 *   room check is needed. The property lets a consumer set it on a flat fabric. See [Tag.roomKey].
 */
public data class WebSocketAdvertisement(
    val url: String,
    val serverPeerId: PeerId,
    override val sessionName: String,
    override val roomKey: String? = null,
) : Tag {
    override val peerKey: String get() = serverPeerId.value
}
