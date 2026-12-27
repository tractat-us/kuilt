package us.tractat.kuilt.core

/**
 * Thrown by [Seam.sendTo] when the addressed peer is not in [Seam.peers], or when its link did not take the
 * frame. In the second case [cause] may say what the link threw.
 *
 * Addressing an absent peer via [Seam.sendTo] is unambiguously an error —
 * unlike [Seam.broadcast] to an empty peer set, which is a defined no-op.
 */
public class PeerNotConnected internal constructor(public val peer: PeerId, cause: Throwable?) :
    IllegalStateException("peer not connected: ${peer.value}", cause) {

    public constructor(peer: PeerId) : this(peer, cause = null)
}
