package us.tractat.kuilt.nw

import us.tractat.kuilt.conformance.DepartureFixture
import us.tractat.kuilt.conformance.DiscoverySourceConformanceSuite
import us.tractat.kuilt.core.discovery.PeerDiscoverySource

/**
 * Holds [NwPeerDiscoverySource] to [DiscoverySourceConformanceSuite] over the fake radio (#4355).
 *
 * The peer's Bonjour name and its TXT id differ here, so a departure keyed on the name fails.
 */
class NwPeerDiscoverySourceConformanceTest : DiscoverySourceConformanceSuite() {
    private lateinit var rig: NwDiscoverySourceRig
    private lateinit var peer: FakeNwApi

    override fun newSource(): PeerDiscoverySource {
        rig = NwDiscoverySourceRig()
        peer = FakeNwApi(rig.radio, deviceId = "alice-phone", serviceName = "alice (2)", peerId = "alice")
        return rig.source
    }

    override suspend fun causeArrival(source: PeerDiscoverySource) {
        rig.awaitBrowsing()
        peer.startListening("alice (2)", DISCOVERY_TYPE)
    }

    override fun departureFixture(source: PeerDiscoverySource): DepartureFixture =
        DepartureFixture.Emits { peer.stopListening() }
}
