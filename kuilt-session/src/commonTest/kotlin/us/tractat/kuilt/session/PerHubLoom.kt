package us.tractat.kuilt.session

import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability

/**
 * [inner], saying a room's derived id reaches every room on [hub] ([TransportCapability.derivedIdScope]),
 * as a hub link the app declared per hub does, keyed too when [keyed]. Everything else is [inner]'s.
 */
internal class PerHubLoom(private val inner: Loom, private val hub: String, private val keyed: Boolean = false) : Loom {
    override fun capability(): TransportCapability =
        inner.capability().copy(keyedPeerIds = keyed, derivedIdScope = DerivedIdScope.PerHub(hub))

    override suspend fun weave(rendezvous: Rendezvous): Seam = inner.weave(rendezvous)
}
