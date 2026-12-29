package us.tractat.kuilt.quilter

import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam

/** Carries no payload over [maxPayloadBytes], as [Seam.maxPayloadBytes] asks of a seam. A test may move the limit. */
internal class LimitedSeam(private val delegate: Seam, override var maxPayloadBytes: Int?) : Seam by delegate {
    /** The size of each payload it was given to broadcast, also of one that it dropped. */
    val broadcasts = mutableListOf<Int>()

    override suspend fun broadcast(payload: ByteArray) {
        broadcasts += payload.size
        if (payload.size <= limit()) delegate.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (payload.size > limit()) throw PayloadTooLarge(payload.size, limit(), reservedBytes = 0)
        delegate.sendTo(peer, payload)
    }

    private fun limit() = maxPayloadBytes ?: Int.MAX_VALUE
}
