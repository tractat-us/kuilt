package us.tractat.kuilt.core.discovery

/** A second kind beside [DiscoveryKind.Mdns], declared as an app declares its own. */
internal object RadioKind : DiscoveryKind {
    override val id: String = "radio"
}
