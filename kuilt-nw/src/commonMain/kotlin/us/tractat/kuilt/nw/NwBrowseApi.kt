package us.tractat.kuilt.nw

import kotlinx.coroutines.flow.Flow

/** One change a browser reported, in the shape [NwPeerDiscoverySource] reads. */
@NwInternalApi
public sealed interface NwEndpointChange {
    public val endpoint: NwEndpoint

    /** [endpoint] appeared, or was reported anew. */
    public data class Found(override val endpoint: NwEndpoint) : NwEndpointChange

    /** [endpoint] went away. Its name is what identifies it: a goodbye need not say whose it was. */
    public data class Lost(override val endpoint: NwEndpoint) : NwEndpointChange
}

/**
 * An [NwApi] that also says in which **order** endpoints came and went.
 *
 * [NwApi.endpointFound] and [NwApi.endpointLost] are two flows, so whoever collects both cannot tell
 * whether a peer left and came back or came and left. The two endings are opposite: up, or gone. A
 * lock around the collectors does not help, because it excludes and does not order. Here both events
 * go through one flow, so order is a property of the stream and not of who gets scheduled first.
 *
 * `internal`, so it does not widen [NwApi]. Apple's binding implements it to back
 * [NwPeerDiscoverySource]. A binding in another module hands that class its own ordered flow.
 */
internal interface NwBrowseApi : NwApi {
    /**
     * Every [NwApi.endpointFound] and [NwApi.endpointLost] event, in the order the browser reported
     * them. Hot, with no replay, and lossy when full, like those two.
     */
    val endpointChanges: Flow<NwEndpointChange>
}

/** Changes a slow collector may fall behind by before one is dropped. A dropped goodbye is a ghost. */
internal const val ENDPOINT_CHANGE_BUFFER: Int = 64
