package us.tractat.kuilt.core.fabric

/**
 * A [Connection] whose transport can find out that the link is lost while nobody reads it.
 *
 * [Connection.incoming] says so to its collector alone, and after the frames that came first. An app that has stopped
 * reading holds that collector up, so its seam would stay `Woven` over a dead link. Implement this where a transport
 * hears such news in a callback: from a queue of its own that is full, or from a path that is gone for good. The seam
 * then ends at once, with [us.tractat.kuilt.core.CloseReason.Error], and cuts the link with [Connection.abort].
 *
 * A seam of two and a mesh both hear it. In a mesh it costs that one link. It is read off the connection that a fabric
 * brings, and `withPrincipal` passes it on. A wrapper of your own has to do that too. [handshaking] does not pass it on.
 */
public interface LossSignalled {
    /** Suspends until the link is lost, and returns why. It may wait for ever, and is cancelled when the seam ends. */
    public suspend fun awaitLoss(): Throwable
}
