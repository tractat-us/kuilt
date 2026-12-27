package us.tractat.kuilt.webrtc

/**
 * Thrown by [WebRTCPeerLinkFactory.weave] when no data channel opened within the handshake timeout, for instance
 * because nobody else is in the room.
 *
 * It is no [kotlin.coroutines.cancellation.CancellationException], as [us.tractat.kuilt.core.Loom.weave] asks. A
 * caller would take one for its own, and stop in silence. A caller's own shorter `withTimeout` still arrives as a
 * cancellation.
 */
public class WebRTCUnreachableException(message: String) : Exception(message)
