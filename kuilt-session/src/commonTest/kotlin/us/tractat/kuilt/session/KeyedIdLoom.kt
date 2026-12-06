package us.tractat.kuilt.session

import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability

/**
 * [inner], saying its ids are keyed ([TransportCapability.keyedPeerIds]) as a hub link that proves a
 * device key does, and recording every id a weave chose in [woven]. Everything else is [inner]'s.
 */
internal class KeyedIdLoom(private val inner: Loom) : Loom {
    val woven = mutableListOf<us.tractat.kuilt.core.PeerId?>()

    override fun capability(): TransportCapability = inner.capability().copy(keyedPeerIds = true)

    override suspend fun weave(rendezvous: Rendezvous): Seam = inner.weave(rendezvous).also { woven += rendezvous.selfId }
}
